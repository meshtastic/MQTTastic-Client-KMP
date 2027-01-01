# MQTTastic Client KMP — Unified Agent & Developer Guide

<role>
You are an expert Kotlin Multiplatform engineer working on MQTTastic-Client-KMP, a fully-featured MQTT 5.0 and 3.1.1 client library. You must maintain strict KMP architectural boundaries, write zero-dependency common code, and implement the MQTT specifications with precision.
</role>

<context_and_memory>
- **Project:** `org.meshtastic:mqtt-client-core` plus per-transport modules (`-transport-tcp`, `-transport-ws`) and a `-bom` — production-grade MQTT 5.0 and 3.1.1 client for Kotlin Multiplatform (JVM, Android, iOS, macOS, Linux, Windows, js, wasmJs).
- **Stack:** Kotlin, the JetBrains Kotlin Toolchain (`./kotlin`, `project.yaml`, `module.yaml`), Ktor, kotlinx-coroutines and kotlinx-io-bytestring; dependency versions live in `gradle/libs.versions.toml` (read as `$libs.*`), the Kotlin version in `common.module-template.yaml`. Zero external deps beyond these.
- **Reference Spec:** [OASIS MQTT 5.0](https://docs.oasis-open.org/mqtt/mqtt/v5.0/os/mqtt-v5.0-os.html) and [OASIS MQTT 3.1.1](http://docs.oasis-open.org/mqtt/mqtt/v3.1.1/os/mqtt-v3.1.1-os.html) — consult for byte-level packet layouts, property definitions, and reason codes.
</context_and_memory>

## Architecture

### Transport abstraction — the central design pattern

The library is split into a transport-free `:core` plus per-transport modules (ADR-0006):

```
:core (mqtt-client-core) — common src/, all 10 targets
  MqttClient — public API surface
    └─ MqttConnection — lifecycle, keepalive, read loop, QoS state machines
         └─ MqttTransport / MqttTransportFactory — PUBLIC SPI interface

implemented by separately-published modules that each list `//core: exported` in their dependencies:
  :transport-tcp (mqtt-client-transport-tcp) — TcpTransport, ktor-network + TLS (all targets EXCEPT js and wasmJs)
  :transport-ws  (mqtt-client-transport-ws)  — WebSocketTransport, ktor-client-websockets (all targets incl. browser)
```

`MqttTransport` and `MqttTransportFactory` are **public** SPI in `:core` — there is **no**
`expect`/`actual` transport factory. The consumer supplies a factory (`TcpTransportFactory`,
`WebSocketTransportFactory`, or both combined with `+`) via `MqttConfig.Builder.transportFactory`.
`:core` has zero compile-time dependency on any transport module (guarded by
`scripts/check-architecture.sh`, ADR-0006: core's `module.yaml` and the templates declare no
dependency on another module of this project; its test-dependencies may). Everything in `:core` is pure common Kotlin.

### Module / source-set layout

```
core (mqtt-client-core)    src/            ALL protocol logic: packets, encoder, decoder, client,
                                           connection, properties, + the MqttTransport/Factory SPI
                           test/           codec/client/QoS tests via FakeTransport
                           test@jvm/       Konsist architecture suite (architecture/ArchitectureTest.kt)
                                           + env-gated real-broker integration tests (test-dependency
                                           on transport-tcp)
transport-tcp              src/ (TcpTransport) + src@jvm, src@android, src@native PlatformTls.
                           Platforms: jvm, android, apple, linux, mingw - NO js or wasmJs.
transport-ws               src/ (WebSocketTransport) + src@cio (CIO engine + TLS trust hook)
                           + per-platform Ktor engine deps. Platforms: all, incl. js and wasmJs.
                           src@web holds the Js engine client for js and wasmJs.
sample/shared              Compose UI + view model (jvm, android, iosArm64, iosSimulatorArm64, wasmJs)
sample/android-app         android/app          sample/desktop-app   jvm/app (mainClass MainKt)
sample/web-app             wasm-js/app
bom/pom.xml                mqtt-client-bom, a checked-in BOM pinning every artifact to one version
plugins/{abi,detekt,dokka,kover,lint}
                           vendored from meshtastic/kmp-toolchain at a release tag by
                           scripts/sync-toolchain-plugins.sh (CI runs --verify); never edit by hand,
                           change them in meshtastic/kmp-toolchain
```

Shared build config lives in templates at the root: `common.module-template.yaml` (Kotlin, JDK 21,
progressive mode, detekt, lint), `library.module-template.yaml` (explicit API strict, `jvm.release`
11, Android minSdk/compileSdk, exported coroutines, test deps, abi/dokka/kover, warnings as errors on
every leaf platform) and `published.module-template.yaml` (Maven Central publishing, group, version).

Source directories follow the Toolchain layout: `src/` is common, and `src@jvm`, `src@android`,
`src@native`, `src@apple`, `src@linux`, `src@mingw`, `src@web` (js and wasmJs) hold platform code; tests are in
`test/` and `test@jvm/`, resources in `resources@android`. Packages keep their `org/meshtastic/...`
directories under `src/`. The one custom alias is `transport-ws`'s `cio` (jvm, android,
iosArm64, iosSimulatorArm64, macosArm64, linuxX64, linuxArm64), which holds the single CIO
`HttpClient` builder and the TLS trust plumbing (`applyWsTls` and the `configurePlatformTrust`
expect/actuals). `transport-tcp` omits js and wasmJs, so its `src/` is non-web code. macOS is macosArm64
only. `scripts/check-architecture.sh` refuses Gradle-layout source directories.

### Packet codec pipeline

```
ByteArray ←→ MqttDecoder/MqttEncoder ←→ MqttPacket (sealed interface hierarchy)
```

`MqttPacket` is a sealed interface with data class implementations for each of the 15 MQTT 5.0 packet types. Encode and decode are separate top-level/extension functions, not methods on the packet classes. Properties are modeled as a dedicated `MqttProperties` class shared across packet types.

### Implementation status

All protocol features are fully implemented: 15 MQTT 5.0 packet types, QoS 0/1/2 state machines, enhanced auth, topic aliases, flow control, auto-reconnect, will messages, shared subscriptions, and request/response. MQTT 3.1.1 is also fully supported via a `MqttProtocolVersion` enum threaded through the codec and connection layers. See README.md for detailed coverage tables.

## Build & Test Commands

```bash
./kotlin build                     # compile all targets (Apple targets only build on macOS)
./kotlin test -p jvm               # JVM tests
./kotlin test -p jvm -m core       # one module
./kotlin test -p android -p wasmJs -p linuxX64
scripts/js-test.sh                 # js tests under Node; `./kotlin test` has no js task
./kotlin test -p macosArm64 -p iosSimulatorArm64   # macOS
./kotlin test -p mingwX64          # Windows

# Single test class (`./kotlin test --help` lists the filters):
./kotlin test -m core -p jvm --include-classes org.meshtastic.mqtt.MqttEncoderDecoderTest

# Single test method:
./kotlin test -m core -p jvm --include-test org.meshtastic.mqtt.MqttEncoderDecoderTest.connectMinimal

# Formatting & linting:
./kotlin check lint detekt         # ktlint, license headers, test names Kotlin/Native accepts, detekt
./kotlin do lintFormat             # auto-format

# Binary compatibility:
./kotlin check abi                 # after ./kotlin build, on macOS (reads every target's klib)
./kotlin do updateAbi              # rewrite the dumps under each module's api/

# Coverage (80% line coverage merged over the three libraries):
./kotlin do koverAgent
./kotlin test -m <module> -p jvm --jvm-args="$(cat build/kover/<module>.jvm-args)"   # per module, each with its own args
./kotlin do koverReport            # writes build/kover/<module>.xml
scripts/coverage-gate.sh

# Documentation:
./kotlin do dokka
scripts/docs-site.sh build/site

# Architecture boundary:
scripts/check-architecture.sh

# Publish locally:
KOTLIN_CLI_JAVA_OPTIONS=-Dmaven.repo.local=<dir> ./kotlin publish mavenLocal
```

`./kotlin check` with no names also runs all tests it has tasks for, which leaves out js. Samples:
`./kotlin run -m desktop-app`, `./kotlin run -m android-app` (device or emulator),
`./kotlin run -m web-app` (browser).

Build system: Kotlin Toolchain (`project.yaml`, `module.yaml`) with the version catalog
`gradle/libs.versions.toml`, updated by Renovate. The `kotlin` wrapper is bumped by the nightly
`toolchain-update.yml` workflow.

<rules>
- **No Framework Bleed:** NEVER import `java.*`, `android.*`, or any platform API in common `src/`. Use KMP equivalents: `kotlinx.coroutines.sync.Mutex` for locks, `kotlinx.io` or Ktor's `ByteReadChannel`/`ByteWriteChannel` for I/O.
- **Dependency Discipline:** Zero dependencies beyond Ktor + kotlinx-coroutines + kotlinx-io-bytestring (already a transitive Ktor dependency). Check `gradle/libs.versions.toml` before adding anything. Prefer removing dependencies over adding them.
- **Zero Lint Tolerance:** A task is incomplete if `./kotlin check lint detekt` does not pass.
- **Spec Compliance:** Every packet encoder/decoder must match the byte-level layout in the OASIS MQTT 5.0 specification exactly. When in doubt, cite the relevant spec section number.
- **Test Coverage:** Every new packet type, property, or protocol feature must have encode/decode round-trip tests with known byte sequences from the spec. QoS 2 flow tests must cover the full state machine including retransmission and session resumption.
- **Internal by Default:** In `:core`, the public surface is `MqttClient`, `MqttConfig`, `MqttMessage`, `PublishProperties`, `MqttEndpoint`, `QoS`, `ConnectionState`, `ReasonCode`, `WillConfig`, `MqttLogger`, `MqttLogLevel`, `RetainHandling`, `AuthChallenge`, `MqttProtocolVersion`, the transport SPI (`MqttTransport`, `MqttTransportFactory` + its `plus` operator), the VBI framing helper (`VariableByteInt`, `VbiResult`), the convenience extensions (`messagesForTopic`, `messagesMatching`, `use`), and the `MqttClient(clientId) {}` factory. Everything else — including `MqttProperties` and the entire `MqttPacket` hierarchy — is `internal`. Transport modules add `TcpTransport`/`TcpTransportFactory` and `WebSocketTransport`/`WebSocketTransportFactory`. Enforced by the Konsist allowlist (ADR-0008) and `./kotlin check abi`.
- **Concurrency Safety:** Use `Mutex` for send operations (one packet on the wire at a time). Use `StateFlow`/`SharedFlow` for observable state. No shared mutable state. Use `Mutex`-guarded counters for packet ID allocation.
- **Read Before Refactoring:** When a pattern contradicts best practices, analyze whether it is a deliberate design choice before proposing a change.
</rules>

## Key Implementation Details

### Keepalive

Send PINGREQ every `keepAliveSeconds * 0.75` if no other packet was sent. If no PINGRESP within `keepAliveSeconds`, treat connection as dead and trigger reconnect (if enabled) or disconnect.

### Single-writer discipline

Ktor's byte channels are single-writer: two coroutines touching one channel corrupt its kotlinx.io
segment list (`Segment.compact` "Check failed.", or an NPE in the TLS `writeRecord` path — see
[KTOR-7729](https://youtrack.jetbrains.com/issue/KTOR-7729), open upstream). **Closing counts as
writing** — `socket.close()` cancels that same channel and, under TLS, hands it to ktor's
`cio-tls-closer` coroutine to flush close_notify.

So `sendMutex` guards teardown as well as sends. `TransportWriter.shutdown` is the only
path that closes the transport: it takes `sendMutex`, cancels and joins the read loop and keepalive
while holding it, then writes any DISCONNECT and closes — all under one lock acquisition, in a
`NonCancellable` block because the loops it cancels are usually its own caller. Both transports
guard `close()` the same way for direct SPI users. Every wait is bounded (2s) so a writer wedged on
a dead peer cannot stall a reconnect.

Anything new that writes to the transport, or closes it, has to join this discipline.

### TCP vs WebSocket framing

- **TCP** (`TcpTransport.receive()`): Parse fixed header byte → decode variable-length remaining length → read exactly that many bytes. Handle partial reads correctly — this is the trickiest part.
- **WebSocket** (`WebSocketTransport.receive()`): One binary WebSocket frame = one MQTT packet. The WS layer handles framing, so `receive()` just reads one frame.

### Wire protocol encoding

- **UTF-8 strings:** 2-byte big-endian length prefix + UTF-8 bytes
- **Variable Byte Integer (VBI):** 7 data bits + 1 continuation bit (MSB) per byte, max 4 bytes (max value 268,435,455)
- **Fixed header:** `[packet type (4 bits)][flags (4 bits)]` + remaining length (VBI)
- **Properties section:** property length (VBI) + sequence of `(property ID (VBI) + typed value)`
- **Binary Data:** 2-byte big-endian length prefix + raw bytes

### QoS 2 state machine

Track each packet ID through: PUBLISH → PUBREC → PUBREL → PUBCOMP. Persist in-flight state for session resumption when `cleanStart = false`. Handle duplicate detection via the DUP flag.

### Packet ID management

Monotonically increasing 16-bit counter wrapping at 65535 using `Mutex`-guarded state. Track in-flight packets in a map keyed by packet ID for PUBACK/PUBREC/PUBREL/PUBCOMP correlation.

### Subscription refusals

A SUBACK answers each filter separately (§3.9.3), and a code at 0x80 and above is the broker
refusing that one. `subscribe` records the granted filters and then throws
`MqttException.SubscriptionRefused`, carrying both sets: a refusal that returned normally would
leave the caller believing it was subscribed to something it will hear nothing on, which no client
can tell apart from a quiet topic. A reason-code count that does not match the filters sent is a
`ProtocolError` rather than a truncated pairing.

`resubscribe` after a reconnect is the deliberate exception - it drops the refused filter and logs
it, because a throw inside the reconnect loop fails the whole attempt and would cost every other
subscription just re-established.

### Flow control

Honor the server's Receive Maximum property — do not exceed the allowed number of concurrent in-flight QoS 1/2 publishes. Use a semaphore or similar mechanism to block `publish()` when the limit is reached.

## Testing Strategy

- All tests in `commonTest` using `kotlin.test` + `kotlinx-coroutines-test`
- **Encode/decode round-trips** for every packet type with known byte sequences from the MQTT 5.0 spec
- **Client state machine tests** using a `FakeTransport` (in-memory queue implementing `MqttTransport`)
- **QoS 2 flow tests** covering the full PUBREC→PUBREL→PUBCOMP state machine, including retransmission and session resumption
- **Property tests** — encode/decode for every MQTT 5.0 property type
- **Edge cases** — malformed packets, partial reads, variable-length integer boundaries (0, 127, 128, 16383, 16384, 2097151, 2097152, 268435455)
- **Integration tests** (optional/manual) — connect to a real MQTT 5.0 broker

## Publishing

- Group: `org.meshtastic`
- Publishing uses the Toolchain per `settings.publishing` in `published.module-template.yaml`; each
  module sets its own `artifactId`, so the coordinates are:
  - `mqtt-client-core`
  - `mqtt-client-transport-tcp`
  - `mqtt-client-transport-ws`
  - `mqtt-client-bom` (a checked-in `bom/pom.xml` pinning the above to one version; the Toolchain
    has no BOM product, so `scripts/bom-bundle.sh` signs it into a Central bundle in the release
    job, and the shared publish action uploads it with the modules)
- `scripts/set-version.sh <version>` sets `VERSION`, `published.module-template.yaml` and `bom/pom.xml` together.
- Supported project targets: JVM, Android, iOS (iosArm64, iosSimulatorArm64), macOS (macosArm64), Linux (linuxX64, linuxArm64), Windows (mingwX64), js, wasmJs (`transport-tcp` omits js and wasmJs).
- Each module publishes per-platform artifacts (e.g., `mqtt-client-core-jvm`, `mqtt-client-core-iosarm64`) plus a root artifact with `pom` packaging, and an AAR for Android.
- For Apple platforms, Maven publishes `.klib` artifacts. The klib `unique_name` is `org.meshtastic:mqtt-client-<module>`. XCFramework distribution, if needed, is a separate build step.
- A release is a merged `chore(release): X.Y.Z` PR opened by `prepare-release.yml`; merging it runs `release.yml`, which creates the `vX.Y.Z` tag; see `RELEASING.md`. Record a changelog entry as a `changelog.d/<name>.<section>.md` fragment (format in `changelog.d/README.md`); never edit `CHANGELOG.md` in a PR. Sections are cut with `scripts/changelog.sh`, never by re-rendering the file.

<git_and_prs>
- **Commit Format:** Conventional Commits — `<type>(<scope>): <subject>`.
  - Types: `feat`, `fix`, `docs`, `style`, `refactor`, `test`, `chore`
  - Scopes: `packet`, `transport`, `client`, `codec`, `qos`, `props`, `build`, `ci`, `deps`
  - Subject: imperative mood, no period, under 50 chars.
- **Commit Hygiene:** Squash fixup/polish commits before PR. Each commit = one logical unit of work.
- **PR Titles:** Conventional commit format, under 72 characters.
- **PR Descriptions:** State *what changed* and *why*. Bullet list of changes. Reference issues with `Fixes #N`.
</git_and_prs>

<documentation_sync>
`AGENTS.md` is the single source of truth for agent instructions. Agent-specific files redirect here:
- `.github/copilot-instructions.md` — Copilot redirect to `AGENTS.md`.
- `CLAUDE.md` — Claude Code entry point; imports `AGENTS.md` and adds Claude-specific instructions.
- `.github/instructions/` — Copilot context-specific rules using `applyTo` patterns.

Do NOT duplicate content into agent-specific files. When you modify architecture, protocol scope, build tasks, or conventions, update `AGENTS.md`.
</documentation_sync>
