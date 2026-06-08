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

import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.nio.ByteBuffer

class BridgeTest {
    @Test
    fun relaysFramesBothWaysAndDedupesAdbReverse() {
        // Three requests targeting ports 8080, 8080, 9090 (8080 repeated).
        val requestPorts = listOf(8080, 8080, 9090)
        val requestFrames = requestPorts.map { intBytes(it) }
        val responseFrames = listOf("resp-0".toByteArray(), "resp-1".toByteArray(), "resp-2".toByteArray())

        val runnerOut = ByteArrayOutputStream()
        val deviceOut = ByteArrayOutputStream()
        val adb = RecordingAdb()

        Bridge(
            runnerIn = ByteArrayInputStream(frames(requestFrames)),
            runnerOut = runnerOut,
            deviceIn = ByteArrayInputStream(frames(responseFrames)),
            deviceOut = deviceOut,
            adb = adb,
            // The frame content is just the 4-byte port, for test simplicity.
            portExtractor = { bytes -> ByteBuffer.wrap(bytes).int },
        ).run()

        // The device received every request frame, verbatim and in order.
        val forwarded = readFrames(deviceOut.toByteArray())
        assertThat(forwarded.map { ByteBuffer.wrap(it).int }).containsExactly(8080, 8080, 9090)

        // The runner received every response frame, verbatim and in order.
        val relayed = readFrames(runnerOut.toByteArray())
        assertThat(relayed.map { String(it) }).containsExactly("resp-0", "resp-1", "resp-2")

        // adb reverse was established once per distinct port (deduplicated).
        assertThat(adb.reversedPorts).containsExactly(8080, 9090)
    }

    @Test
    fun stopsCleanlyWhenRunnerCloses() {
        val adb = RecordingAdb()
        Bridge(
            runnerIn = ByteArrayInputStream(ByteArray(0)),
            runnerOut = ByteArrayOutputStream(),
            deviceIn = ByteArrayInputStream(ByteArray(0)),
            deviceOut = ByteArrayOutputStream(),
            adb = adb,
            portExtractor = { 0 },
        ).run()
        assertThat(adb.reversedPorts).isEmpty()
    }

    private fun intBytes(value: Int): ByteArray = ByteBuffer.allocate(4).putInt(value).array()

    private fun frames(payloads: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        val data = DataOutputStream(out)
        for (payload in payloads) {
            data.writeInt(payload.size)
            data.write(payload)
        }
        return out.toByteArray()
    }

    private fun readFrames(bytes: ByteArray): List<ByteArray> {
        val input = DataInputStream(ByteArrayInputStream(bytes))
        val frames = mutableListOf<ByteArray>()
        while (true) {
            val length = try {
                input.readInt()
            } catch (_: EOFException) {
                break
            }
            val payload = ByteArray(length)
            input.readFully(payload)
            frames.add(payload)
        }
        return frames
    }

    private class RecordingAdb : Adb {
        val reversedPorts = mutableListOf<Int>()
        override fun reverse(port: Int) {
            reversedPorts.add(port)
        }
    }
}
