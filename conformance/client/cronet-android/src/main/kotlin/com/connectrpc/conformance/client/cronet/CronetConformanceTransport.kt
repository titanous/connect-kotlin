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

package com.connectrpc.conformance.client.cronet

import com.connectrpc.SerializationStrategy
import com.connectrpc.conformance.client.ClientArgs
import com.connectrpc.conformance.client.ConformanceTransport
import com.connectrpc.conformance.client.HttpClientResource
import com.connectrpc.conformance.client.adapt.ClientCompatRequest
import com.connectrpc.conformance.client.adapt.ClientCompatRequest.Codec
import com.connectrpc.cronet.ConnectCronetClient
import org.chromium.net.CronetEngine
import java.util.concurrent.Executor

/**
 * The Android Cronet implementation of [ConformanceTransport], used by the on-device
 * instrumented conformance tests.
 *
 * Unlike the okhttp transport, this driver does not consume the per-request
 * `server_tls_cert`: TLS trust is established at build time via the Network Security
 * Config anchor bundled in the test APK. Client-certificate mTLS is unsupported
 * (those cases are excluded by the conformance feature config).
 *
 * The [cronetEngine] and [executor] are shared across all requests and owned by the
 * caller (the instrumented test), so per-request cleanup is a no-op.
 */
class CronetConformanceTransport(
    args: ClientArgs,
    serializationFactory: (Codec) -> SerializationStrategy,
    private val cronetEngine: CronetEngine,
    private val executor: Executor,
) : ConformanceTransport(args, serializationFactory) {
    override fun createHttpClient(req: ClientCompatRequest): HttpClientResource {
        return HttpClientResource(ConnectCronetClient(cronetEngine, executor))
    }
}
