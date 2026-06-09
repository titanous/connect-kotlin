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
import com.connectrpc.ConnectException
import com.connectrpc.StreamResult
import com.connectrpc.http.Cancelable
import com.connectrpc.http.HTTPClientInterface
import com.connectrpc.http.HTTPMethod
import com.connectrpc.http.HTTPRequest
import com.connectrpc.http.HTTPResponse
import com.connectrpc.http.Stream
import com.connectrpc.http.UnaryHTTPRequest
import okio.Buffer
import org.chromium.net.CronetEngine
import org.chromium.net.CronetException
import org.chromium.net.UrlRequest
import org.chromium.net.UrlResponseInfo
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * The Cronet (Google Play Services) implementation of [HTTPClientInterface].
 *
 * This is an Android-only driver, an alternative to the JVM `connect-kotlin-okhttp`
 * driver. It supports the Connect, gRPC, and gRPC-Web protocols over unary and all
 * streaming styles.
 *
 * Routing is keyed off the request content-type:
 * - `stream()` always uses [org.chromium.net.BidirectionalStream] (needs HTTP/2 + trailers).
 * - `unary()` with a gRPC content-type uses [org.chromium.net.BidirectionalStream]
 *   (gRPC carries its status in HTTP trailers).
 * - `unary()` with any other content-type (Connect, gRPC-Web) uses
 *   [org.chromium.net.UrlRequest], which preserves GET, HTTP/1.1, and plaintext.
 *
 * Deadlines are owned by the protocol layer's timeout scheduler plus `cancel()`;
 * Cronet exposes no per-request timeout API.
 *
 * Limitations: client-certificate mTLS and cleartext HTTP/2 (h2c) are not supported,
 * and streaming requires HTTP/2 (Cronet's BidirectionalStream is HTTP/2/QUIC-only).
 * See the module README for details and setup via `CronetProviderInstaller`.
 *
 * @param cronetEngine The [CronetEngine] used to issue requests and streams.
 * @param executor The [Executor] on which Cronet callbacks run. Defaults to a small
 *   pool of daemon threads. `allowDirectExecutor()` is intentionally not used.
 */
class ConnectCronetClient(
    private val cronetEngine: CronetEngine,
    private val executor: Executor = defaultExecutor(),
) : HTTPClientInterface {

    override fun unary(request: UnaryHTTPRequest, onResult: (HTTPResponse) -> Unit): Cancelable {
        return if (contentTypeIsGrpc(request.contentType)) {
            unaryViaBidirectionalStream(request, onResult)
        } else {
            unaryViaUrlRequest(request, onResult)
        }
    }

    override fun stream(
        request: HTTPRequest,
        duplex: Boolean,
        onResult: suspend (StreamResult<Buffer>) -> Unit,
    ): Stream {
        return newBidirectionalStream(cronetEngine, executor, request, onResult)
    }

    private fun unaryViaBidirectionalStream(request: UnaryHTTPRequest, onResult: (HTTPResponse) -> Unit): Cancelable {
        // Implemented in phase 3 (gRPC unary needs HTTP trailers from BidirectionalStream).
        return grpcUnaryViaBidirectionalStream(cronetEngine, executor, request, onResult)
    }

    private fun unaryViaUrlRequest(request: UnaryHTTPRequest, onResult: (HTTPResponse) -> Unit): Cancelable {
        val callback = UnaryUrlRequestCallback(onResult)
        // Serialize this request's callbacks so body reads and completion never race.
        val callbackExecutor = SerializingExecutor(executor)
        val builder = cronetEngine
            .newUrlRequestBuilder(request.url.toString(), callback, callbackExecutor)
            .setHttpMethod(request.httpMethod.string)
        // GET requests carry no body and must not send a content-type header.
        val includeContentType = request.httpMethod == HTTPMethod.POST
        for ((name, value) in headersToAdd(request.headers, request.contentType, includeContentType)) {
            builder.addHeader(name, value)
        }
        if (request.httpMethod == HTTPMethod.POST) {
            // Snapshot the body so rewind() can replay it, leaving the original intact.
            val bodyBytes = request.message.copy().readByteArray()
            builder.setUploadDataProvider(BufferUploadDataProvider(bodyBytes), callbackExecutor)
        }
        val urlRequest = builder.build()
        urlRequest.start()
        return { urlRequest.cancel() }
    }

    private companion object {
        private const val READ_BUFFER_SIZE = 32 * 1024

        private val threadCounter = AtomicLong(0)

        private fun defaultExecutor(): Executor {
            return Executors.newCachedThreadPool { runnable ->
                Thread(runnable, "connect-cronet-${threadCounter.incrementAndGet()}").apply {
                    isDaemon = true
                }
            }
        }
    }

    /**
     * Accumulates a unary response body as raw bytes (no de-enveloping) into a single
     * [Buffer], matching the okhttp unary contract. Trailers are left to the protocol
     * layer (gRPC-Web carries them in-body; Connect carries them in headers/body).
     */
    private class UnaryUrlRequestCallback(
        private val onResult: (HTTPResponse) -> Unit,
    ) : UrlRequest.Callback() {
        private val body = Buffer()
        private val completed = AtomicBoolean(false)

        override fun onRedirectReceived(request: UrlRequest, info: UrlResponseInfo, newLocationUrl: String) {
            request.followRedirect()
        }

        override fun onResponseStarted(request: UrlRequest, info: UrlResponseInfo) {
            request.read(ByteBuffer.allocateDirect(READ_BUFFER_SIZE))
        }

        override fun onReadCompleted(request: UrlRequest, info: UrlResponseInfo, byteBuffer: ByteBuffer) {
            byteBuffer.flip()
            body.writeRemaining(byteBuffer)
            byteBuffer.clear()
            request.read(byteBuffer)
        }

        override fun onSucceeded(request: UrlRequest, info: UrlResponseInfo) {
            deliver(info, null)
        }

        override fun onFailed(request: UrlRequest, info: UrlResponseInfo?, error: CronetException) {
            deliver(
                info,
                ConnectException(
                    code = codeFromCronetException(error),
                    message = error.message,
                    exception = error,
                ),
            )
        }

        override fun onCanceled(request: UrlRequest, info: UrlResponseInfo?) {
            deliver(
                info,
                ConnectException(code = Code.CANCELED, message = "request canceled"),
            )
        }

        private fun deliver(info: UrlResponseInfo?, cause: ConnectException?) {
            if (!completed.compareAndSet(false, true)) {
                return
            }
            // Cronet already decoded any content-encoding; strip the header so the
            // protocol layer does not try to decompress the (now plain) body again.
            val headers = (info?.allHeadersAsList?.toLowerCaseKeysMultiMap() ?: emptyMap())
                .withoutContentEncoding()
            onResult(
                HTTPResponse(
                    status = info?.httpStatusCode,
                    headers = headers,
                    message = body,
                    trailers = emptyMap(),
                    cause = cause,
                ),
            )
        }
    }
}
