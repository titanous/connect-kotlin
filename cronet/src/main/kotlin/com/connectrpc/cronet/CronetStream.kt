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

import com.connectrpc.StreamResult
import com.connectrpc.http.Cancelable
import com.connectrpc.http.HTTPRequest
import com.connectrpc.http.HTTPResponse
import com.connectrpc.http.Stream
import com.connectrpc.http.UnaryHTTPRequest
import okio.Buffer
import org.chromium.net.CronetEngine
import java.util.concurrent.Executor

// NOTE: These BidirectionalStream-backed paths are fully implemented in phase 3.
// The phase 2 driver only exercises the UrlRequest-backed unary path.

internal fun newBidirectionalStream(
    @Suppress("UNUSED_PARAMETER") cronetEngine: CronetEngine,
    @Suppress("UNUSED_PARAMETER") executor: Executor,
    @Suppress("UNUSED_PARAMETER") request: HTTPRequest,
    @Suppress("UNUSED_PARAMETER") onResult: suspend (StreamResult<Buffer>) -> Unit,
): Stream {
    TODO("streaming is implemented in phase 3")
}

internal fun grpcUnaryViaBidirectionalStream(
    @Suppress("UNUSED_PARAMETER") cronetEngine: CronetEngine,
    @Suppress("UNUSED_PARAMETER") executor: Executor,
    @Suppress("UNUSED_PARAMETER") request: UnaryHTTPRequest,
    @Suppress("UNUSED_PARAMETER") onResult: (HTTPResponse) -> Unit,
): Cancelable {
    TODO("gRPC unary is implemented in phase 3")
}
