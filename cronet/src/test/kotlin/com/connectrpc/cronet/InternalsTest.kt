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

import com.connectrpc.Code
import okio.Buffer
import org.assertj.core.api.Assertions.assertThat
import org.chromium.net.CronetException
import org.chromium.net.NetworkException
import org.chromium.net.UploadDataSink
import org.junit.Test
import java.nio.ByteBuffer

class InternalsTest {
    // --- Content-type routing predicate (AC3.1, AC3.2, AC3.3) ---

    @Test
    fun grpcContentTypesRouteToBidirectionalStream() {
        assertThat(contentTypeIsGrpc("application/grpc")).isTrue()
        assertThat(contentTypeIsGrpc("application/grpc+proto")).isTrue()
        assertThat(contentTypeIsGrpc("application/grpc+json")).isTrue()
    }

    @Test
    fun grpcWebContentTypesDoNotRouteToBidirectionalStream() {
        assertThat(contentTypeIsGrpc("application/grpc-web")).isFalse()
        assertThat(contentTypeIsGrpc("application/grpc-web+proto")).isFalse()
        assertThat(contentTypeIsGrpc("application/grpc-web-text")).isFalse()
    }

    @Test
    fun connectContentTypesDoNotRouteToBidirectionalStream() {
        assertThat(contentTypeIsGrpc("application/proto")).isFalse()
        assertThat(contentTypeIsGrpc("application/json")).isFalse()
        assertThat(contentTypeIsGrpc("application/connect+proto")).isFalse()
        assertThat(contentTypeIsGrpc("application/connect+json")).isFalse()
    }

    // --- Header mapping & Content-Type derivation (AC1.4, AC1.8) ---

    @Test
    fun multiValueHeadersAreCommaJoined() {
        // Cronet's addHeader overwrites on duplicate names, so multi-value headers must
        // be combined into a single comma-separated value to avoid dropping all but the last.
        val headers = mapOf(
            "x-custom" to listOf("a", "b"),
            "x-single" to listOf("c"),
        )
        val result = headersToAdd(headers, "application/proto")
        assertThat(result).contains("x-custom" to "a,b", "x-single" to "c")
        assertThat(result.count { it.first == "x-custom" }).isEqualTo(1)
    }

    @Test
    fun contentTypeIsOmittedForGetRequests() {
        val headers = mapOf("Content-Type" to listOf("application/proto"), "x-custom" to listOf("a"))
        val result = headersToAdd(headers, "application/proto", includeContentType = false)
        assertThat(result).containsExactly("x-custom" to "a")
        assertThat(result.any { it.first.equals(CONTENT_TYPE_HEADER, ignoreCase = true) }).isFalse()
    }

    @Test
    fun withoutContentEncodingStripsHeader() {
        val headers = mapOf(
            "content-encoding" to listOf("gzip"),
            "content-type" to listOf("application/proto"),
        )
        val stripped = headers.withoutContentEncoding()
        assertThat(stripped).doesNotContainKey("content-encoding")
        assertThat(stripped).containsKey("content-type")
    }

    @Test
    fun withoutContentEncodingKeepsCodingsCronetDoesNotDecode() {
        // Cronet does not transparently decode e.g. zstd, so the header must survive for
        // the protocol layer to handle (never silently swallow an unexpected coding).
        val headers = mapOf("content-encoding" to listOf("zstd"))
        assertThat(headers.withoutContentEncoding()).containsKey("content-encoding")
    }

    @Test
    fun withoutContentEncodingIgnoresIdentity() {
        val headers = mapOf("content-encoding" to listOf("identity"))
        assertThat(headers.withoutContentEncoding()).doesNotContainKey("content-encoding")
    }

    @Test
    fun contentTypeIsAddedWhenAbsent() {
        val result = headersToAdd(emptyMap(), "application/connect+proto")
        assertThat(result).containsExactly(CONTENT_TYPE_HEADER to "application/connect+proto")
    }

    @Test
    fun contentTypeIsNotDuplicatedWhenPresentInMetadata() {
        val headers = mapOf("Content-Type" to listOf("application/grpc-web+proto"))
        val result = headersToAdd(headers, "application/proto")
        assertThat(result).containsExactly("Content-Type" to "application/grpc-web+proto")
        assertThat(result.count { it.first.equals(CONTENT_TYPE_HEADER, ignoreCase = true) }).isEqualTo(1)
    }

    @Test
    fun pseudoHeadersAreDropped() {
        val headers = mapOf(
            ":method" to listOf("POST"),
            ":path" to listOf("/foo"),
            "x-real" to listOf("v"),
        )
        val result = headersToAdd(headers, "application/proto")
        assertThat(result.map { it.first }).doesNotContain(":method", ":path")
        assertThat(result).contains("x-real" to "v")
    }

    // --- Header multimap lower-casing ---

    @Test
    fun headerListLowerCasesKeysAndGroupsValues() {
        val list = listOf(
            entry("Content-Type", "application/proto"),
            entry("X-Custom", "a"),
            entry("x-custom", "b"),
        )
        val multimap = list.toLowerCaseKeysMultiMap()
        assertThat(multimap["content-type"]).containsExactly("application/proto")
        assertThat(multimap["x-custom"]).containsExactly("a", "b")
    }

    // --- ByteBuffer <-> okio bridging (AC7.2) ---

    @Test
    fun writeRemainingRoundTripsHeapByteBuffer() {
        val bytes = "hello, connect".toByteArray()
        val src = ByteBuffer.allocate(64)
        src.put(bytes)
        src.flip()
        val buffer = Buffer()
        buffer.writeRemaining(src)
        assertThat(buffer.readByteArray()).isEqualTo(bytes)
        assertThat(src.hasRemaining()).isFalse()
    }

    @Test
    fun writeRemainingRoundTripsDirectByteBuffer() {
        val bytes = ByteArray(1000) { (it % 256).toByte() }
        val src = ByteBuffer.allocateDirect(2048)
        src.put(bytes)
        src.flip()
        val buffer = Buffer()
        buffer.writeRemaining(src)
        assertThat(buffer.readByteArray()).isEqualTo(bytes)
    }

    @Test
    fun writeRemainingAccumulatesAcrossMultipleChunks() {
        val buffer = Buffer()
        val chunkA = ByteBuffer.allocateDirect(8).put("abc".toByteArray()).also { it.flip() }
        val chunkB = ByteBuffer.allocateDirect(8).put("defg".toByteArray()).also { it.flip() }
        buffer.writeRemaining(chunkA)
        buffer.writeRemaining(chunkB)
        assertThat(buffer.readUtf8()).isEqualTo("abcdefg")
    }

    @Test
    fun writeRemainingHandlesEmptyBuffer() {
        val buffer = Buffer()
        val src = ByteBuffer.allocateDirect(16)
        src.flip() // nothing written, no remaining
        buffer.writeRemaining(src)
        assertThat(buffer.size).isEqualTo(0)
    }

    // --- UploadDataProvider rewind/replay (AC7.3) and zero-length body (AC1.7) ---

    @Test
    fun uploadDataProviderSuppliesFullBody() {
        val bytes = "request body".toByteArray()
        val provider = BufferUploadDataProvider(bytes)
        assertThat(provider.length).isEqualTo(bytes.size.toLong())

        val sink = RecordingSink()
        val dst = ByteBuffer.allocate(bytes.size)
        provider.read(sink, dst)
        dst.flip()
        val got = ByteArray(dst.remaining())
        dst.get(got)
        assertThat(got).isEqualTo(bytes)
        assertThat(sink.readSucceeded).isEqualTo(1)
    }

    @Test
    fun uploadDataProviderSpansMultipleReads() {
        val bytes = ByteArray(10) { it.toByte() }
        val provider = BufferUploadDataProvider(bytes)
        val sink = RecordingSink()
        val collected = Buffer()

        // Read 4 bytes at a time.
        repeat(3) {
            val dst = ByteBuffer.allocate(4)
            provider.read(sink, dst)
            dst.flip()
            collected.writeRemaining(dst)
        }
        assertThat(collected.readByteArray()).isEqualTo(bytes)
        assertThat(sink.readSucceeded).isEqualTo(3)
    }

    @Test
    fun uploadDataProviderRewindReplaysFullBody() {
        val bytes = "replay me".toByteArray()
        val provider = BufferUploadDataProvider(bytes)
        val sink = RecordingSink()

        val first = ByteBuffer.allocate(bytes.size)
        provider.read(sink, first)

        provider.rewind(sink)
        assertThat(sink.rewindSucceeded).isEqualTo(1)

        val second = ByteBuffer.allocate(bytes.size)
        provider.read(sink, second)
        second.flip()
        val got = ByteArray(second.remaining())
        second.get(got)
        assertThat(got).isEqualTo(bytes)
    }

    @Test
    fun uploadDataProviderHandlesZeroLengthBody() {
        val provider = BufferUploadDataProvider(ByteArray(0))
        assertThat(provider.length).isEqualTo(0L)
        val sink = RecordingSink()
        val dst = ByteBuffer.allocate(16)
        provider.read(sink, dst)
        assertThat(sink.readSucceeded).isEqualTo(1)
        assertThat(dst.position()).isEqualTo(0)
    }

    // --- Error mapping (AC7.5) ---

    @Test
    fun timeoutErrorsMapToDeadlineExceeded() {
        assertThat(codeForNetworkErrorCode(NetworkException.ERROR_TIMED_OUT)).isEqualTo(Code.DEADLINE_EXCEEDED)
        assertThat(codeForNetworkErrorCode(NetworkException.ERROR_CONNECTION_TIMED_OUT)).isEqualTo(Code.DEADLINE_EXCEEDED)
    }

    @Test
    fun connectivityErrorsMapToUnavailable() {
        val unavailable = listOf(
            NetworkException.ERROR_HOSTNAME_NOT_RESOLVED,
            NetworkException.ERROR_INTERNET_DISCONNECTED,
            NetworkException.ERROR_CONNECTION_REFUSED,
            NetworkException.ERROR_CONNECTION_RESET,
            NetworkException.ERROR_CONNECTION_CLOSED,
            NetworkException.ERROR_ADDRESS_UNREACHABLE,
        )
        for (code in unavailable) {
            assertThat(codeForNetworkErrorCode(code)).isEqualTo(Code.UNAVAILABLE)
        }
    }

    @Test
    fun otherNetworkErrorsMapToUnknown() {
        assertThat(codeForNetworkErrorCode(NetworkException.ERROR_OTHER)).isEqualTo(Code.UNKNOWN)
        assertThat(codeForNetworkErrorCode(NetworkException.ERROR_NETWORK_CHANGED)).isEqualTo(Code.UNKNOWN)
    }

    @Test
    fun networkExceptionMapsViaErrorCode() {
        val ex = FakeNetworkException(NetworkException.ERROR_CONNECTION_REFUSED)
        assertThat(codeFromCronetException(ex)).isEqualTo(Code.UNAVAILABLE)
    }

    @Test
    fun nonNetworkCronetExceptionMapsToUnknown() {
        assertThat(codeFromCronetException(FakeCronetException())).isEqualTo(Code.UNKNOWN)
    }

    private fun entry(key: String, value: String): Map.Entry<String, String> = java.util.AbstractMap.SimpleImmutableEntry(key, value)

    private class RecordingSink : UploadDataSink() {
        var readSucceeded = 0
        var rewindSucceeded = 0
        override fun onReadSucceeded(finalChunk: Boolean) {
            readSucceeded++
        }
        override fun onReadError(exception: Exception) = throw AssertionError("unexpected read error", exception)
        override fun onRewindSucceeded() {
            rewindSucceeded++
        }
        override fun onRewindError(exception: Exception) = throw AssertionError("unexpected rewind error", exception)
    }

    private class FakeNetworkException(private val code: Int) : NetworkException("fake", null) {
        override fun getErrorCode(): Int = code
        override fun getCronetInternalErrorCode(): Int = 0
        override fun immediatelyRetryable(): Boolean = false
    }

    private class FakeCronetException : CronetException("fake", null)
}
