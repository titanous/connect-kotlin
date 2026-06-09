Connect-Kotlin Cronet Driver
============================

`connect-kotlin-cronet` is an **Android-only** HTTP driver for Connect-Kotlin built
on [Cronet][cronet] from Google Play Services. It is an alternative to the default
`connect-kotlin-okhttp` driver and implements the same `HTTPClientInterface`, so it
plugs into `ProtocolClient` unchanged.

It supports the [Connect][connect-protocol], [gRPC][grpc-protocol], and
[gRPC-Web][grpc-web-protocol] protocols, all unary invoke styles
(suspend / callback / blocking), and all streaming types. gRPC and streaming use
Cronet's stable `BidirectionalStream` (HTTP/2); Connect and gRPC-Web unary use
`UrlRequest`, which also preserves HTTP/1.1 and GET requests.

## Installation

```kotlin
dependencies {
    implementation("com.connectrpc:connect-kotlin-cronet:<version>")
    // play-services-cronet is exposed transitively, but you can also declare it directly:
    // implementation("com.google.android.gms:play-services-cronet:18.1.1")
}
```

## Setup

Cronet ships as a Google Play Services module that must be installed before an engine
is created. Install the provider, build a `CronetEngine`, and wrap it in a
`ConnectCronetClient`:

```kotlin
import com.connectrpc.cronet.ConnectCronetClient
import com.connectrpc.impl.ProtocolClient
import com.connectrpc.protocols.NetworkProtocol
import com.connectrpc.ProtocolClientConfig
import com.google.android.gms.net.CronetProviderInstaller
import com.google.android.gms.tasks.Tasks
import org.chromium.net.CronetEngine

// Install the Play Services Cronet provider (suspending / awaited here for brevity;
// in production prefer the asynchronous Task callbacks).
Tasks.await(CronetProviderInstaller.installProvider(context))

val cronetEngine = CronetEngine.Builder(context).build()
val httpClient = ConnectCronetClient(cronetEngine)

val client = ProtocolClient(
    httpClient = httpClient,
    config = ProtocolClientConfig(
        host = "https://demo.connectrpc.com",
        serializationStrategy = /* GoogleJavaProtobufStrategy() or GoogleJavaLiteProtobufStrategy() */,
        networkProtocol = NetworkProtocol.CONNECT,
    ),
)

// Generated service clients then take the ProtocolClient as usual:
// val eliza = ElizaServiceClient(client)
```

`ConnectCronetClient` accepts an optional `Executor` for Cronet callbacks; it defaults
to a small pool of daemon threads. Each request/stream serializes its own callbacks
internally, so a shared multi-threaded executor is safe.

## TLS / server-CA trust

The driver does not take a TLS configuration. Trust is established the standard Android
way, through a [Network Security Config][nsc]: the system trust store is used by default,
and additional/custom CAs are added by declaring them in the app's
`network_security_config.xml` and referencing it from the manifest. This is a build-time
configuration, not a runtime API.

## Limitations

These are inherent to Cronet and are **not** planned to be worked around:

- **No client-certificate mTLS.** Cronet hard-codes "no client certificate" in its TLS
  handshake and exposes no API to supply one. Mutual TLS is unsupported.
- **No cleartext HTTP/2 (h2c).** Cronet cannot speak HTTP/2 without TLS, so HTTP/2 is
  only available over TLS. HTTP/1.1 over cleartext still works for unary requests.
- **Streaming is HTTP/2 only.** `BidirectionalStream` is HTTP/2/QUIC-only, so all
  streaming RPCs (and gRPC, which needs HTTP trailers) require HTTP/2 (over TLS). Unary
  Connect and gRPC-Web requests remain available over HTTP/1.1. (The okhttp driver, by
  contrast, can stream over HTTP/1.1.)

## Conformance

The driver is verified against the [Connect conformance suite][conformance] on a running
Google Play emulator, for both the `google-java` and `google-javalite` Protobuf variants,
across all unary invoke styles and all streaming types:

```sh
make runconformance-cronet
```

This builds the host-side bridge and the on-device instrumented test APKs, then drives
the conformance runner against the emulator over `adb`.

**Prerequisites:**

- A running emulator using a **Google Play** system image (required for the Play Services
  Cronet provider). Because TLS trust uses a build-time NSC anchor rather than a runtime
  certificate install, a non-rootable Google Play image works and root is not required.
- `adb` on the `PATH`.

[conformance]: https://github.com/connectrpc/conformance
[connect-protocol]: https://connectrpc.com/docs/protocol
[cronet]: https://developer.android.com/develop/connectivity/cronet
[grpc-protocol]: https://github.com/grpc/grpc/blob/master/doc/PROTOCOL-HTTP2.md
[grpc-web-protocol]: https://github.com/grpc/grpc/blob/master/doc/PROTOCOL-WEB.md
[nsc]: https://developer.android.com/privacy-and-security/security-config
