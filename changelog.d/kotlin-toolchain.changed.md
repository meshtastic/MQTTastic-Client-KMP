- The library builds with the Kotlin Toolchain (`./kotlin`) instead of Gradle. Artifact ids are
  unchanged; each module's root artifact is now a `pom` with no javadoc jar of its own, and the
  POMs carry no `issueManagement` or `inceptionYear`.
- `kotlinx-coroutines-core` is a compile-scope dependency of every module, since the public API
  returns `SharedFlow` and `StateFlow`; it was runtime scope before.
- The sample release assets are one runnable desktop jar in place of the `.dmg`, `.msi` and
  `.deb` installers. Snapshots publish on dispatch of `snapshot.yml` rather than on every push.
