---
applyTo: "**/module.yaml,**/*.module-template.yaml,project.yaml,gradle/libs.versions.toml"
---

# Build Rules

- The build is the Kotlin Toolchain: `project.yaml` lists the modules, each `module.yaml` declares one, and shared settings live in the root `*.module-template.yaml` files.
- All dependency versions live in `gradle/libs.versions.toml` and are referenced as `$libs.*` - never hardcode versions in a `module.yaml`.
- Put a setting in a template when more than one module needs it; keep a `module.yaml` to what is specific to that module.
- Source directories are `src/` (common), `src@<platform>` (`src@jvm`, `src@android`, `src@native`, `src@apple`, `src@linux`, `src@mingw`, `src@web`), `test/` and `test@jvm/`. Never add Gradle-layout directories (`src/commonMain/kotlin`); `scripts/check-architecture.sh` refuses them.
- `transport-ws`'s `cio` alias (jvm, android, iosArm64, iosSimulatorArm64, macosArm64, linuxX64, linuxArm64) is the one custom platform group; it is declared in that module's `module.yaml`.
- `core` declares no dependency on another module of this project (ADR-0006); its test-dependencies may.
- Supported platforms: jvm, android, iosArm64, iosSimulatorArm64, macosArm64, linuxX64, linuxArm64, mingwX64, js, wasmJs (`transport-tcp` omits js and wasmJs).
- `./kotlin test` has no js test task; `scripts/js-test.sh` runs the js tests under Node.
- `plugins/` is vendored from meshtastic/kmp-toolchain by `scripts/sync-toolchain-plugins.sh`; never edit it by hand.
- Publishing: group `org.meshtastic`, one artifact per module named `mqtt-client-<module>` (set per module), configured by `published.module-template.yaml`. The BOM is the checked-in `bom/pom.xml`.
