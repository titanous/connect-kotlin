#!/usr/bin/env bash
# Copyright 2022-2026 The Connect Authors
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#      http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# Drives the Connect conformance suite against the on-device Cronet driver, for both
# the google-java and google-javalite variants, from a running Google Play emulator.
#
# Required environment (set by the `runconformance-cronet` Makefile target):
#   CONNECT_CONFORMANCE  path to the connectconformance binary
#   BRIDGE               path to the host bridge executable (installDist)
#   CERT, KEY            committed TLS cert/key for the reference servers
# Optional:
#   ADB                  adb executable (default: adb)
#   CONNECT_CONFORMANCE_ARGS  extra connectconformance args (default: -v --mode client --trace)
#   DEVICE_CONTROL_PORT  device control port reached via adb forward (default: 9090)
set -euo pipefail

ADB="${ADB:-adb}"
CONNECT_CONFORMANCE_ARGS="${CONNECT_CONFORMANCE_ARGS:--v --mode client --trace}"
PORT="${DEVICE_CONTROL_PORT:-9090}"
HERE="$(cd "$(dirname "$0")" && pwd)"
CONF_DIR="$HERE/../client"

require() { [ -n "${!1:-}" ] || { echo "error: $1 must be set" >&2; exit 1; }; }
require CONNECT_CONFORMANCE
require BRIDGE
require CERT
require KEY

if [ -z "$("$ADB" devices | sed '1d' | grep -w device || true)" ]; then
  echo "error: no booted device/emulator detected by adb. Start a Google Play emulator first." >&2
  exit 1
fi

cleanup() { "$ADB" reverse --remove-all >/dev/null 2>&1 || true; "$ADB" forward --remove tcp:"$PORT" >/dev/null 2>&1 || true; }
trap cleanup EXIT

# Runs one connectconformance invocation against the device for the given variant.
#   $1 instrumentation package   $2 test class   $3 config yaml   $4 unary style ("" for stream)
run_case() {
  local instr_pkg="$1" test_class="$2" config="$3" style="${4:-}"
  local runner="androidx.test.runner.AndroidJUnitRunner"

  "$ADB" forward tcp:"$PORT" tcp:"$PORT" >/dev/null

  local style_args=()
  [ -n "$style" ] && style_args=(-e style "$style")

  # Launch the on-device loop; it opens a ServerSocket on $PORT and serves one connection.
  "$ADB" shell am instrument -w \
    -e class "$test_class" \
    -e port "$PORT" \
    "${style_args[@]}" \
    "$instr_pkg/$runner" >/tmp/cronet-instrument-$$.log 2>&1 &
  local instr_pid=$!

  # Wait for the device to actually start listening before the bridge dials it. The first
  # run installs the Play Services Cronet provider and builds the engine, which can take
  # several seconds; without this wait the bridge hits connection-refused and every case
  # fails. ServerSocket binds the IPv6 wildcard, so check /proc/net/tcp6 for LISTEN (0A).
  local port_hex
  port_hex="$(printf '%04X' "$PORT")"
  local ready=""
  for _ in $(seq 1 60); do
    if "$ADB" shell "cat /proc/net/tcp6 2>/dev/null" | awk '$4=="0A"{print $2}' | grep -qi ":$port_hex\$"; then
      ready=1
      break
    fi
    sleep 1
  done
  if [ -z "$ready" ]; then
    echo "error: device did not start listening on port $PORT within 60s" >&2
    echo "=== on-device instrumentation log ===" >&2
    cat /tmp/cronet-instrument-$$.log >&2 || true
    kill "$instr_pid" >/dev/null 2>&1 || true
    return 1
  fi

  # Run the conformance suite; its client command is the bridge, which dials the
  # adb-forwarded control socket and relays frames to the device. Capture the exit code
  # with `|| rc=$?` so `set -e` does not abort before the cleanup/error-log below.
  local rc=0
  CONFORMANCE_BRIDGE_PORT="$PORT" CONFORMANCE_BRIDGE_HOST="127.0.0.1" CONFORMANCE_ADB="$ADB" \
    "$CONNECT_CONFORMANCE" $CONNECT_CONFORMANCE_ARGS --conf "$config" --cert "$CERT" --key "$KEY" -- "$BRIDGE" || rc=$?

  wait "$instr_pid" || true
  "$ADB" forward --remove tcp:"$PORT" >/dev/null 2>&1 || true
  if [ $rc -ne 0 ]; then
    echo "=== on-device instrumentation log ===" >&2
    cat /tmp/cronet-instrument-$$.log >&2 || true
    return $rc
  fi
}

run_variant() {
  local apk="$1" instr_pkg="$2" test_class="$3" unary_config="$4" stream_config="$5"
  echo ">>> installing $apk"
  "$ADB" install -r -t "$apk" >/dev/null

  # Unary: all three invoke styles.
  for style in suspend callback blocking; do
    echo ">>> $instr_pkg unary ($style)"
    run_case "$instr_pkg" "$test_class" "$unary_config" "$style"
  done
  # Streaming: HTTP/2 (TLS) only.
  echo ">>> $instr_pkg streaming"
  run_case "$instr_pkg" "$test_class" "$stream_config" ""
}

run_variant \
  "$CONF_DIR/cronet-android-google-javalite/build/outputs/apk/androidTest/debug/cronet-android-google-javalite-debug-androidTest.apk" \
  "com.connectrpc.conformance.client.cronet.google.javalite.test" \
  "com.connectrpc.conformance.client.cronet.google.javalite.ConformanceCronetTest" \
  "$CONF_DIR/cronet-lite-unary-config.yaml" \
  "$CONF_DIR/cronet-lite-stream-config.yaml"

run_variant \
  "$CONF_DIR/cronet-android-google-java/build/outputs/apk/androidTest/debug/cronet-android-google-java-debug-androidTest.apk" \
  "com.connectrpc.conformance.client.cronet.google.java.test" \
  "com.connectrpc.conformance.client.cronet.google.java.ConformanceCronetTest" \
  "$CONF_DIR/cronet-standard-unary-config.yaml" \
  "$CONF_DIR/cronet-standard-stream-config.yaml"

echo "Cronet conformance passed for both variants."
