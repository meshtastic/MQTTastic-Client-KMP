/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
import io.gitlab.arturbosch.detekt.Detekt
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.withType
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

/**
 * Shared Kotlin Multiplatform configuration for the library modules
 * (`:core`, `:transport-tcp`, `:transport-ws`).
 *
 * Declares the common (non-browser) target set once so module build files don't repeat it.
 * Modules that also target the browser add `wasmJs { browser() }` themselves; the TCP
 * transport, which cannot run on wasmJs, simply omits it.
 */
@OptIn(ExperimentalAbiValidation::class)
class MqttKmpLibraryConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) =
        with(target) {
            val libs = extensions.getByType<VersionCatalogsExtension>().named("libs")

            with(pluginManager) {
                apply("org.jetbrains.kotlin.multiplatform")
                apply("org.jetbrains.dokka")
            }

            extensions.configure<KotlinMultiplatformExtension> {
                jvmToolchain(
                    libs
                        .findVersion("javaToolchain")
                        .get()
                        .requiredVersion
                        .toInt(),
                )

                // Strict explicit API mode: every public/protected declaration must
                // state its visibility and return type explicitly. Compiler-enforced
                // companion to the Konsist allowlist (ADR-0008) and checkKotlinAbi.
                explicitApi()

                // Validate the full cross-platform ABI (klib/native + common), not JVM only.
                // `updateKotlinAbi` writes the JVM and merged klib baselines under api/ and
                // `checkKotlinAbi` verifies them. Targets the host can't build are inferred
                // from the committed dump; regenerate the full dump on a macOS host.
                abiValidation()

                jvm()
                iosArm64()
                iosSimulatorArm64()
                macosArm64()
                linuxX64()
                linuxArm64()
                mingwX64()

                applyDefaultHierarchyTemplate()

                sourceSets.getByName("commonMain").dependencies {
                    implementation(libs.findLibrary("kotlinx-coroutines-core").get())
                }
                sourceSets.getByName("commonTest").dependencies {
                    implementation(libs.findLibrary("kotlin-test").get())
                    implementation(libs.findLibrary("kotlinx-coroutines-test").get())
                }
            }

            wireDetektIntoCheck()
        }

    /**
     * The detekt plugin's bare `detekt` task only knows the JVM-style `src/main/kotlin` layout, so
     * in a KMP module it is always NO-SOURCE. The real analysis lives in the per-source-set tasks
     * the plugin registers instead (`detektMetadataCommonMain`, `detektJvmMain`, `detektJvmTest`,
     * `detektLinuxX64Main`, …), and none of them is wired into `check` by default.
     *
     * Aggregate them into a single `detektAll` task and make `check` depend on it, so both CI and
     * the documented local gate actually perform static analysis.
     */
    private fun Project.wireDetektIntoCheck() {
        pluginManager.withPlugin("io.gitlab.arturbosch.detekt") {
            val detektAll =
                tasks.register("detektAll") {
                    group = "verification"
                    description = "Runs detekt over every Kotlin source set in this module."
                    // The bare `detekt` task is excluded: it is NO-SOURCE for KMP layouts.
                    dependsOn(tasks.withType<Detekt>().matching { it.name != "detekt" })
                }
            tasks.named("check") { dependsOn(detektAll) }
        }
    }
}
