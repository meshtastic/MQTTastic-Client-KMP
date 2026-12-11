// SPDX-License-Identifier: GPL-3.0-or-later
package org.meshtastic.toolchain.lint

import org.jetbrains.amper.plugins.Classpath
import org.jetbrains.amper.plugins.ExecutionAvoidance
import org.jetbrains.amper.plugins.Input
import org.jetbrains.amper.plugins.Output
import org.jetbrains.amper.plugins.TaskAction
import java.io.File
import java.nio.file.Path
import java.time.Year
import kotlin.io.path.createParentDirectories
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.relativeTo
import kotlin.io.path.walk
import kotlin.io.path.writeText

// ktlint over every Kotlin source file, reading the repo's .editorconfig, a check that each file opens with the license
// header, and a check that test names compile on Kotlin/Native.
@TaskAction(executionAvoidance = ExecutionAvoidance.Disabled)
fun lint(
    @Input settings: Settings,
    moduleDirPath: String,
    @Input ktlintClasspath: Classpath,
    format: Boolean,
    @Output report: Path,
) {
    val moduleDir = Path.of(moduleDirPath)
    val files = moduleDir.listDirectoryEntries()
        .filter { it.isDirectory() && sourceSetOf(it.name) != null }
        .flatMap { dir -> dir.walk().filter { it.isRegularFile() && it.name.endsWith(".kt") }.toList() }
        .filter { it.name !in settings.excludes }
        .sorted()
    report.createParentDirectories()
    if (files.isEmpty()) {
        report.writeText("")
        return
    }

    val moduleYaml = moduleDir.resolve("module.yaml").takeIf { it.isRegularFile() }?.readText()
    val headerProblems = settings.licenseHeader?.let { checkHeaders(it, files, moduleDir, format) }.orEmpty() +
        if (moduleYaml == null || declaresNative(moduleYaml)) checkTestNames(files, moduleDir) else emptyList()

    val command = buildList {
        add(ProcessHandle.current().info().command().orElse("java"))
        add("-cp")
        add(ktlintClasspath.resolvedFiles.joinToString(File.pathSeparator))
        add("com.pinterest.ktlint.Main")
        add("--relative")
        if (format) add("--format")
        // On stdin rather than argv, which Windows caps near 32k characters.
        add("--patterns-from-stdin")
    }
    val process = ProcessBuilder(command).directory(moduleDir.toFile()).redirectErrorStream(true).start()
    process.outputStream.bufferedWriter().use { stdin ->
        files.forEach { stdin.write(it.relativeTo(moduleDir).toString().replace('\\', '/') + "\u0000") }
    }
    // ktlint's embedded compiler warns about sun.misc.Unsafe on newer JREs; that says nothing about the code.
    val output = process.inputStream.bufferedReader().readLines()
        .filterNot { it.startsWith("WARNING: ") && ("Unsafe" in it || "terminally deprecated" in it) }
        .joinToString("") { "$it\n" }
    val exit = process.waitFor()
    report.writeText(output + headerProblems.joinToString("\n"))
    if (output.isNotBlank()) print(output)
    headerProblems.forEach(::println)
    // A pattern that matches nothing is only a warning to ktlint, and would pass with nothing checked.
    check("No files matched" !in output) { "ktlint matched none of the ${files.size} files it was given" }
    check(exit == 0 && headerProblems.isEmpty()) {
        "lint found problems in ${moduleDir.name}" + if (format) "" else ": run `./kotlin do lintFormat` to fix what can be fixed"
    }
}

private fun checkHeaders(headerFile: Path, files: List<Path>, moduleDir: Path, format: Boolean): List<String> {
    val template = headerFile.readText().trimEnd()
    val pattern = Regex(
        template.split("\$YEAR").joinToString("""\d{4}(?:-\d{4})?""") { Regex.escape(it) },
    ).toPattern()
    val stamped = template.replace("\$YEAR", Year.now().toString())
    return files.mapNotNull { file ->
        val text = file.readText()
        when {
            pattern.matcher(text).lookingAt() -> null
            format -> {
                file.writeText(stamped + "\n\n" + text.trimStart())
                null
            }
            else -> "${file.relativeTo(moduleDir)}: does not open with the license header"
        }
    }
}

/** `src`, `src@jvm`, `test@ios`: the directory's kind and platform qualifier ("" for common), or null for neither. */
private fun sourceSetOf(dirName: String): Pair<String, String>? = listOf("src", "test").firstNotNullOfOrNull { kind ->
    when {
        dirName == kind -> kind to ""
        dirName.startsWith("$kind@") -> kind to dirName.removePrefix("$kind@")
        else -> null
    }
}

private val nonNativePlatforms = setOf("jvm", "android", "js", "wasm", "wasmJs", "wasmWasi", "web")

/**
 * Whether the module's `product` may build a native target: false for a `jvm/`, `android/` or web product, or a
 * `platforms` list naming only non-native platforms. Anything it cannot read counts as native, so the check runs.
 */
internal fun declaresNative(moduleYaml: String): Boolean {
    val product = Regex("""(?m)^product:(.*(?:\n[ \t]+.*|\n[ \t]*#.*)*)""").find(moduleYaml)?.groupValues?.get(1) ?: return true
    val type = Regex("""^\s*(?:type:\s*)?([a-z-]+)/""", RegexOption.MULTILINE).find(product)?.groupValues?.get(1)
    if (type != null && type != "kmp") return false
    val platforms = Regex("""platforms:\s*\[([^\]]*)]""").find(product)?.groupValues?.get(1)?.split(',')
        ?: Regex("""platforms:\s*((?:\n\s*-\s*\S+)+)""").find(product)?.groupValues?.get(1)?.lines()?.map { it.trim().removePrefix("-") }
        ?: return true
    return platforms.map { it.trim() }.filter { it.isNotEmpty() }.any { it !in nonNativePlatforms }
}

private val nativeUnsafeTestName = Regex("fun `([^`]*[,()][^`]*)`")

// Kotlin/Native rejects commas and parentheses in backticked names, and only a native test compile shows it. Common
// tests and any qualifier that is not a known non-native platform may compile for native.
private fun checkTestNames(files: List<Path>, moduleDir: Path): List<String> = files
    .filter { file ->
        val (kind, platform) = sourceSetOf(file.relativeTo(moduleDir).first().name) ?: return@filter false
        kind == "test" && platform !in nonNativePlatforms
    }
    .flatMap { file ->
        file.readText().lineSequence().withIndex().mapNotNull { (index, line) ->
            nativeUnsafeTestName.find(line)?.takeUnless { line.trimStart().startsWith("//") || line.trimStart().startsWith("*") }?.let {
                "${file.relativeTo(moduleDir)}:${index + 1}: test name `${it.groupValues[1]}` has a comma or parenthesis, " +
                    "which Kotlin/Native rejects"
            }
        }.toList()
    }
