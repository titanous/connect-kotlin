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

package com.connectrpc.conformance.client

import com.connectrpc.ProtocolClientConfig
import com.connectrpc.RequestCompression
import com.connectrpc.SerializationStrategy
import com.connectrpc.compression.GzipCompressionPool
import com.connectrpc.conformance.client.adapt.ClientCompatRequest
import com.connectrpc.conformance.client.adapt.ClientCompatRequest.Codec
import com.connectrpc.conformance.client.adapt.ClientCompatRequest.Compression
import com.connectrpc.http.Cancelable
import com.connectrpc.http.HTTPClientInterface
import com.connectrpc.http.Timeout
import com.connectrpc.impl.ProtocolClient
import com.connectrpc.protocols.GETConfiguration
import kotlin.time.Duration
import kotlin.time.DurationUnit
import kotlin.time.toDuration

/**
 * A driver-specific [HTTPClientInterface] together with a cleanup hook to run once
 * the RPC it serves has completed.
 */
class HttpClientResource(
    val httpClient: HTTPClientInterface,
    val close: () -> Unit = {},
)

/**
 * A ready-to-use [ProtocolClient] for a single conformance RPC, plus the cleanup hook
 * to invoke when the RPC is done.
 */
class ConformanceClient(
    val protocolClient: ProtocolClient,
    val close: () -> Unit,
)

/**
 * Seam that decouples the conformance client core from any specific HTTP driver
 * (okhttp on the JVM, Cronet on Android).
 *
 * Subclasses provide only the driver-specific HTTP client and its cleanup via
 * [createHttpClient] — including scheme/TLS/protocol selection unique to that driver.
 * The shared protocol/config derivation (host, GET, compression, timeout, verbose
 * tracing) lives here in [newClient], so the conformance core never references a
 * concrete driver.
 */
abstract class ConformanceTransport(
    protected val args: ClientArgs,
    private val serializationFactory: (Codec) -> SerializationStrategy,
) {
    /**
     * Builds the driver-specific [HTTPClientInterface] for [req], plus a cleanup hook
     * invoked once the RPC completes.
     */
    protected abstract fun createHttpClient(req: ClientCompatRequest): HttpClientResource

    /** Assembles a [ProtocolClient] for [req], applying the shared config derivation. */
    fun newClient(req: ClientCompatRequest): ConformanceClient {
        val resource = createHttpClient(req)
        val useTls = !req.serverTlsCert.isEmpty
        val scheme = if (useTls) "https" else "http"
        val host = "$scheme://${req.host}:${req.port}"

        var connectHttpClient: HTTPClientInterface = resource.httpClient
        args.verbose.withPrefix("http client interface: ").verbosity(3) {
            connectHttpClient = TracingHTTPClient(connectHttpClient, this)
        }

        val getConfig = if (req.useGetHttpMethod) GETConfiguration.Enabled else GETConfiguration.Disabled
        val requestCompression =
            if (req.compression == Compression.GZIP) {
                RequestCompression(0, GzipCompressionPool)
            } else {
                null
            }
        val compressionPools =
            if (req.compression == Compression.GZIP) {
                listOf(GzipCompressionPool)
            } else {
                emptyList()
            }

        var timeoutScheduler = Timeout.DEFAULT_SCHEDULER
        args.verbose.verbosity(3) {
            val verbosePrinter = this
            timeoutScheduler = object : Timeout.Scheduler {
                override fun scheduleTimeout(delay: Duration, action: Cancelable): Timeout {
                    verbosePrinter.println("Scheduling timeout in $delay...")
                    return Timeout.DEFAULT_SCHEDULER.scheduleTimeout(delay) {
                        verbosePrinter.println("Timeout elapsed! Cancelling...")
                        action()
                    }
                }
            }
        }

        val protocolClient = ProtocolClient(
            httpClient = connectHttpClient,
            ProtocolClientConfig(
                host = host,
                serializationStrategy = serializationFactory(req.codec),
                networkProtocol = req.protocol,
                getConfiguration = getConfig,
                requestCompression = requestCompression,
                compressionPools = compressionPools,
                timeoutScheduler = timeoutScheduler,
                timeoutOracle = {
                    if (req.timeoutMs == 0) {
                        null
                    } else {
                        req.timeoutMs.toDuration(DurationUnit.MILLISECONDS)
                    }
                },
            ),
        )
        return ConformanceClient(protocolClient, resource.close)
    }
}
