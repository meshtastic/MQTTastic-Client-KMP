---
name: mqtt-kmp
description: 'Use when changing MQTTastic-Client-KMP: packet encoding, client state, transports, targets or the public API. Module map, build commands and the MQTT 5.0 rules the code must keep.'
---

# MQTTastic Client KMP

## Project Facts
- **Language:** Kotlin Multiplatform (version in `common.module-template.yaml`)
- **Build:** JetBrains Kotlin Toolchain (`./kotlin`, `project.yaml`, `module.yaml`); version catalog at `gradle/libs.versions.toml`
- **Targets:** jvm, android, iosArm64, iosSimulatorArm64, macosArm64, linuxX64, linuxArm64, mingwX64, js, wasmJs
- **Dependencies:** Ktor, kotlinx-coroutines, kotlinx-io-bytestring (zero external deps beyond these); versions in `gradle/libs.versions.toml`
- **Protocol:** Full MQTT 5.0 and 3.1.1 (all 15 packet types, QoS 0/1/2, enhanced auth, topic aliases, flow control)

## Architecture
- `core/src` - ALL protocol logic (packets, codec, client, connection, properties) and the public transport SPI
- `transport-tcp` - TCP transport (ktor-network), all platforms except js and wasmJs
- `transport-ws` - WebSocket transport (ktor-client-websockets), all platforms including browser
- `MqttTransport` / `MqttTransportFactory` - public SPI in `core`, the sole platform abstraction boundary
- Public API: `MqttClient`, `MqttConfig`, `MqttMessage`, `QoS`, `ConnectionState`, `ReasonCode`, `MqttEndpoint`

## Key Constraints
- No `java.*`, `android.*`, `platform.*` imports in common `src/`
- No dependencies beyond Ktor + coroutines + kotlinx-io
- Packet codecs must match OASIS MQTT 5.0 byte-level spec exactly
- All new features need encode/decode round-trip tests
- Code coverage >=80% enforced by `scripts/coverage-gate.sh`
- `./kotlin check lint detekt` and `./kotlin check abi` must pass

## File Locations
| What | Where |
|------|-------|
| Protocol logic | `core/src/org/meshtastic/mqtt/` |
| Transports | `transport-tcp/src*/`, `transport-ws/src*/` |
| Tests | `core/test/`, `core/test@jvm/` |
| Build config | `project.yaml`, `*/module.yaml`, `*.module-template.yaml`, `gradle/libs.versions.toml` |
| Sample app | `sample/shared/src/`, `sample/*-app/` |
| Agent instructions | `AGENTS.md` (source of truth), `.github/instructions/` |

## Build Commands
```bash
./kotlin build                     # compile all targets
./kotlin test -p jvm               # JVM tests
./kotlin check lint detekt         # ktlint, license headers, detekt
./kotlin do lintFormat             # auto-format
./kotlin check abi                 # public API compatibility
```

## Git Conventions
- Conventional Commits: `<type>(<scope>): <subject>`
- Types: feat, fix, docs, style, refactor, test, chore
- Scopes: packet, transport, client, codec, qos, props, build, ci, deps
