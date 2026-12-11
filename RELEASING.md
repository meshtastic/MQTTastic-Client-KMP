# Releasing

MQTTastic publishes `org.meshtastic:mqtt-client-core`, `mqtt-client-transport-tcp` and
`mqtt-client-transport-ws` to Maven Central with the Kotlin Toolchain, and
`mqtt-client-bom` from the checked-in `bom/pom.xml`. The workflows are
`.github/workflows/prepare-release.yml` and `release.yml`.

## Version

The `VERSION` file is the version. `scripts/set-version.sh <version>` sets `VERSION`,
`published.module-template.yaml` and `bom/pom.xml` together. The release workflow
creates the `vX.Y.Z` tag.

## Secrets

`SIGNING_KEY` and `SIGNING_PASSWORD` (the in-memory GPG key), and `OSSRH_USERNAME` and
`OSSRH_PASSWORD` (a Central Portal token). The workflow passes them to the Toolchain as
`KOTLIN_TOOLCHAIN_*` variables.

## Cutting a release

1. Pick `X.Y.Z` (SemVer; before 1.0 a minor may break).
2. Dispatch `prepare-release.yml`. It opens a `chore(release): X.Y.Z` PR that cuts
   `CHANGELOG.md` from the `changelog.d/` fragments and sets the version with
   `scripts/set-version.sh`.
3. If the public API changed, run `./kotlin do updateAbi` and commit `api/` on that PR.
4. Merge the PR. The change to `CHANGELOG.md` runs `release.yml`.

A dispatch of `release.yml` with `dry_run=true` runs every gate and rehearses the upload
against a local stand-in Portal, without tagging or publishing. A dispatch can also retry
a version; `force_upload` re-uploads.

## What the workflow does, in order

1. The resolve job requires green CI on the commit (the checks the `main` ruleset
   requires).
2. A macOS job requires a non-empty `scripts/changelog.sh notes X.Y.Z` section, which
   becomes the GitHub Release body verbatim, then builds all targets and runs the JVM tests.
3. It stages the publication and checks it with the `kotlin-toolchain-publish` action: no
   `-SNAPSHOT`, wasm artifact ids, bundle check.
4. It builds the BOM bundle with `scripts/bom-bundle.sh`, attests the artifacts, and
   uploads to Central (`publishingMode` manual; the action publishes once the upload
   matches).
5. It pushes the `vX.Y.Z` tag and makes the GitHub Release.

Follow-on jobs attach the sample artifacts (an unsigned APK, one runnable desktop jar that
carries Skia for every desktop OS, and the wasmJs web zip) and CycloneDX and SPDX
SBOMs to the Release.

## After releasing

Upload the BOM bundle by hand at https://central.sonatype.com/publishing once the
modules publish: it is the run's `mqtt-client-bom-X.Y.Z-central-bundle` artifact; the Toolchain has no BOM product.

`repo1.maven.org` lags the Central Portal by 10 to 30 minutes. Downstream bumps wait
until `https://repo1.maven.org/maven2/org/meshtastic/mqtt-client-core/X.Y.Z/` resolves.

## Snapshots

`snapshot.yml` is dispatch only. It publishes `<tag>.<n>-g<sha>-SNAPSHOT` to Central's
snapshot repository; a push to `main` publishes nothing.

## Klib names

A klib's `unique_name` is `org.meshtastic:mqtt-client-<module>`, which the Toolchain does
not let a module set. Only a prebuilt Native klib compiled against the old name is
affected, so the first release with this build is a minor.
