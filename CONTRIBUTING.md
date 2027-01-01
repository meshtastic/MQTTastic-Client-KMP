# Contributing to MQTTastic Client KMP

Thank you for your interest in contributing! This guide will help you get started.

## Prerequisites

- **JDK 21** — required to build all targets
- **Xcode** (macOS only) — required for iOS/macOS targets
- **Chrome** — required for wasmJs browser tests
- **Node 20.6+** — required for the js tests (`scripts/js-test.sh`)

## Building

See the **Build & Test Commands** section in [AGENTS.md](AGENTS.md) for the full command reference.

**Quick start:**

```bash
./kotlin build               # Compile all targets (Apple targets only build on macOS)
./kotlin test -p jvm         # JVM tests
./kotlin test -p jvm -m core # One module
```

**Before submitting a PR, ensure all checks pass:**

```bash
./kotlin do lintFormat
./kotlin check lint detekt
./kotlin test -p jvm
./kotlin build && ./kotlin check abi     # on macOS; reads every target's klib
scripts/check-architecture.sh
```

## Code Style

This project uses [ktlint](https://pinterest.github.io/ktlint/) and [detekt](https://detekt.dev/) for formatting and static analysis, the Toolchain's ABI plugin for API compatibility tracking (`./kotlin check abi`, `./kotlin do updateAbi`) and [Kover](https://github.com/Kotlin/kotlinx-kover) for code coverage (`scripts/coverage-gate.sh`, 80% line coverage). The plugins are vendored from [meshtastic/kmp-toolchain](https://github.com/meshtastic/kmp-toolchain) under `plugins/`; change them there, never by hand.

## Architecture & Commit Conventions

See [AGENTS.md](AGENTS.md) for the full architecture rules, commit format, and scope definitions.

## Pull Requests

1. **Fork** the repository and create a feature branch from `main`
2. **Keep commits focused** — one logical change per commit
3. **Write tests** — every new packet type, property, or protocol feature needs encode/decode round-trip tests
4. **Update documentation** — if your change affects the public API or architecture, update `AGENTS.md`
5. **Ensure CI passes** — formatting, linting, and all tests must be green

## Reporting Issues

When filing an issue, please include:
- Library version and Kotlin version
- Target platform(s) affected
- Minimal reproduction steps or code snippet
- Expected vs actual behavior

## Changelog

[`CHANGELOG.md`](CHANGELOG.md) is hand-written in [Keep a Changelog](https://keepachangelog.com/en/1.1.0/) form, and no entry is generated from a commit. A PR never edits it. The entry is a fragment file, `changelog.d/<name>.<section>.md`, where `<name>` is the PR number or a short slug and `<section>` is `breaking`, `added`, `changed`, `deprecated`, `removed`, `fixed` or `security`. The file holds the `- ` bullets exactly as they will read in the changelog; [`changelog.d/README.md`](changelog.d/README.md) has the format.

`scripts/changelog.sh check` validates the fragments in CI, and `scripts/changelog.sh preview` shows what the next release folds in. The script folds, cuts and reads sections without re-rendering the file, so prose under any heading survives a release.

Add a fragment for anything a consumer would notice — a new or changed public API, a behaviour change (including which Ktor engine a transport selects, or how a connection reacts to a broker), a fix to something they could have hit, a security property. Refactors, test-only changes, CI work and sample-only changes need none; the `sample/` modules publish nothing.

**A change that moves any `api/*.api` or `api/*.klib.api` dump always needs a fragment**, and `core`, `transport-tcp` and `transport-ws` each carry a JVM dump and a klib dump. It is `breaking` if a consumer has to change code rather than just recompile. `### Breaking` comes first in a version's section because, with committed ABI dumps, the first thing a consumer needs to know is whether recompiling is enough.

The changelog is also what the GitHub Release page says. `release.yml` puts `scripts/changelog.sh notes X.Y.Z` in the release body, and GitHub's own `generate_release_notes` is off, so a release is described once. A release PR runs `scripts/changelog.sh cut X.Y.Z`, which folds the fragments into `## [Unreleased]` before cutting.

## Releasing

See [RELEASING.md](RELEASING.md).

## License

By contributing, you agree that your contributions will be licensed under the [GNU General Public License v3.0](LICENSE).
