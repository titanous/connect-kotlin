# Cronet HTTP Driver (connect-kotlin-cronet) Design

## Definition of Done

**Primary deliverables**

1. A new **`connect-kotlin-cronet`** Android library module implementing `HTTPClientInterface`
   backed by **Google Play Services Cronet** (`com.google.android.gms:play-services-cronet`),
   shipped *alongside* (not replacing) the JVM `okhttp` driver. It supports the full Connect
   surface: Connect / gRPC / gRPC-Web protocols, unary + client/server/half- & full-duplex-bidi
   streams, and all three unary invoke styles (suspend/callback/blocking).
2. Internally: gRPC (needs HTTP trailers) routes through the **stable** `BidirectionalStream` API
   (`CronetEngine.newBidirectionalStreamBuilder`, not the deprecated `Experimental*` types); paths
   that don't need trailers may use `UrlRequest`; direct-`ByteBuffer`↔okio bridging with manual
   envelope reframing; uploads via `UploadDataProvider` (with `rewind` for replay); deadlines owned
   by the existing protocol-layer `Timeout` + `cancel()`; error→`Code` mapping from
   `CronetException`/`NetworkException`.
3. **Server-CA trust via Android Network Security Config**; **client-cert mTLS explicitly
   documented as unsupported**.
4. **Unit tests** for the driver (framing, ByteBuffer/okio bridging, cancellation, trailers via
   bidi, error mapping).
5. A **local conformance workflow** that runs the Connect conformance suite against the Cronet
   driver from an **Android emulator** (Google Play image), for **both** google-java and
   google-javalite variants, covering the **full matrix minus mTLS, h2c, and HTTP/1.1 streaming**.
   Unary runs over HTTP/1.1 and HTTP/2 (HTTP/2 only over TLS); streaming runs over HTTP/2 (TLS).
   Documented `make`/Gradle invocation; excluded cases (mTLS, h2c, HTTP/1.1 streaming) are turned
   off via the conformance feature config, not via known-failing lists.
6. **Documentation** of the Play Services Cronet setup, the mTLS/h2c/HTTP-1.1-streaming
   limitations, NSC-based server-CA trust, and the emulator conformance workflow.

**Success criteria:** conformance passes (the scoped matrix above) for both variants from the
emulator locally; unit tests pass; the module builds and is publishable as `connect-kotlin-cronet`.

**Explicitly out of scope:** replacing the okhttp driver; Cronet on non-Android/JVM; client-cert
mTLS; cleartext HTTP/2 (h2c); **streaming over HTTP/1.1** (Cronet's `BidirectionalStream` is
HTTP/2/QUIC-only); CI gating.

## Acceptance Criteria

### cronet-driver.AC1: Unary over Connect & gRPC-Web (UrlRequest)
- **cronet-driver.AC1.1 Success:** Connect unary POST returns status, headers, and body.
- **cronet-driver.AC1.2 Success:** Connect idempotent GET issues a GET with query params and no body.
- **cronet-driver.AC1.3 Success:** gRPC-Web unary returns the raw body (trailers in-body, left for the protocol layer).
- **cronet-driver.AC1.4 Success:** Multi-value request headers mapped; reserved/pseudo headers not duplicated.
- **cronet-driver.AC1.5 Failure:** Network error → `ConnectException` with mapped `Code` (see AC7.5).
- **cronet-driver.AC1.6 Failure:** Cancel → `CANCELED`; deadline/timeout → `DEADLINE_EXCEEDED`.
- **cronet-driver.AC1.7 Edge:** Zero-length request body handled.
- **cronet-driver.AC1.8 Success:** `Content-Type` is set on the wire from `HTTPRequest.contentType` (not duplicated if also present in request metadata).

### cronet-driver.AC2: gRPC unary + all streaming (BidirectionalStream)
- **cronet-driver.AC2.1 Success:** gRPC unary returns body and surfaces HTTP trailers in `HTTPResponse.trailers`.
- **cronet-driver.AC2.2 Success:** Server-stream yields framed messages then trailers.
- **cronet-driver.AC2.3 Success:** Client-stream sends multiple frames, half-closes, receives response.
- **cronet-driver.AC2.4 Success:** Full-duplex bidi interleaves send/receive.
- **cronet-driver.AC2.5 Success:** Response headers delivered as `StreamResult.Headers` before messages.
- **cronet-driver.AC2.6 Failure:** Non-200 → `StreamResult.Complete` with mapped `Code` + trailers.
- **cronet-driver.AC2.7 Edge:** Reframer reassembles a message split across `read()` chunks; and multiple messages in one chunk.
- **cronet-driver.AC2.8 Behavior:** `receiveClose`/cancel cancels the stream; send backpressure honored (`onWriteCompleted`).

### cronet-driver.AC3: Content-type routing (unary)
These govern `unary()` routing only; `stream()` always uses `BidirectionalStream`.
- **cronet-driver.AC3.1:** `unary()` with `application/grpc[+*]` (not grpc-web) → `BidirectionalStream`.
- **cronet-driver.AC3.2:** `unary()` with `application/grpc-web*` → `UrlRequest`.
- **cronet-driver.AC3.3:** `unary()` with `application/proto`/`json`/`connect+*` → `UrlRequest`.

### cronet-driver.AC4: TLS / trust
- **cronet-driver.AC4.1 Success:** HTTPS to a server whose cert chains to the NSC-bundled CA succeeds.
- **cronet-driver.AC4.2 Limitation:** Client-cert mTLS unsupported — documented; conformance excludes it via config (`supportsTlsClientCerts` unset).
- **cronet-driver.AC4.3 Behavior:** HTTP/2 used only over TLS — h2c disabled via `supportsH2c: false`; and streaming runs over HTTP/2 only (HTTP/1.1 streaming disabled in the stream config).

### cronet-driver.AC5: Conformance harness
- **cronet-driver.AC5.1 Success:** `make runconformance-cronet` runs both google-java and google-javalite variants from the emulator.
- **cronet-driver.AC5.2 Success:** The scoped matrix passes — Connect/gRPC/gRPC-Web × codecs × compression, with **unary** over HTTP/1.1 and HTTP/2(TLS) in all three unary styles, and **streaming** (client/server/half- & full-duplex per protocol) over HTTP/2(TLS). Excludes mTLS, h2c, and HTTP/1.1 streaming (disabled via the feature config).
- **cronet-driver.AC5.3 Behavior:** Bridge sets up `adb reverse` per server port; device dials the runner host; TLS verifies against the bundled CA.
- **cronet-driver.AC5.4 Regression:** Existing JVM okhttp conformance (`make runconformance`) still passes after the factory refactor.

### cronet-driver.AC6: Build/publish
- **cronet-driver.AC6.1:** `cronet` builds as `com.android.library` and publishes as `connect-kotlin-cronet` (verified via `publishToMavenLocal` / publication inspection).
- **cronet-driver.AC6.2:** Non-Android build still works with `-PskipAndroid=true`.

### cronet-driver.AC7: Driver mechanics & unit tests
- **cronet-driver.AC7.1:** Streaming uses the stable `CronetEngine.newBidirectionalStreamBuilder` / `BidirectionalStream` API — no `ExperimentalCronetEngine`/`ExperimentalBidirectionalStream` cast or reflection.
- **cronet-driver.AC7.2:** Direct-`ByteBuffer`↔okio bridging round-trips request/response bytes without loss or corruption (unit-tested).
- **cronet-driver.AC7.3:** `UploadDataProvider.rewind()` re-supplies the full request body for Cronet's internal replay (unit-tested).
- **cronet-driver.AC7.4:** Unit tests exist and pass for the envelope reframer, ByteBuffer↔okio bridging, content-type routing, error mapping, cancellation handling, and trailer parsing/surfacing.
- **cronet-driver.AC7.5:** `CronetException`/`NetworkException` map to `Code` as: `ERROR_TIMED_OUT`/`ERROR_CONNECTION_TIMED_OUT` → `DEADLINE_EXCEEDED`; explicit cancel → `CANCELED`; `ERROR_HOSTNAME_NOT_RESOLVED`/`ERROR_INTERNET_DISCONNECTED`/`ERROR_CONNECTION_REFUSED`/`ERROR_CONNECTION_RESET`/`ERROR_CONNECTION_CLOSED`/`ERROR_ADDRESS_UNREACHABLE` → `UNAVAILABLE`; otherwise → `UNKNOWN` (unit-tested).

### cronet-driver.AC8: Documentation
- **cronet-driver.AC8.1:** README documents Play Services Cronet setup (`CronetProviderInstaller`) and a usage snippet.
- **cronet-driver.AC8.2:** The mTLS, h2c, and HTTP/1.1-streaming limitations are documented.
- **cronet-driver.AC8.3:** NSC-based server-CA trust and the emulator conformance workflow (incl. required Google Play image) are documented.

## Architecture

A new Android library module `cronet/` (published `connect-kotlin-cronet`) provides
`ConnectCronetClient : HTTPClientInterface`, backed by **Google Play Services Cronet**
(`com.google.android.gms:play-services-cronet`). It is an additional driver alongside the existing
JVM `okhttp` module — not a replacement. Consumers build it the same way they build
`ConnectOkHttpClient`: construct/obtain a `CronetEngine`, wrap it, pass to `ProtocolClient`.

**Request routing** (keyed off `HTTPRequest.contentType`):

| Call | Content-type | Cronet primitive | Why |
|------|--------------|------------------|-----|
| `stream()` | any | `BidirectionalStream` | streaming needs HTTP/2 + trailers |
| `unary()` | `application/grpc`, `application/grpc+*` | `BidirectionalStream` | gRPC carries status in HTTP **trailers**, only available on bidi |
| `unary()` | `application/grpc-web*` | `UrlRequest` | gRPC-Web carries trailers in-body |
| `unary()` | `application/proto`/`json`/`connect+*` | `UrlRequest` | Connect; preserves GET, HTTP/1.1, plaintext |

gRPC detection: `contentType.startsWith("application/grpc")` AND NOT
`startsWith("application/grpc-web")`.

**Engine & threading:** one `CronetEngine` per client, obtained after
`CronetProviderInstaller.installProvider(context).await()`. All Cronet callbacks run on a shared
non-inline `Executor` (small thread pool); `allowDirectExecutor()` is not used. Deadlines remain
owned by the protocol layer's `Timeout` scheduler + `cancel()` (Cronet exposes no timeout API, which
matches how the okhttp driver disables OkHttp timeouts).

**Buffers:** direct `ByteBuffer`s bridge to okio. Uploads use an `UploadDataProvider` over the
request `Buffer` with a working `rewind()` (re-read for Cronet's internal replay). Reads use a
`read(ByteBuffer)` pump; for streaming, an **envelope reframer** reassembles the 5-byte-prefixed
(1 flag byte + 4 length bytes) messages across partial `onReadCompleted` chunks, emitting one framed
message per `StreamResult.Message` (matching `OkHttpStream.readStreamElement`). Unary accumulates the
full raw body into one `Buffer` (no de-enveloping), exactly as the okhttp driver does.

**Headers/trailers/errors:** request headers added via `addHeader` (pseudo-headers left to Cronet).
`HTTPRequest.contentType` is a separate field in this codebase (the okhttp driver applies it via
`RequestBody.contentType()`), so the Cronet driver emits it explicitly as a `Content-Type` header,
de-duplicating if request metadata already carries one. Response headers/trailers are lower-cased
into multimaps; gRPC trailers from `BidirectionalStream.Callback.onResponseTrailersReceived` are
surfaced in `HTTPResponse.trailers` / `StreamResult.Complete`. `CronetException`/`NetworkException`
map to `Code` per the AC7.5 table (timeouts→`DEADLINE_EXCEEDED`, cancel→`CANCELED`,
connectivity errors→`UNAVAILABLE`, else `UNKNOWN`), analogous to `codeFromException`. mTLS is
unsupported (documented); server-CA trust is via Android Network Security Config.

**Streaming is HTTP/2-only.** `BidirectionalStream` requires HTTP/2 or QUIC, so the driver does not
serve streaming over HTTP/1.1. Unary still works over HTTP/1.1 (via `UrlRequest`). gRPC unary,
though routed through `BidirectionalStream` for trailers, accumulates its response **body** as raw
bytes into one `Buffer` (matching the okhttp unary contract) — the streaming envelope reframer is
used only by `stream()`, not by the gRPC-unary path.

**Conformance topology (local emulator):**

```
connectconformance (host)
   │ stdin/stdout: size-delimited ClientCompatRequest/Response
host bridge  ──adb forward (control)──►  instrumented test (emulator)
   │                                         │ runs RPCs via ConnectCronetClient
   └──adb reverse tcp:PORT (per server)──►  device dials 127.0.0.1:PORT ──► reference servers (host)
```

The host **bridge** is `connectconformance`'s `--` client command. It relays frames to the on-device
**instrumented test** over an `adb forward`ed socket, and runs `adb reverse tcp:PORT tcp:PORT`
(deduped, per server instance read from each request) so the device dials the runner's host
verbatim. TLS uses a committed stable cert/key via `connectconformance --cert/--key`; the device
trusts its CA through a bundled NSC `@raw` anchor and ignores the runtime `server_tls_cert`. Cronet
config sets `supportsH2c: false` (HTTP/2 only over TLS), `supportsTls: true`, client-certs off.

## Existing Patterns

This design mirrors established repo patterns:

- **Driver shape** follows `okhttp/src/main/kotlin/com/connectrpc/okhttp/ConnectOkHttpClient.kt`
  (wraps a transport object, constructor-injected, implements `unary`/`stream`) and
  `OkHttpStream.kt` (the `Stream` adapter + envelope framing in `readStreamElement`). The Cronet
  driver reuses the contracts in `library/src/main/kotlin/com/connectrpc/http/` (`HTTPClientInterface`,
  `HTTPRequest`/`UnaryHTTPRequest`, `HTTPResponse`, `Stream`, `Cancelable`) unchanged.
- **Helpers** like `Headers.toLowerCaseKeysMultiMap()` and `codeFromException()` in
  `ConnectOkHttpClient.kt` are the model for the Cronet equivalents (driver-local, same semantics).
- **Module/publishing** follows `okhttp/build.gradle.kts` (vanniktech publish base, `artifactId`
  override) adapted to `com.android.library`; the Android plugin (`com.android.tools.build:gradle`
  9.2.1) and SDK levels (compileSdk 35 / minSdk 28) follow `examples/android/build.gradle.kts`. The
  module is gated by the existing `skipAndroid` property in `settings.gradle.kts`.
- **Conformance** reuses the existing client core unchanged —
  `conformance/client/src/main/kotlin/com/connectrpc/conformance/client/{ConformanceClientLoop,Client,ClientArgs}.kt`,
  the `adapt/` abstractions, and the `Invoker`/serialization factories in
  `conformance/client/google-java` and `…/google-javalite`. Today the okhttp coupling spans
  `Client.getClient()` (returns `Pair<OkHttpClient, ProtocolClient>`) **and** `Client.handle()`'s
  `finally` cleanup (`connectionPool.evictAll()`, `dispatcher.executorService.shutdown()`), plus
  `asOkHttpProtocols`/`certs`/`HandshakeCertificates`. This design replaces all of that with a driver
  seam that owns construction, TLS/protocol/host config derivation, **and** a generic lifecycle/close
  hook — so `ConformanceClientLoop`, `Client`, `Invoker`, `adapt/*`, and serialization factories are
  shared. The okhttp path becomes one implementation; the Cronet path another. The new
  `make runconformance-cronet` target mirrors the structure of `runconformance` in the `Makefile`.

Divergence: the driver and conformance device-client are **Android-only** (`com.android.library` +
`androidTest`), unlike the pure-JVM `okhttp` module. Justified — Play Services Cronet requires an
Android `Context` and native library.

## Implementation Phases

<!-- START_PHASE_1 -->
### Phase 1: Driver module scaffolding
**Goal:** An empty-but-buildable `connect-kotlin-cronet` Android library wired into the build.

**Components:**
- `cronet/build.gradle.kts` — `com.android.library`, `api(project(":library"))`,
  `api(libs.cronet.play)`, `implementation(libs.kotlin.coroutines.core)`,
  `implementation(libs.kotlin.coroutines.play.services)` (for `Task.await()` on
  `installProvider`), `com.vanniktech.maven.publish` with `artifactId = "connect-kotlin-cronet"`;
  compileSdk 35 / minSdk 28 / Java 8.
- `cronet/src/main/AndroidManifest.xml` (package, INTERNET permission).
- `gradle/libs.versions.toml` — add pinned `play-services-cronet` (e.g. `18.1.0`; confirm latest at
  implementation) and `kotlinx-coroutines-play-services` (matching the existing coroutines version).
- `settings.gradle.kts` — register `:cronet` under the existing `skipAndroid` guard.

**Dependencies:** None (first phase).

**Acceptance Criteria:** cronet-driver.AC6.1, cronet-driver.AC6.2

**Done when:** `./gradlew :cronet:assemble` succeeds; `./gradlew :cronet:publishToMavenLocal`
produces a `connect-kotlin-cronet` artifact (AC6.1); a non-Android build with `-PskipAndroid=true`
still succeeds (AC6.2).
<!-- END_PHASE_1 -->

<!-- START_PHASE_2 -->
### Phase 2: Unary driver over UrlRequest (Connect + gRPC-Web)
**Goal:** `ConnectCronetClient.unary()` for non-gRPC content-types, with tests.

**Components:**
- `ConnectCronetClient` in `cronet/src/main/kotlin/com/connectrpc/cronet/` — engine/executor holding,
  `unary()` building a `UrlRequest` (method, headers, `Content-Type` from `request.contentType` with
  dedup, `UploadDataProvider` over the body with a working `rewind`), a `read(ByteBuffer)`→okio pump
  accumulating the full raw body, assembling `HTTPResponse`.
- Driver-local helpers: header multimap lower-casing, reserved-header filtering, `Content-Type`
  derivation, content-type routing predicate, `CronetException`→`Code` mapping (AC7.5),
  `ByteBuffer`↔okio bridging, `Cancelable` via `UrlRequest.cancel()`.
- Unit tests in `cronet/src/test/` for the pure logic (routing predicate, header + `Content-Type`
  mapping, `ByteBuffer`↔okio bridging, `rewind` replay, error mapping, empty-body handling).

**Dependencies:** Phase 1.

**Acceptance Criteria (unit-verifiable here):** cronet-driver.AC1.4, AC1.7, AC1.8, AC3.2, AC3.3,
AC7.2, AC7.3 (unary upload), AC7.5. End-to-end behavior of AC1.1, AC1.2, AC1.3, AC1.5, AC1.6 is
verified by the conformance run in Phase 7 (Cronet's real request behavior needs an engine + server).

**Done when:** unit tests pass for the unary path's pure logic (routing, header/`Content-Type`
mapping, ByteBuffer↔okio bridging, `rewind`, error mapping, empty body).
<!-- END_PHASE_2 -->

<!-- START_PHASE_3 -->
### Phase 3: Streaming + gRPC-unary over BidirectionalStream
**Goal:** `stream()` and gRPC `unary()` via `BidirectionalStream`, with trailers and reframing.

**Components:**
- `CronetStream` in `cronet/src/main/kotlin/com/connectrpc/cronet/` — maps the `Stream`
  `onSend/onSendClose/onReceiveClose` to `write(buf,endOfStream)`/`flush()`/`cancel()`, honoring
  `onWriteCompleted` backpressure; `delayRequestHeadersUntilFirstFlush(true)`.
- **Envelope reframer** — buffers across `onReadCompleted` chunks, emits one framed message per
  `StreamResult.Message`; delivers `StreamResult.Headers` then `StreamResult.Complete` (trailers from
  `onResponseTrailersReceived`, or mapped error).
- `ConnectCronetClient.unary()` gRPC branch — single enveloped request with `endOfStream`, accumulate
  body, surface HTTP trailers in `HTTPResponse.trailers`.
- Unit tests for the reframer (message split across chunks; multiple messages per chunk; boundary at
  the 5-byte header), and gRPC content-type routing.

**Dependencies:** Phase 2.

**Acceptance Criteria (unit-verifiable here):** cronet-driver.AC2.7 (reframer), AC3.1 (routing),
AC7.1 (stable bidi API, no `Experimental*`), AC7.4 (unit-test coverage exists, incl. cancellation and
trailer parsing). The end-to-end streaming behaviors AC2.1–AC2.6 and AC2.8 (real
server-stream/client-stream/full-duplex interleaving, non-200 completion, `onWriteCompleted`
backpressure, trailer surfacing) are verified by the conformance run in Phase 7. (`rewind`, AC7.3, is
a UrlRequest upload concern verified in Phase 2.)

**Done when:** unit tests pass for the envelope reframer (split/coalesced messages, header
boundary), the stream state machine (send/sendClose/receiveClose transitions), gRPC content-type
routing, cancellation, and trailer parsing; and a static check (e.g. a source grep in CI/test)
confirms no `org.chromium.net.Experimental*` import or reflection is used in the driver (AC7.1).
<!-- END_PHASE_3 -->

<!-- START_PHASE_4 -->
### Phase 4: Conformance client factory seam
**Goal:** Decouple the conformance client core from okhttp without changing behavior.

**Components:**
- Refactor `conformance/client/src/main/kotlin/com/connectrpc/conformance/client/Client.kt` to
  replace the okhttp coupling with a driver seam. The seam must cover everything okhttp currently
  owns there: (1) build the `HTTPClientInterface` + `ProtocolClientConfig` from a `ClientCompatRequest`
  (host/scheme/protocol/GET/compression/timeout derivation, today in `getClient()`); (2) provide a
  generic **lifecycle/close** hook to replace `Client.handle()`'s okhttp-specific
  `connectionPool.evictAll()` + `dispatcher.executorService.shutdown()` cleanup; (3) absorb
  `asOkHttpProtocols`/`certs`/`HandshakeCertificates` (TLS/protocol selection) so the core no longer
  references okhttp types. Suggested shape: a `ConformanceTransport` interface exposing
  `httpClient(req): HTTPClientInterface`, config derivation, and `close()`. The okhttp implementation
  preserves today's exact behavior; the Cronet implementation is added in Phase 6.

**Dependencies:** None (independent of Phases 1–3; touches conformance only).

**Acceptance Criteria:** cronet-driver.AC5.4

**Done when:** `make runconformance` (existing JVM okhttp conformance) still passes for both variants
with no regression, and the conformance core module no longer references okhttp types directly.
<!-- END_PHASE_4 -->

<!-- START_PHASE_5 -->
### Phase 5: Host bridge
**Goal:** A host program that connectconformance launches as its client command, relaying to device.

**Components:**
- `conformance/bridge/` — Kotlin `installDist` binary (mirrors the `google-java` binary pattern).
  Reads size-delimited frames on stdin/stdout; decodes each `ClientCompatRequest` enough to read
  `host`/`port`; ensures `adb reverse tcp:PORT tcp:PORT` (deduped); forwards original frame bytes to
  the device over an `adb forward`ed control socket; relays `ClientCompatResponse` back.
- `settings.gradle.kts` registration; `gradle/libs.versions.toml` if new deps needed (reuse
  conformance javalite protos).

**Dependencies:** None for build; exercised end-to-end in Phase 7.

**Acceptance Criteria:** cronet-driver.AC5.3 (partial — bridge behavior)

**Done when:** `:conformance:bridge:installDist` builds; a local round-trip test relays a framed
request/response to a stub socket and issues the expected `adb` commands (adb invocation mockable).
<!-- END_PHASE_5 -->

<!-- START_PHASE_6 -->
### Phase 6: On-device instrumented-test clients (both variants)
**Goal:** Android instrumented tests that run the conformance loop via the Cronet driver.

**Components:**
- Make the variant-specific conformance code reusable. Today the generated `ConformanceServiceClient`
  and the `Invoker`/`Helpers` wiring live inside the JVM `application` modules
  `conformance/client/google-java` and `…/google-javalite` (e.g. `JavaInvoker`/`JavaHelpers`, wired in
  each `Main.kt`). Extract that per-variant code (generated client + `Invoker` + `Helpers` + proto
  generation) into a shared form — a small library source set per variant — that both the existing JVM
  binary and the new Android module depend on, so the Android test isn't duplicating generation/wiring.
- `conformance/client/cronet-android-google-java/` and `…-google-javalite/` —
  `com.android.library` modules with `androidTest` sources depending on `:conformance:client`, the
  matching shared variant library, the matching `:extensions:google-*`, and `:cronet`. The test opens
  a control socket and runs `ConformanceClientLoop` with the Cronet transport (https when TLS; no
  runtime cert trust — NSC handles it).
- `res/xml/network_security_config.xml` + committed `res/raw/conformance_ca` (the stable CA);
  referenced from the test manifest.
- `CronetProviderInstaller` initialization in test setup.

**Dependencies:** Phases 1–4 (driver + factory seam).

**Acceptance Criteria:** None (infrastructure/scaffolding; AC4.1 and AC4.3 are verified end-to-end by
the conformance run in Phase 7, which actually issues HTTPS requests against the NSC-bundled CA).

**Done when:** both modules build; the instrumented test launches on a Google Play emulator image,
initializes Cronet via `CronetProviderInstaller`, and connects/serves over the control socket
(smoke-level).
<!-- END_PHASE_6 -->

<!-- START_PHASE_7 -->
### Phase 7: Conformance config, cert, and Makefile target
**Goal:** Full local conformance run, both variants, full matrix minus mTLS.

**Components:**
- Cronet config YAMLs derived from `conformance/client/*-config.yaml` with `supportsH2c: false`,
  `supportsTls: true`, client-certs off (`supportsTlsClientCerts` unset). Unary config keeps
  `HTTP_VERSION_1` + `HTTP_VERSION_2` (PROTO+JSON for java, PROTO for lite); **stream config lists
  `HTTP_VERSION_2` only** (HTTP/1.1 streaming excluded). (`supportsH2c`/`supportsTls` are real
  `Features` fields in conformance v1.0.3.)
- Committed stable cert/key supplied to the reference servers via `connectconformance --cert/--key`
  (SAN covering `127.0.0.1` and `localhost` — `127.0.0.1` is what the device dials after
  `adb reverse`), plus a generation script. The same CA is the `res/raw` anchor from Phase 6, making
  the trust chain consistent end-to-end.
- `make runconformance-cronet` — builds driver + both APKs, launches the instrumented loop via
  `am instrument`, runs `connectconformance --cert/--key …` for both variants and all three unary
  styles; assumes a running Google Play emulator. Empty known-failing lists (mTLS, h2c, and HTTP/1.1
  streaming excluded by config, not by failing lists).

**Dependencies:** Phases 5, 6.

**Acceptance Criteria:** cronet-driver.AC5.1, AC5.2, AC5.3, AC4.1, AC4.2, AC4.3, and the end-to-end
behaviors deferred from earlier phases: AC1.1, AC1.2, AC1.3, AC1.5, AC1.6, AC2.1, AC2.2, AC2.3,
AC2.4, AC2.5, AC2.6, AC2.8.

**Done when:** `make runconformance-cronet` passes the scoped matrix (minus mTLS, h2c, and HTTP/1.1
streaming) for both variants from a local emulator.
<!-- END_PHASE_7 -->

<!-- START_PHASE_8 -->
### Phase 8: Documentation
**Goal:** Document setup, limitations, and the conformance workflow.

**Components:**
- `cronet/README.md` — Play Services Cronet setup (`CronetProviderInstaller`), a usage snippet, the
  mTLS / h2c / HTTP-1.1-streaming limitations, and NSC-based server-CA trust.
- A note (top-level `README.md` and/or the Makefile target help) on emulator prerequisites (Google
  Play image) for `runconformance-cronet`.
- Add the Cronet driver to the top-level `README.md` (which exists and currently describes the okhttp
  driver / `ProtocolClient` usage) so both drivers are discoverable.

**Dependencies:** Phase 7.

**Acceptance Criteria:** cronet-driver.AC8.1, AC8.2, AC8.3

**Done when:** README documents setup + usage (AC8.1), the mTLS/h2c/HTTP-1.1-streaming limitations
(AC8.2), and NSC trust + the emulator conformance workflow (AC8.3).
<!-- END_PHASE_8 -->

## Additional Considerations

**mTLS:** Cronet hard-codes no client certificate (`ContinueWithCertificate(nullptr, nullptr)`); there
is no API, experimental option, or workaround. Documented as a permanent limitation; conformance
leaves `supportsTlsClientCerts` unset so those cases are not generated.

**Cleartext HTTP/2:** Cronet cannot do h2c, so `supportsH2c: false` is required; HTTP/2 coverage comes
from TLS cases. HTTP/1.1 plaintext still works (UrlRequest).

**HTTP/1.1 streaming:** `BidirectionalStream` is HTTP/2/QUIC-only, and the driver does not add a
second UrlRequest-based streaming path, so streaming is HTTP/2-only. The stream conformance config
lists `HTTP_VERSION_2` only; Connect/gRPC-Web streaming over HTTP/1.1 (which the okhttp driver
covers) is out of scope. Unary remains available over HTTP/1.1.

**Minimum Cronet version:** the stable `CronetEngine.newBidirectionalStreamBuilder` requires a recent
Cronet (cronet-api ≥ 119, per grpc-java#11068); Play Services Cronet 18.x satisfies this. No
`ExperimentalCronetEngine` cast or reflection is used.

**Emulator image:** the run needs Google Play services for the Cronet provider; because TLS trust is
via a build-time NSC anchor (not a runtime install), a non-rootable **Google Play** image works and no
root is required.

**Error mapping fidelity:** Cronet's error taxonomy differs from OkHttp's; the concrete
`NetworkException`/`CronetException` → `Code` table is specified in AC7.5 (timeouts →
`DEADLINE_EXCEEDED`, cancel → `CANCELED`, connectivity errors → `UNAVAILABLE`, else `UNKNOWN`) and
unit-tested in Phases 2–3. Any residual mismatch surfaced by the conformance run in Phase 7 is
reconciled by refining the mapping (preferred) or documenting a known-failing case with rationale.
