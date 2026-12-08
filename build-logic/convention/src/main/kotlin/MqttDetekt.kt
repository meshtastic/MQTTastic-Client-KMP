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
import io.gitlab.arturbosch.detekt.extensions.DetektExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.register
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.gradle.kotlin.dsl.withType

/**
 * The detekt plugin's bare `detekt` task only knows the JVM-style `src/main/kotlin` layout, so
 * in a KMP module it is always NO-SOURCE. The real analysis lives in the per-source-set tasks
 * the plugin registers instead (`detektMetadataCommonMain`, `detektJvmMain`, `detektJvmTest`,
 * `detektLinuxX64Main`, …), and none of them is wired into `check` by default.
 *
 * Aggregate them into a single `detektAll` task and make `check` depend on it, so both CI and
 * the documented local gate actually perform static analysis.
 */
fun Project.wireDetektIntoCheck() {
    pluginManager.withPlugin("io.gitlab.arturbosch.detekt") {
        registerUnreadSourceSetDetekt()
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

/**
 * Source sets the plugin's per-compilation tasks never read: `commonTest` is a shared set that no
 * test compilation owns (`detektJvmTest` only sees `jvmTest`), and `mingwMain` is empty in the
 * `detektMingwX64Main` task on any host that cannot compile the mingw target.
 */
private val unreadSourceSets = mapOf("commonTest" to "detektMetadataCommonTest", "mingwMain" to "detektMingwMain")

private fun Project.registerUnreadSourceSetDetekt() {
    pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        val detekt = extensions.getByType(DetektExtension::class.java)
        val sourceSets = extensions.getByType(KotlinMultiplatformExtension::class.java).sourceSets
        unreadSourceSets.forEach { (sourceSetName, taskName) ->
            val sourceSet = sourceSets.findByName(sourceSetName) ?: return@forEach
            tasks.register<Detekt>(taskName) {
                description = "Runs detekt over the $sourceSetName source set."
                setSource(sourceSet.kotlin.sourceDirectories)
                include("**/*.kt", "**/*.kts")
                exclude("**/build/**")
                buildUponDefaultConfig = detekt.buildUponDefaultConfig
                config.setFrom(detekt.config)
                parallel = detekt.parallel
                val reportsDir = layout.buildDirectory.dir("reports/detekt")
                reports.xml.outputLocation.set(reportsDir.map { it.file("$sourceSetName.xml") })
                reports.html.outputLocation.set(reportsDir.map { it.file("$sourceSetName.html") })
                reports.txt.outputLocation.set(reportsDir.map { it.file("$sourceSetName.txt") })
                reports.sarif.outputLocation.set(reportsDir.map { it.file("$sourceSetName.sarif") })
                reports.md.outputLocation.set(reportsDir.map { it.file("$sourceSetName.md") })
            }
        }
    }
}

/**
 * Detekt for a Kotlin Multiplatform module that is not a published library (the sample app): applies
 * detekt with the shared `config/detekt/detekt.yml` and the `detektAll` aggregation, and nothing
 * else. The library conventions' explicit API, ABI validation and coverage stay library-only.
 */
class MqttDetektConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) =
        with(target) {
            pluginManager.apply("io.gitlab.arturbosch.detekt")
            extensions.configure<DetektExtension> {
                buildUponDefaultConfig = true
                config.setFrom(files("${rootProject.projectDir}/config/detekt/detekt.yml"))
            }
            wireDetektIntoCheck()
        }
}
