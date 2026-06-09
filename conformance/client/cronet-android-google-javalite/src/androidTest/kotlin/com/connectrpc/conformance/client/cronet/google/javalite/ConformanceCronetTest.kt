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

package com.connectrpc.conformance.client.cronet.google.javalite

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.connectrpc.conformance.client.Client
import com.connectrpc.conformance.client.ClientArgs
import com.connectrpc.conformance.client.ConformanceClientLoop
import com.connectrpc.conformance.client.cronet.CronetConformanceTransport
import com.connectrpc.conformance.client.javalite.JavaLiteHelpers
import com.connectrpc.conformance.client.javalite.JavaLiteInvoker
import com.google.android.gms.net.CronetProviderInstaller
import com.google.android.gms.tasks.Tasks
import org.chromium.net.CronetEngine
import org.junit.Test
import org.junit.runner.RunWith
import java.net.ServerSocket
import java.util.concurrent.Executors

/**
 * On-device conformance entry point for the google-javalite variant.
 *
 * This is not a self-checking test: it serves the [ConformanceClientLoop] over a
 * control socket that the host-side bridge connects to (via `adb forward`). The actual
 * pass/fail verdict is produced by `connectconformance` on the host. The
 * instrumentation is parameterized via `-e` arguments:
 * - `style`: unary invoke style (`suspend`, `callback`, or `blocking`).
 * - `port`: the device control port the bridge reaches through `adb forward`.
 */
@RunWith(AndroidJUnit4::class)
class ConformanceCronetTest {
    @Test
    fun serveConformanceLoop() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val arguments = InstrumentationRegistry.getArguments()
        val style = arguments.getString("style") ?: "suspend"
        val port = (arguments.getString("port") ?: DEFAULT_CONTROL_PORT).toInt()
        val verbosity = arguments.getString("verbosity")

        // Install the Play Services Cronet provider before creating an engine.
        Tasks.await(CronetProviderInstaller.installProvider(context))
        val cronetEngine = CronetEngine.Builder(context).build()
        val executor = Executors.newCachedThreadPool()

        try {
            val argList = mutableListOf("--style", style)
            if (verbosity != null) {
                argList += listOf("-v", verbosity)
            }
            val clientArgs = ClientArgs.parseArgs(argList.toTypedArray())
            val transport = CronetConformanceTransport(
                clientArgs,
                JavaLiteHelpers::serializationStrategy,
                cronetEngine,
                executor,
            )
            val client = Client(
                args = clientArgs,
                transport = transport,
                invokerFactory = ::JavaLiteInvoker,
                payloadExtractor = JavaLiteHelpers::extractPayload,
            )
            val loop = ConformanceClientLoop(
                JavaLiteHelpers::unmarshalRequest,
                JavaLiteHelpers::marshalResponse,
                clientArgs.verbose,
            )
            ServerSocket(port).use { server ->
                server.accept().use { socket ->
                    loop.run(socket.getInputStream(), socket.getOutputStream(), client)
                }
            }
        } finally {
            executor.shutdown()
            cronetEngine.shutdown()
        }
    }

    private companion object {
        const val DEFAULT_CONTROL_PORT = "9090"
    }
}
