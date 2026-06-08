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
# Regenerates the stable, committed TLS cert/key used by the Cronet conformance run.
#
# The reference servers launched by connectconformance use this cert/key (passed via
# --cert/--key). The on-device Cronet driver trusts it through the bundled Network
# Security Config anchor (res/raw/conformance_ca.pem in each android test module). The
# device dials the runner host as 127.0.0.1 (after `adb reverse`), and as localhost,
# so both are in the SAN. The cert is self-signed and acts as its own trust anchor.
#
# These files are committed so the trust chain is stable; only run this to rotate them.
set -euo pipefail

cd "$(dirname "$0")/certs"

openssl req -x509 -newkey rsa:2048 -nodes \
  -keyout key.pem -out cert.pem \
  -days 36500 \
  -subj "/CN=connect-conformance-cronet" \
  -addext "subjectAltName=IP:127.0.0.1,DNS:localhost"

# The same self-signed cert is the device-side trust anchor (NSC @raw resource).
for dir in \
  ../../client/cronet-android-google-java/src/main/res/raw \
  ../../client/cronet-android-google-javalite/src/main/res/raw; do
  mkdir -p "$dir"
  cp cert.pem "$dir/conformance_ca.pem"
done

echo "Regenerated conformance/cronet/certs/{cert,key}.pem and copied the anchor into both android test modules."
