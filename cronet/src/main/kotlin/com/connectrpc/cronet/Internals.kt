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
import com.connectrpc.Headers
import okio.Buffer
import org.chromium.net.NetworkException
import org.chromium.net.UploadDataProvider
import org.chromium.net.UploadDataSink
import java.nio.ByteBuffer

/**
 * Determines whether a content-type indicates the gRPC protocol (as opposed to
 * gRPC-Web or Connect). gRPC carries its status in HTTP trailers, which are only
 * available via [org.chromium.net.BidirectionalStream]; everything else can use
 * [org.chromium.net.UrlRequest].
 *
 * Matches `application/grpc` and `application/grpc+...` but NOT `application/grpc-web...`.
 */
internal fun contentTypeIsGrpc(contentType: String): Boolean {
    return contentType.startsWith("application/grpc") &&
        !contentType.startsWith("application/grpc-web")
}

/**
 * Builds the list of headers to add to a Cronet request.
 *
 * - Multi-value headers are preserved (one pair per value).
 * - Pseudo-headers (names beginning with ":") are dropped; Cronet/HTTP2 owns those.
 * - `content-type` is emitted from [contentType] unless [headers] already carries one
 *   (case-insensitive), to avoid duplication.
 */
internal fun headersToAdd(headers: Headers, contentType: String): List<Pair<String, String>> {
    val result = ArrayList<Pair<String, String>>()
    var hasContentType = false
    for ((key, values) in headers) {
        if (key.startsWith(":")) {
            // Pseudo-header; leave it to Cronet.
            continue
        }
        if (key.equals(CONTENT_TYPE_HEADER, ignoreCase = true)) {
            hasContentType = true
        }
        for (value in values) {
            result.add(key to value)
        }
    }
    if (!hasContentType) {
        result.add(CONTENT_TYPE_HEADER to contentType)
    }
    return result
}

internal const val CONTENT_TYPE_HEADER = "content-type"

/**
 * Lower-cases header names and groups values into a multimap, matching the
 * semantics used by the okhttp driver. Cronet exposes headers (and trailers)
 * as a list of [Map.Entry] preserving order and duplicates.
 */
internal fun List<Map.Entry<String, String>>.toLowerCaseKeysMultiMap(): Map<String, List<String>> {
    return this.groupBy(
        { it.key.lowercase() },
        { it.value },
    )
}

/**
 * Maps a Cronet [NetworkException] error code to a Connect [Code], per the driver's
 * documented error-mapping table.
 */
internal fun codeForNetworkErrorCode(errorCode: Int): Code {
    return when (errorCode) {
        NetworkException.ERROR_TIMED_OUT,
        NetworkException.ERROR_CONNECTION_TIMED_OUT,
        -> Code.DEADLINE_EXCEEDED

        NetworkException.ERROR_HOSTNAME_NOT_RESOLVED,
        NetworkException.ERROR_INTERNET_DISCONNECTED,
        NetworkException.ERROR_CONNECTION_REFUSED,
        NetworkException.ERROR_CONNECTION_RESET,
        NetworkException.ERROR_CONNECTION_CLOSED,
        NetworkException.ERROR_ADDRESS_UNREACHABLE,
        -> Code.UNAVAILABLE

        else -> Code.UNKNOWN
    }
}

/**
 * Maps a throwable raised by Cronet (typically a [org.chromium.net.CronetException])
 * to a Connect [Code]. Cancellation is surfaced separately via the dedicated
 * `onCanceled` callback and is not handled here.
 */
internal fun codeFromCronetException(e: Throwable): Code {
    return if (e is NetworkException) {
        codeForNetworkErrorCode(e.errorCode)
    } else {
        Code.UNKNOWN
    }
}

/**
 * Writes the remaining bytes of [src] (which must be in read mode, i.e. flipped)
 * into this okio [Buffer], advancing the source position to its limit. Works for
 * both direct and heap [ByteBuffer]s, enabling lossless ByteBuffer↔okio bridging.
 */
internal fun Buffer.writeRemaining(src: ByteBuffer) {
    if (!src.hasRemaining()) {
        return
    }
    if (src.hasArray()) {
        write(src.array(), src.arrayOffset() + src.position(), src.remaining())
        src.position(src.limit())
    } else {
        val tmp = ByteArray(src.remaining())
        src.get(tmp)
        write(tmp)
    }
}

/**
 * A Cronet [UploadDataProvider] backed by a fixed byte snapshot of the request body.
 *
 * The snapshot is taken once when the provider is constructed so that [rewind] can
 * faithfully re-supply the full body for Cronet's internal replay (e.g. on redirect
 * or connection retry). Supports bodies that span multiple [read] calls and
 * zero-length bodies.
 */
internal class BufferUploadDataProvider(
    private val bytes: ByteArray,
) : UploadDataProvider() {
    private var position = 0

    override fun getLength(): Long = bytes.size.toLong()

    override fun read(uploadDataSink: UploadDataSink, byteBuffer: ByteBuffer) {
        val remaining = bytes.size - position
        val toCopy = minOf(byteBuffer.remaining(), remaining)
        if (toCopy > 0) {
            byteBuffer.put(bytes, position, toCopy)
            position += toCopy
        }
        // The body length is known (getLength() >= 0), so finalChunk is always false:
        // Cronet stops reading once it has consumed getLength() bytes.
        uploadDataSink.onReadSucceeded(false)
    }

    override fun rewind(uploadDataSink: UploadDataSink) {
        position = 0
        uploadDataSink.onRewindSucceeded()
    }
}
