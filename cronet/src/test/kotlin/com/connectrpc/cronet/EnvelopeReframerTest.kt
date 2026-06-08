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

package com.connectrpc.cronet

import okio.Buffer
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test

class EnvelopeReframerTest {
    @Test
    fun singleCompleteMessageIsEmitted() {
        val frame = envelope("hello".toByteArray())
        val reframer = EnvelopeReframer()
        val messages = reframer.push(frame)
        assertThat(messages).hasSize(1)
        assertThat(messages[0].readByteArray()).isEqualTo(frame)
        assertThat(reframer.hasPartialData()).isFalse()
    }

    @Test
    fun multipleMessagesInOneChunkAreAllEmitted() {
        val a = envelope("one".toByteArray())
        val b = envelope("twotwo".toByteArray())
        val c = envelope("three".toByteArray())
        val reframer = EnvelopeReframer()
        val messages = reframer.push(a + b + c)
        assertThat(messages).hasSize(3)
        assertThat(messages[0].readByteArray()).isEqualTo(a)
        assertThat(messages[1].readByteArray()).isEqualTo(b)
        assertThat(messages[2].readByteArray()).isEqualTo(c)
    }

    @Test
    fun messageSplitAcrossChunksIsReassembled() {
        val frame = envelope("a reasonably sized payload".toByteArray())
        val reframer = EnvelopeReframer()
        // Split the frame somewhere inside the payload.
        val first = frame.copyOfRange(0, 10)
        val rest = frame.copyOfRange(10, frame.size)

        assertThat(reframer.push(first)).isEmpty()
        assertThat(reframer.hasPartialData()).isTrue()

        val messages = reframer.push(rest)
        assertThat(messages).hasSize(1)
        assertThat(messages[0].readByteArray()).isEqualTo(frame)
        assertThat(reframer.hasPartialData()).isFalse()
    }

    @Test
    fun headerSplitAcrossChunksIsReassembled() {
        val frame = envelope("payload".toByteArray())
        val reframer = EnvelopeReframer()
        // Split inside the 5-byte header (after 2 bytes).
        assertThat(reframer.push(frame.copyOfRange(0, 2))).isEmpty()
        assertThat(reframer.push(frame.copyOfRange(2, 4))).isEmpty()
        val messages = reframer.push(frame.copyOfRange(4, frame.size))
        assertThat(messages).hasSize(1)
        assertThat(messages[0].readByteArray()).isEqualTo(frame)
    }

    @Test
    fun trailingPartialMessageIsBuffered() {
        val complete = envelope("done".toByteArray())
        val partialNext = envelope("incomplete".toByteArray()).copyOfRange(0, 7)
        val reframer = EnvelopeReframer()
        val messages = reframer.push(complete + partialNext)
        assertThat(messages).hasSize(1)
        assertThat(messages[0].readByteArray()).isEqualTo(complete)
        assertThat(reframer.hasPartialData()).isTrue()
    }

    @Test
    fun oneBytePerPushStillReassembles() {
        val frame = envelope("dripfeed".toByteArray())
        val reframer = EnvelopeReframer()
        val collected = mutableListOf<Buffer>()
        for (byte in frame) {
            collected.addAll(reframer.push(byteArrayOf(byte)))
        }
        assertThat(collected).hasSize(1)
        assertThat(collected[0].readByteArray()).isEqualTo(frame)
    }

    @Test
    fun zeroLengthPayloadMessageIsEmitted() {
        val frame = envelope(ByteArray(0))
        assertThat(frame.size).isEqualTo(5)
        val reframer = EnvelopeReframer()
        val messages = reframer.push(frame)
        assertThat(messages).hasSize(1)
        assertThat(messages[0].readByteArray()).isEqualTo(frame)
    }

    private fun envelope(payload: ByteArray, flag: Int = 0): ByteArray {
        val buffer = Buffer()
        buffer.writeByte(flag)
        buffer.writeInt(payload.size)
        buffer.write(payload)
        return buffer.readByteArray()
    }
}
