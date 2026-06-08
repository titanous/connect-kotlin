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

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/**
 * Runs `adb` commands on behalf of the bridge. Abstracted so it can be mocked in tests.
 */
interface Adb {
    /**
     * Ensures `adb reverse tcp:PORT tcp:PORT` is established, so that the device's
     * `127.0.0.1:PORT` reaches the runner host's `PORT` (where a conformance reference
     * server is listening).
     */
    fun reverse(port: Int)
}

/**
 * The host-side conformance bridge.
 *
 * `connectconformance` launches this as its `--` client command and speaks the
 * size-delimited `ClientCompatRequest`/`ClientCompatResponse` framing over the
 * bridge's stdin/stdout. The bridge:
 *
 * 1. reads each request frame from the runner ([runnerIn]),
 * 2. decodes just enough to learn the reference server port and ensures an
 *    `adb reverse` exists for it (deduplicated),
 * 3. forwards the original frame bytes verbatim to the on-device instrumented test
 *    over an `adb forward`ed control socket ([deviceOut]),
 * 4. relays the device's response frame back to the runner ([runnerOut]).
 *
 * The framing is a 4-byte big-endian length prefix followed by the serialized message,
 * identical to what the on-device `ConformanceClientLoop` consumes.
 */
class Bridge(
    runnerIn: InputStream,
    runnerOut: OutputStream,
    deviceIn: InputStream,
    deviceOut: OutputStream,
    private val adb: Adb,
    private val portExtractor: (ByteArray) -> Int,
) {
    private val runnerInput = DataInputStream(runnerIn)
    private val runnerOutput = DataOutputStream(runnerOut)
    private val deviceInput = DataInputStream(deviceIn)
    private val deviceOutput = DataOutputStream(deviceOut)
    private val reversedPorts = HashSet<Int>()

    fun run() {
        while (true) {
            val request = readFrame(runnerInput) ?: return // runner closed: done
            val port = portExtractor(request)
            if (reversedPorts.add(port)) {
                adb.reverse(port)
            }
            writeFrame(deviceOutput, request)
            val response = readFrame(deviceInput)
                ?: throw EOFException("device closed control socket before responding")
            writeFrame(runnerOutput, response)
        }
    }

    private fun readFrame(input: DataInputStream): ByteArray? {
        val length = try {
            input.readInt()
        } catch (_: EOFException) {
            return null
        }
        val data = ByteArray(length)
        input.readFully(data)
        return data
    }

    private fun writeFrame(output: DataOutputStream, frame: ByteArray) {
        output.writeInt(frame.size)
        output.write(frame)
        output.flush()
    }
}
