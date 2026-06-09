// Copyright 2022-2026 The Connect Authors
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//      http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.connectrpc.conformance.bridge

import com.connectrpc.conformance.v1.ClientCompatRequest
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Entry point for the host-side conformance bridge.
 *
 * Configuration is via environment variables:
 * - `CONFORMANCE_BRIDGE_PORT` (required): the host port that `adb forward` maps to the
 *   on-device instrumented test's control socket.
 * - `CONFORMANCE_BRIDGE_HOST` (optional, default `127.0.0.1`): host of the control socket.
 * - `CONFORMANCE_ADB` (optional, default `adb`): the adb executable to invoke.
 */
fun main() {
    val host = System.getenv("CONFORMANCE_BRIDGE_HOST") ?: "127.0.0.1"
    val port = (
        System.getenv("CONFORMANCE_BRIDGE_PORT")
            ?: error("CONFORMANCE_BRIDGE_PORT must be set to the adb-forwarded device control port")
        ).toInt()
    val adbCommand = System.getenv("CONFORMANCE_ADB") ?: "adb"

    connectWithRetry(host, port).use { socket ->
        socket.tcpNoDelay = true
        Bridge(
            runnerIn = System.`in`,
            runnerOut = System.out,
            deviceIn = socket.getInputStream(),
            deviceOut = socket.getOutputStream(),
            adb = ProcessAdb(adbCommand),
            portExtractor = { bytes -> ClientCompatRequest.parseFrom(bytes).port },
        ).run()
    }
}

/**
 * Connects to the device control socket, retrying for a short while because the
 * on-device instrumented test may not have started listening yet when the bridge launches.
 */
private fun connectWithRetry(host: String, port: Int): Socket {
    val deadline = System.nanoTime() + CONNECT_TIMEOUT_NANOS
    var lastError: Exception? = null
    while (System.nanoTime() < deadline) {
        try {
            val socket = Socket()
            socket.connect(InetSocketAddress(host, port), CONNECT_ATTEMPT_TIMEOUT_MILLIS)
            return socket
        } catch (e: ConnectException) {
            lastError = e
            Thread.sleep(CONNECT_RETRY_INTERVAL_MILLIS)
        }
    }
    throw RuntimeException("could not connect to device control socket $host:$port", lastError)
}

private const val CONNECT_TIMEOUT_NANOS = 60_000_000_000L // 60s
private const val CONNECT_ATTEMPT_TIMEOUT_MILLIS = 1_000
private const val CONNECT_RETRY_INTERVAL_MILLIS = 250L

/** [Adb] implementation that shells out to the `adb` executable. */
class ProcessAdb(private val adb: String) : Adb {
    override fun reverse(port: Int) {
        val process = ProcessBuilder(adb, "reverse", "tcp:$port", "tcp:$port")
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val exit = process.waitFor()
        if (exit != 0) {
            throw RuntimeException("`$adb reverse tcp:$port tcp:$port` failed (exit $exit): $output")
        }
    }
}
