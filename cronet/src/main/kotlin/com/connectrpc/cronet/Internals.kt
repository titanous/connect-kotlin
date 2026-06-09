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
import java.util.concurrent.Executor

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
 * - Multi-value headers are combined into a single comma-separated value: Cronet's
 *   `addHeader` overwrites (rather than appends) on duplicate names, so emitting one
 *   pair per value would silently drop all but the last. Comma joining is the standard
 *   HTTP/gRPC list syntax and round-trips back to multiple values at the server.
 * - Pseudo-headers (names beginning with ":") are dropped; Cronet/HTTP2 owns those.
 * - `content-type` is emitted from [contentType] unless [headers] already carries one
 *   (case-insensitive), to avoid duplication. When [includeContentType] is false (GET
 *   requests, which have no body) it is never sent, even if present in [headers].
 */
internal fun headersToAdd(
    headers: Headers,
    contentType: String,
    includeContentType: Boolean = true,
): List<Pair<String, String>> {
    val result = ArrayList<Pair<String, String>>()
    var hasContentType = false
    for ((key, values) in headers) {
        if (key.startsWith(":")) {
            // Pseudo-header; leave it to Cronet.
            continue
        }
        if (key.equals(CONTENT_TYPE_HEADER, ignoreCase = true)) {
            hasContentType = true
            if (!includeContentType) {
                continue
            }
        }
        if (values.isEmpty()) {
            continue
        }
        result.add(key to values.joinToString(","))
    }
    if (includeContentType && !hasContentType) {
        result.add(CONTENT_TYPE_HEADER to contentType)
    }
    return result
}

internal const val CONTENT_TYPE_HEADER = "content-type"
internal const val CONTENT_ENCODING_HEADER = "content-encoding"

/**
 * Codings that Cronet transparently decodes on a [UrlRequest] response body.
 */
private val CRONET_DECODED_ENCODINGS = setOf("gzip", "x-gzip", "deflate", "br")

/**
 * Returns these headers with the `content-encoding` entry removed *only* when every coding
 * it lists is one Cronet transparently decodes (gzip/deflate/br).
 *
 * Cronet decodes those response bodies for [UrlRequest]s even when the application sets
 * its own `Accept-Encoding` (unlike okhttp) but leaves the `content-encoding` header in
 * place; stripping it then prevents the protocol layer from decompressing a body Cronet
 * already decompressed. Any other coding is left intact so the protocol layer can handle
 * it (and so an unexpected coding is never silently swallowed).
 */
internal fun Headers.withoutContentEncoding(): Headers {
    val encodings = this[CONTENT_ENCODING_HEADER] ?: return this
    val allDecodedByCronet = encodings
        .flatMap { value -> value.split(",") }
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() && it != "identity" }
        .all { it in CRONET_DECODED_ENCODINGS }
    return if (allDecodedByCronet) this - CONTENT_ENCODING_HEADER else this
}

/**
 * Wraps an [Executor] so that submitted tasks run one at a time, in submission order,
 * never concurrently.
 *
 * Cronet only guarantees that a request's callbacks are delivered in order if the
 * Executor it was given does not run them concurrently. The driver's shared executor may
 * be multi-threaded, so each request/stream wraps it in a fresh [SerializingExecutor]:
 * callbacks for a single request are serialized (fixing races between, e.g.,
 * `onResponseTrailersReceived` and `onSucceeded`), while different requests still run
 * concurrently on the underlying pool.
 */
internal class SerializingExecutor(private val delegate: Executor) : Executor {
    private val lock = Any()
    private val queue = ArrayDeque<Runnable>()
    private var draining = false

    override fun execute(command: Runnable) {
        synchronized(lock) {
            queue.addLast(command)
            if (draining) {
                return
            }
            draining = true
        }
        delegate.execute {
            while (true) {
                val task = synchronized(lock) {
                    val next = queue.removeFirstOrNull()
                    if (next == null) {
                        draining = false
                    }
                    next
                } ?: return@execute
                // A throwing task must not abort draining (that would strand queued
                // callbacks and hang the request); isolate each task's failure.
                try {
                    task.run()
                } catch (_: Throwable) {
                }
            }
        }
    }
}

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
