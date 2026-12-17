// SPDX-License-Identifier: GPL-3.0-or-later
package org.meshtastic.toolchain.dokka

import org.jetbrains.amper.plugins.Classpath
import org.jetbrains.amper.plugins.ExecutionAvoidance
import org.jetbrains.amper.plugins.Input
import org.jetbrains.amper.plugins.Output
import org.jetbrains.amper.plugins.TaskAction
import java.io.File
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.isRegularFile
import kotlin.io.path.writeText

private fun String.json() = "\"" + replace("\\", "\\\\").replace("\"", "\\\"") + "\""

@TaskAction(executionAvoidance = ExecutionAvoidance.Disabled)
fun dokkaHtml(
    settings: Settings,
    moduleName: String,
    moduleDirPath: String,
    @Input classpath: Classpath,
    @Input cliClasspath: Classpath,
    @Input pluginsClasspath: Classpath,
    outDirPath: String,
    @Output configDir: Path,
) {
    // Dokka leaves pages of removed declarations behind, so each run starts from an empty directory.
    val out = Path.of(outDirPath).also { it.toFile().deleteRecursively() }.createDirectories()
    val src = Path.of(moduleDirPath, "src")
    val includes = settings.includes.map { Path.of(moduleDirPath, it) }
    includes.forEach { check(it.isRegularFile()) { "dokka: no such file to include: $it" } }
    val name = settings.moduleName ?: moduleName
    val sourceLinks = settings.sourceUrl?.let {
        """, "sourceLinks": [{"localDirectory": ${src.toString().json()}, "remoteUrl": ${it.json()}, "remoteLineSuffix": "#L"}]"""
    }.orEmpty()
    val config = configDir.createDirectories().resolve("dokka.json")
    config.writeText(
        """
        {
          "moduleName": ${name.json()},
          "outputDir": ${out.toString().json()},
          "pluginsClasspath": [${pluginsClasspath.resolvedFiles.joinToString { it.toString().json() }}],
          "sourceSets": [{
            "sourceSetID": {"scopeId": ${moduleName.json()}, "sourceSetName": "common"},
            "displayName": "common",
            "analysisPlatform": "jvm",
            "sourceRoots": [${src.toString().json()}],
            "classpath": [${classpath.resolvedFiles.joinToString { it.toString().json() }}],
            "includes": [${includes.joinToString { it.toString().json() }}]$sourceLinks
          }]
        }
        """.trimIndent(),
    )
    val command = listOf(
        ProcessHandle.current().info().command().orElse("java"),
        "-cp",
        cliClasspath.resolvedFiles.joinToString(File.pathSeparator),
        "org.jetbrains.dokka.MainKt",
        config.toString(),
    )
    check(ProcessBuilder(command).inheritIO().start().waitFor() == 0) { "Dokka failed" }
    println("Dokka HTML: $out")
}
