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

package com.connectrpc.conformance.client.okhttp

import com.connectrpc.SerializationStrategy
import com.connectrpc.conformance.client.ClientArgs
import com.connectrpc.conformance.client.ConformanceTransport
import com.connectrpc.conformance.client.HttpClientResource
import com.connectrpc.conformance.client.adapt.ClientCompatRequest
import com.connectrpc.conformance.client.adapt.ClientCompatRequest.Codec
import com.connectrpc.conformance.client.adapt.ClientCompatRequest.HttpVersion
import com.connectrpc.okhttp.ConnectOkHttpClient
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.security.KeyFactory
import java.security.KeyPair
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Duration
import java.util.Base64

/**
 * The JVM okhttp implementation of [ConformanceTransport]. Owns okhttp client
 * construction, protocol/TLS selection, and connection-pool/executor cleanup. This
 * preserves the exact behavior the conformance client had before the driver seam was
 * introduced.
 */
class OkHttpConformanceTransport(
    args: ClientArgs,
    serializationFactory: (Codec) -> SerializationStrategy,
) : ConformanceTransport(args, serializationFactory) {
    override fun createHttpClient(req: ClientCompatRequest): HttpClientResource {
        // TODO: cache/re-use clients instead of creating a new one for every request
        val useTls = !req.serverTlsCert.isEmpty
        var clientBuilder = OkHttpClient.Builder()
            .protocols(asOkHttpProtocols(req.httpVersion, useTls))
            .connectTimeout(Duration.ofMinutes(1))

        args.verbose.withPrefix("okhttp3 events: ").verbosity(4) {
            clientBuilder = clientBuilder.eventListener(OkHttpEventTracer(this))
        }

        if (useTls) {
            val certs = certs(req)
            clientBuilder = clientBuilder.sslSocketFactory(certs.sslSocketFactory(), certs.trustManager)
        }
        // TODO: need to support max receive bytes and use req.receiveLimitBytes
        val okHttpClient = ConnectOkHttpClient.configureClient(clientBuilder).build()
        return HttpClientResource(ConnectOkHttpClient(okHttpClient)) {
            okHttpClient.connectionPool.evictAll()
            okHttpClient.dispatcher.executorService.shutdown()
        }
    }

    private fun asOkHttpProtocols(httpVersion: HttpVersion, useTls: Boolean): List<Protocol> {
        return when (httpVersion) {
            HttpVersion.HTTP_1_1 -> listOf(Protocol.HTTP_1_1)

            HttpVersion.HTTP_2 ->
                if (useTls) {
                    // okhttp *requires* that protocols contains HTTP_1_1
                    // or H2_PRIOR_KNOWLEDGE. So we leave 1.1 in here, but
                    // expect HTTP/2 to always be used in practice since it
                    // should be negotiated during TLS handshake,
                    listOf(Protocol.HTTP_2, Protocol.HTTP_1_1)
                } else {
                    listOf(Protocol.H2_PRIOR_KNOWLEDGE)
                }
        }
    }

    private fun certs(req: ClientCompatRequest): HandshakeCertificates {
        val certificateAuthority = req.serverTlsCert.newInput().use { stream ->
            CertificateFactory.getInstance("X.509").generateCertificate(stream) as X509Certificate
        }
        val result = HandshakeCertificates.Builder()
            .addTrustedCertificate(certificateAuthority)

        val creds = req.clientTlsCreds ?: return result.build()

        val certificate = creds.cert.newInput().use { stream ->
            CertificateFactory.getInstance("X.509").generateCertificate(stream) as X509Certificate
        }
        val publicKey = certificate.publicKey as RSAPublicKey
        val privateKeyBytes = creds.key.newInput().bufferedReader().use { stream ->
            val lines = stream.readLines().toMutableList()
            // Remove BEGIN RSA PRIVATE KEY / END RSA PRIVATE KEY lines
            lines.removeFirst()
            lines.removeLast()
            Base64.getDecoder().decode(lines.joinToString(separator = ""))
        }
        val privateKey = KeyFactory.getInstance("RSA")
            .generatePrivate(PKCS8EncodedKeySpec(privateKeyBytes)) as RSAPrivateKey
        if (publicKey.modulus != privateKey.modulus) {
            throw Exception("key does not match cert") // or other error handling
        }
        return result
            .heldCertificate(HeldCertificate(KeyPair(publicKey, privateKey), certificate))
            .build()
    }
}
