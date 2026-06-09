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
import com.connectrpc.Trailers
import com.connectrpc.http.Cancelable
import com.connectrpc.http.HTTPMethod
import com.connectrpc.http.HTTPRequest
import com.connectrpc.http.HTTPResponse
import com.connectrpc.http.Stream
import com.connectrpc.http.UnaryHTTPRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.Buffer
import org.chromium.net.BidirectionalStream
import org.chromium.net.CronetEngine
import org.chromium.net.CronetException
import org.chromium.net.UrlResponseInfo
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private const val READ_BUFFER_SIZE = 32 * 1024

/**
 * Opens a streaming RPC over a Cronet [BidirectionalStream] and adapts it to the
 * connect-kotlin [Stream] contract. Streaming requires HTTP/2 (BidirectionalStream
 * is HTTP/2/QUIC-only).
 */
internal fun newBidirectionalStream(
    cronetEngine: CronetEngine,
    executor: Executor,
    request: HTTPRequest,
    onResult: suspend (StreamResult<Buffer>) -> Unit,
): Stream {
    val handler = CronetStream(onResult)
    // Serialize this stream's callbacks; Cronet only delivers them in order when the
    // executor never runs them concurrently.
    val callbackExecutor = SerializingExecutor(executor)
    val builder = cronetEngine
        .newBidirectionalStreamBuilder(request.url.toString(), handler.callback, callbackExecutor)
        .setHttpMethod(HTTPMethod.POST.string) // streams are always POSTs
        .delayRequestHeadersUntilFirstFlush(true)
    for ((name, value) in headersToAdd(request.headers, request.contentType)) {
        builder.addHeader(name, value)
    }
    val stream = builder.build()
    handler.attach(stream)
    stream.start()
    return handler.asStream()
}

/**
 * Issues a gRPC unary RPC over a [BidirectionalStream] (required because gRPC carries
 * its status in HTTP trailers, which are only available on bidi). The request body is
 * a single, already-enveloped message sent with end-of-stream; the response body is
 * accumulated as raw bytes into one [Buffer] (matching the okhttp unary contract,
 * i.e. no de-enveloping), and HTTP trailers are surfaced in [HTTPResponse.trailers].
 */
internal fun grpcUnaryViaBidirectionalStream(
    cronetEngine: CronetEngine,
    executor: Executor,
    request: UnaryHTTPRequest,
    onResult: (HTTPResponse) -> Unit,
): Cancelable {
    val bytes = request.message.copy().readByteArray()
    val callback = GrpcUnaryCallback(onResult, bytes)
    // Serialize callbacks so trailers (onResponseTrailersReceived) are always visible
    // before completion (onSucceeded); Cronet requires a non-concurrent executor.
    val callbackExecutor = SerializingExecutor(executor)
    val builder = cronetEngine
        .newBidirectionalStreamBuilder(request.url.toString(), callback, callbackExecutor)
        .setHttpMethod(HTTPMethod.POST.string)
        .delayRequestHeadersUntilFirstFlush(true)
    for ((name, value) in headersToAdd(request.headers, request.contentType)) {
        builder.addHeader(name, value)
    }
    val stream = builder.build()
    callback.attach(stream)
    stream.start()
    return { stream.cancel() }
}

/**
 * Adapts a Cronet [BidirectionalStream] to a connect-kotlin [Stream], translating
 * send/sendClose/receiveClose into write/flush/cancel and honoring `onWriteCompleted`
 * backpressure. Response headers, reframed messages, and completion (trailers or a
 * mapped error) are surfaced via [onResult].
 */
internal class CronetStream(
    onResult: suspend (StreamResult<Buffer>) -> Unit,
) {
    private val reframer = EnvelopeReframer()
    private val writeMutex = Mutex()
    private val streamReady = CompletableDeferred<Unit>()
    private val pendingWrite = AtomicReference<CompletableDeferred<Unit>?>(null)
    private val completed = AtomicBoolean(false)
    private var sendClosed = false

    @Volatile
    private var trailers: Trailers = emptyMap()
    private lateinit var stream: BidirectionalStream

    // Results are handed off to a dedicated consumer coroutine rather than invoked
    // directly from Cronet's callbacks. Cronet callbacks must never block (a blocked
    // callback thread would stall onWriteCompleted and deadlock a full-duplex stream),
    // and suspending onResult here would do exactly that. The unbounded channel keeps a
    // single FIFO ordering of Headers -> Message* -> Complete; the consumer applies
    // backpressure to the application without holding up the network thread.
    private val results = Channel<StreamResult<Buffer>>(Channel.UNLIMITED)
    private val consumerScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    init {
        consumerScope.launch {
            try {
                for (result in results) {
                    onResult(result)
                }
            } finally {
                consumerScope.cancel()
            }
        }
    }

    val callback = object : BidirectionalStream.Callback() {
        override fun onStreamReady(stream: BidirectionalStream) {
            streamReady.complete(Unit)
        }

        override fun onResponseHeadersReceived(stream: BidirectionalStream, info: UrlResponseInfo) {
            val headers = info.allHeadersAsList.toLowerCaseKeysMultiMap()
            val status = info.httpStatusCode
            emit(StreamResult.Headers(headers))
            if (status != 200) {
                emitComplete(
                    ConnectException(
                        code = Code.fromHTTPStatus(status),
                        message = "unexpected HTTP status: $status ${info.httpStatusText}",
                        metadata = headers,
                    ),
                )
                stream.cancel()
                return
            }
            stream.read(ByteBuffer.allocateDirect(READ_BUFFER_SIZE))
        }

        override fun onReadCompleted(
            stream: BidirectionalStream,
            info: UrlResponseInfo,
            byteBuffer: ByteBuffer,
            endOfStream: Boolean,
        ) {
            byteBuffer.flip()
            val messages = reframer.push(byteBuffer)
            for (message in messages) {
                emit(StreamResult.Message(message))
            }
            if (endOfStream) {
                // The server has finished responding. Any HTTP trailers are guaranteed to
                // have been delivered (onResponseTrailersReceived precedes the end-of-stream
                // read), so the response is complete now. We deliberately complete here
                // rather than waiting for onSucceeded: onSucceeded only fires once BOTH
                // directions close, but the request (send) side may still be open (e.g. a
                // server-streaming RPC, or a server that ends early), which would hang the
                // RPC forever. The protocol layer cancels the half-open stream via
                // onReceiveClose once it observes this completion.
                emitComplete(null)
            } else {
                byteBuffer.clear()
                stream.read(byteBuffer)
            }
        }

        override fun onWriteCompleted(
            stream: BidirectionalStream,
            info: UrlResponseInfo?,
            byteBuffer: ByteBuffer,
            endOfStream: Boolean,
        ) {
            pendingWrite.getAndSet(null)?.complete(Unit)
        }

        override fun onResponseTrailersReceived(
            stream: BidirectionalStream,
            info: UrlResponseInfo,
            trailers: UrlResponseInfo.HeaderBlock,
        ) {
            this@CronetStream.trailers = trailers.asList.toLowerCaseKeysMultiMap()
        }

        override fun onSucceeded(stream: BidirectionalStream, info: UrlResponseInfo) {
            emitComplete(null)
        }

        override fun onFailed(stream: BidirectionalStream, info: UrlResponseInfo?, error: CronetException) {
            emitComplete(
                ConnectException(
                    code = codeFromCronetException(error),
                    message = error.message,
                    exception = error,
                ),
            )
        }

        override fun onCanceled(stream: BidirectionalStream, info: UrlResponseInfo?) {
            emitComplete(ConnectException(code = Code.CANCELED, message = "stream canceled"))
        }
    }

    fun attach(stream: BidirectionalStream) {
        this.stream = stream
    }

    fun asStream(): Stream = Stream(
        onSend = { buffer -> doSend(buffer) },
        onSendClose = { doSendClose() },
        onReceiveClose = { doReceiveClose() },
    )

    private suspend fun doSend(buffer: Buffer): Result<Unit> {
        streamReady.await()
        val bytes = buffer.readByteArray()
        return writeMutex.withLock {
            if (completed.get()) {
                Result.failure(IOException("cannot send: stream is closed"))
            } else {
                val byteBuffer = ByteBuffer.allocateDirect(bytes.size)
                byteBuffer.put(bytes)
                byteBuffer.flip()
                awaitWrite(byteBuffer, endOfStream = false)
                Result.success(Unit)
            }
        }
    }

    private suspend fun doSendClose() {
        try {
            streamReady.await()
            writeMutex.withLock {
                if (completed.get() || sendClosed) {
                    return@withLock
                }
                sendClosed = true
                // Half-close the send side: an empty final write carries end-of-stream.
                awaitWrite(ByteBuffer.allocateDirect(0), endOfStream = true)
            }
        } catch (_: Throwable) {
            // The stream already failed or was canceled; nothing to half-close.
        }
    }

    private suspend fun doReceiveClose() {
        // Canceling stops reads and implicitly closes the send side.
        stream.cancel()
    }

    /** Writes [byteBuffer] and suspends until Cronet reports the write completed (backpressure). */
    private suspend fun awaitWrite(byteBuffer: ByteBuffer, endOfStream: Boolean) {
        val done = CompletableDeferred<Unit>()
        pendingWrite.set(done)
        stream.write(byteBuffer, endOfStream)
        stream.flush()
        done.await()
    }

    private fun emit(result: StreamResult<Buffer>) {
        // Non-blocking handoff to the consumer coroutine; UNLIMITED channel never rejects.
        results.trySend(result)
    }

    private fun emitComplete(cause: ConnectException?) {
        if (!completed.compareAndSet(false, true)) {
            return
        }
        // Unblock any in-flight or future send so it fails fast instead of hanging.
        streamReady.complete(Unit)
        pendingWrite.getAndSet(null)?.completeExceptionally(
            cause ?: IOException("stream completed"),
        )
        emit(StreamResult.Complete(cause = cause, trailers = trailers))
        // No further results will be produced; closing lets the consumer finish draining.
        results.close()
    }
}

/**
 * Cronet [BidirectionalStream.Callback] for the gRPC unary path. Sends the whole
 * enveloped request body with end-of-stream once the stream is ready, accumulates the
 * raw response body, and surfaces HTTP trailers in the resulting [HTTPResponse].
 */
private class GrpcUnaryCallback(
    private val onResult: (HTTPResponse) -> Unit,
    private val requestBody: ByteArray,
) : BidirectionalStream.Callback() {
    private val body = Buffer()
    private val completed = AtomicBoolean(false)

    @Volatile
    private var trailers: Trailers = emptyMap()
    private lateinit var stream: BidirectionalStream

    fun attach(stream: BidirectionalStream) {
        this.stream = stream
    }

    override fun onStreamReady(stream: BidirectionalStream) {
        val byteBuffer = ByteBuffer.allocateDirect(requestBody.size)
        byteBuffer.put(requestBody)
        byteBuffer.flip()
        stream.write(byteBuffer, true)
        stream.flush()
    }

    override fun onResponseHeadersReceived(stream: BidirectionalStream, info: UrlResponseInfo) {
        stream.read(ByteBuffer.allocateDirect(READ_BUFFER_SIZE))
    }

    override fun onReadCompleted(
        stream: BidirectionalStream,
        info: UrlResponseInfo,
        byteBuffer: ByteBuffer,
        endOfStream: Boolean,
    ) {
        byteBuffer.flip()
        body.writeRemaining(byteBuffer)
        if (!endOfStream) {
            byteBuffer.clear()
            stream.read(byteBuffer)
        }
    }

    override fun onWriteCompleted(
        stream: BidirectionalStream,
        info: UrlResponseInfo?,
        byteBuffer: ByteBuffer,
        endOfStream: Boolean,
    ) {
        // Single write of the full body; nothing further to send.
    }

    override fun onResponseTrailersReceived(
        stream: BidirectionalStream,
        info: UrlResponseInfo,
        trailers: UrlResponseInfo.HeaderBlock,
    ) {
        this.trailers = trailers.asList.toLowerCaseKeysMultiMap()
    }

    override fun onSucceeded(stream: BidirectionalStream, info: UrlResponseInfo) {
        deliver(info, null)
    }

    override fun onFailed(stream: BidirectionalStream, info: UrlResponseInfo?, error: CronetException) {
        deliver(
            info,
            ConnectException(
                code = codeFromCronetException(error),
                message = error.message,
                exception = error,
            ),
        )
    }

    override fun onCanceled(stream: BidirectionalStream, info: UrlResponseInfo?) {
        deliver(info, ConnectException(code = Code.CANCELED, message = "request canceled"))
    }

    private fun deliver(info: UrlResponseInfo?, cause: ConnectException?) {
        if (!completed.compareAndSet(false, true)) {
            return
        }
        onResult(
            HTTPResponse(
                status = info?.httpStatusCode,
                headers = info?.allHeadersAsList?.toLowerCaseKeysMultiMap() ?: emptyMap(),
                message = body,
                trailers = trailers,
                cause = cause,
            ),
        )
    }
}
