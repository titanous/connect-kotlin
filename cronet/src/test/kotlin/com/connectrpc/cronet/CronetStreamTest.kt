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
import com.connectrpc.StreamResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okio.Buffer
import org.assertj.core.api.Assertions.assertThat
import org.chromium.net.BidirectionalStream
import org.chromium.net.UrlResponseInfo
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CronetStreamTest {
    // Runs tasks inline; the next-read posts in CronetStream just call straight through.
    private val directExecutor = Executor { it.run() }

    @Test
    fun emitsHeadersMessagesThenCompleteWithTrailers() = runBlockingTest {
        val results = CopyOnWriteArrayList<StreamResult<Buffer>>()
        val cronetStream = CronetStream({ results.add(it) }, directExecutor)
        val fake = FakeBidirectionalStream()
        cronetStream.attach(fake)

        val cb = cronetStream.callback
        cb.onResponseHeadersReceived(fake, response(200, mapOf("content-type" to "application/grpc")))
        // Two enveloped messages coalesced into one read.
        val payload = envelope("one".toByteArray()) + envelope("two".toByteArray())
        // Cronet delivers trailers before the end-of-stream read, and the response is
        // complete at end-of-stream (onSucceeded may not fire while the send side is open).
        cb.onResponseTrailersReceived(fake, response(200), headerBlock(mapOf("grpc-status" to "0")))
        cb.onReadCompleted(fake, response(200), readBuffer(payload), true)

        awaitResults(results, 4)
        assertThat(results[0]).isInstanceOf(StreamResult.Headers::class.java)
        assertThat((results[0] as StreamResult.Headers).headers["content-type"]).containsExactly("application/grpc")
        assertThat(results[1]).isInstanceOf(StreamResult.Message::class.java)
        assertThat(results[2]).isInstanceOf(StreamResult.Message::class.java)
        val complete = results[3] as StreamResult.Complete
        assertThat(complete.cause).isNull()
        assertThat(complete.trailers["grpc-status"]).containsExactly("0")
    }

    @Test
    fun nonOkStatusEmitsCompleteWithMappedCode() = runBlockingTest {
        val results = CopyOnWriteArrayList<StreamResult<Buffer>>()
        val cronetStream = CronetStream({ results.add(it) }, directExecutor)
        val fake = FakeBidirectionalStream()
        cronetStream.attach(fake)

        cronetStream.callback.onResponseHeadersReceived(fake, response(404))

        awaitResults(results, 2)
        assertThat(results[0]).isInstanceOf(StreamResult.Headers::class.java)
        val complete = results[1] as StreamResult.Complete
        assertThat(complete.cause?.code).isEqualTo(Code.fromHTTPStatus(404))
        assertThat(fake.canceled).isTrue()
    }

    @Test
    fun truncatedFrameAtEndOfStreamCompletesWithError() = runBlockingTest {
        val results = CopyOnWriteArrayList<StreamResult<Buffer>>()
        val cronetStream = CronetStream({ results.add(it) }, directExecutor)
        val fake = FakeBidirectionalStream()
        cronetStream.attach(fake)

        val cb = cronetStream.callback
        cb.onResponseHeadersReceived(fake, response(200, mapOf("content-type" to "application/grpc")))
        // Header declares a 5-byte body but only 2 body bytes arrive before end-of-stream.
        val truncated = byteArrayOf(0, 0, 0, 0, 5, 1, 2)
        cb.onReadCompleted(fake, response(200), readBuffer(truncated), true)

        awaitResults(results, 2)
        val complete = results.last() as StreamResult.Complete
        assertThat(complete.cause?.code).isEqualTo(Code.INTERNAL_ERROR)
    }

    @Test
    fun cancelEmitsCanceledComplete() = runBlockingTest {
        val results = CopyOnWriteArrayList<StreamResult<Buffer>>()
        val cronetStream = CronetStream({ results.add(it) }, directExecutor)
        val fake = FakeBidirectionalStream()
        cronetStream.attach(fake)

        cronetStream.asStream().receiveClose()
        assertThat(fake.canceled).isTrue()

        cronetStream.callback.onCanceled(fake, null)
        awaitResults(results, 1)
        val complete = results.last() as StreamResult.Complete
        assertThat(complete.cause?.code).isEqualTo(Code.CANCELED)
    }

    @Test
    fun deferNextReadUntilConsumerDrains() = runBlockingTest {
        // The consumer blocks while delivering the first message; the next Cronet read must
        // be withheld until it drains, applying backpressure to the network.
        val gate = CountDownLatch(1)
        val results = CopyOnWriteArrayList<StreamResult<Buffer>>()
        val cronetStream = CronetStream({ result ->
            results.add(result)
            if (result is StreamResult.Message) {
                gate.await()
            }
        }, directExecutor)
        val fake = FakeBidirectionalStream()
        cronetStream.attach(fake)

        val cb = cronetStream.callback
        cb.onResponseHeadersReceived(fake, response(200, mapOf("content-type" to "application/grpc")))
        assertThat(fake.readCount.get()).isEqualTo(1) // initial read issued
        cb.onReadCompleted(fake, response(200), readBuffer(envelope("a".toByteArray())), false)

        // Consumer is parked delivering the message; no further read may be issued.
        awaitCondition { results.any { it is StreamResult.Message } }
        assertThat(fake.readCount.get()).isEqualTo(1)

        gate.countDown() // let the consumer finish; the next read is now issued
        awaitCondition { fake.readCount.get() == 2 }
        assertThat(fake.readCount.get()).isEqualTo(2)
    }

    @Test
    fun sendClosePerformsEmptyEndOfStreamWrite() = runBlockingTest {
        val cronetStream = CronetStream({ }, directExecutor)
        val fake = FakeBidirectionalStream()
        cronetStream.attach(fake)
        cronetStream.callback.onStreamReady(fake)

        val stream = cronetStream.asStream()
        val job = launch(Dispatchers.IO) { stream.sendClose() }
        fake.awaitWrite()
        assertThat(fake.lastEndOfStream).isTrue()
        assertThat(fake.lastWritten!!.remaining()).isEqualTo(0)
        // Backpressure: completing the write lets sendClose return.
        cronetStream.callback.onWriteCompleted(fake, null, fake.lastWritten!!, true)
        job.join()
        assertThat(stream.isSendClosed()).isTrue()
    }

    @Test
    fun sendHonorsWriteBackpressure() = runBlockingTest {
        val cronetStream = CronetStream({ }, directExecutor)
        val fake = FakeBidirectionalStream()
        cronetStream.attach(fake)
        cronetStream.callback.onStreamReady(fake)

        val stream = cronetStream.asStream()
        var sendReturned = false
        val job = launch(Dispatchers.IO) {
            stream.send(Buffer().also { it.writeUtf8("payload") })
            sendReturned = true
        }
        fake.awaitWrite()
        // The write was issued, but send must not return until onWriteCompleted.
        Thread.sleep(50)
        assertThat(sendReturned).isFalse()
        assertThat(fake.lastEndOfStream).isFalse()

        cronetStream.callback.onWriteCompleted(fake, null, fake.lastWritten!!, false)
        job.join()
        assertThat(sendReturned).isTrue()
    }

    // Wraps runBlocking so the @Test methods return Unit (JUnit 4 requires void).
    private fun runBlockingTest(block: suspend CoroutineScope.() -> Unit) {
        runBlocking { block() }
    }

    // Results are delivered by CronetStream's consumer coroutine (Dispatchers.Default), so
    // wait for the expected count rather than asserting immediately (avoids scheduler flakiness).
    private fun awaitResults(results: List<StreamResult<Buffer>>, atLeast: Int, timeoutMs: Long = 2_000) {
        val deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000
        while (results.size < atLeast && System.nanoTime() < deadlineNanos) {
            Thread.sleep(5)
        }
        check(results.size >= atLeast) { "expected >= $atLeast results, got ${results.size}" }
    }

    private fun awaitCondition(timeoutMs: Long = 2_000, predicate: () -> Boolean) {
        val deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000
        while (!predicate() && System.nanoTime() < deadlineNanos) {
            Thread.sleep(5)
        }
        check(predicate()) { "condition not met within ${timeoutMs}ms" }
    }

    private fun envelope(payload: ByteArray): ByteArray {
        val buffer = Buffer()
        buffer.writeByte(0)
        buffer.writeInt(payload.size)
        buffer.write(payload)
        return buffer.readByteArray()
    }

    private fun readBuffer(bytes: ByteArray): ByteBuffer {
        // Mimic Cronet handing back a buffer it wrote into (position advanced).
        val bb = ByteBuffer.allocateDirect(bytes.size.coerceAtLeast(1))
        bb.put(bytes)
        return bb
    }

    private fun response(status: Int, headers: Map<String, String> = emptyMap()): UrlResponseInfo = FakeUrlResponseInfo(status, headers)

    private fun headerBlock(headers: Map<String, String>): UrlResponseInfo.HeaderBlock = FakeHeaderBlock(headers)

    private class FakeBidirectionalStream : BidirectionalStream() {
        @Volatile var lastWritten: ByteBuffer? = null

        @Volatile var lastEndOfStream: Boolean = false

        @Volatile var canceled: Boolean = false
        val readCount = AtomicInteger(0)
        private val writeLatch = CountDownLatch(1)

        fun awaitWrite() {
            check(writeLatch.await(5, TimeUnit.SECONDS)) { "write was not issued" }
        }

        override fun start() {}
        override fun read(buffer: ByteBuffer) {
            readCount.incrementAndGet()
        }
        override fun write(buffer: ByteBuffer, endOfStream: Boolean) {
            lastWritten = buffer
            lastEndOfStream = endOfStream
            writeLatch.countDown()
        }
        override fun flush() {}
        override fun cancel() {
            canceled = true
        }
        override fun isDone(): Boolean = false
    }

    private class FakeUrlResponseInfo(
        private val status: Int,
        private val headers: Map<String, String>,
    ) : UrlResponseInfo() {
        override fun getUrl(): String = "https://example.test"
        override fun getUrlChain(): List<String> = listOf(url)
        override fun getHttpStatusCode(): Int = status
        override fun getHttpStatusText(): String = ""
        override fun getAllHeadersAsList(): List<Map.Entry<String, String>> = headers.entries.map { java.util.AbstractMap.SimpleImmutableEntry(it.key, it.value) }
        override fun getAllHeaders(): Map<String, List<String>> = headers.mapValues { listOf(it.value) }
        override fun wasCached(): Boolean = false
        override fun getNegotiatedProtocol(): String = "h2"
        override fun getProxyServer(): String = ""
        override fun getReceivedByteCount(): Long = 0
    }

    private class FakeHeaderBlock(private val headers: Map<String, String>) : UrlResponseInfo.HeaderBlock() {
        override fun getAsList(): List<Map.Entry<String, String>> = headers.entries.map { java.util.AbstractMap.SimpleImmutableEntry(it.key, it.value) }
        override fun getAsMap(): Map<String, List<String>> = headers.mapValues { listOf(it.value) }
    }
}
