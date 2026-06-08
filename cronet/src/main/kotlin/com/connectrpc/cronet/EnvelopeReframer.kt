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
import java.nio.ByteBuffer

/**
 * Reassembles enveloped stream messages from the arbitrary byte chunks delivered by
 * Cronet's `onReadCompleted`.
 *
 * Each enveloped message has a 5-byte prefix: 1 flag byte followed by a 4-byte
 * big-endian message length. This reframer buffers bytes across reads and emits one
 * [Buffer] per complete message (each including the original 5-byte header, matching
 * the okhttp driver's `readStreamElement`). It correctly handles a single message
 * split across multiple reads, multiple messages coalesced into one read, and reads
 * that split the 5-byte header itself.
 *
 * Not thread-safe: a single Cronet stream delivers reads serially.
 */
internal class EnvelopeReframer {
    private val pending = Buffer()

    /** Appends the remaining bytes of [src] (flipped) and returns any newly-complete messages. */
    fun push(src: ByteBuffer): List<Buffer> {
        pending.writeRemaining(src)
        return drain()
    }

    /** Appends [bytes] and returns any newly-complete messages. */
    fun push(bytes: ByteArray): List<Buffer> {
        pending.write(bytes)
        return drain()
    }

    /** True if bytes remain buffered that do not yet form a complete message. */
    fun hasPartialData(): Boolean = pending.size > 0

    private fun drain(): List<Buffer> {
        val messages = mutableListOf<Buffer>()
        while (pending.size >= ENVELOPE_HEADER_LENGTH) {
            // Peek the length without consuming, in case the message body has not fully arrived.
            val peek = pending.peek()
            peek.skip(1) // flag byte
            val messageLength = peek.readInt().toLong() and 0xFFFFFFFFL
            val frameLength = ENVELOPE_HEADER_LENGTH + messageLength
            if (pending.size < frameLength) {
                break
            }
            val frame = Buffer()
            frame.write(pending, frameLength)
            messages.add(frame)
        }
        return messages
    }

    companion object {
        const val ENVELOPE_HEADER_LENGTH = 5L
    }
}
