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
package org.meshtastic.mqtt.architecture

import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.container.KoScope
import com.lemonappdev.konsist.api.provider.KoPathProvider
import com.lemonappdev.konsist.api.verify.assertFalse
import com.lemonappdev.konsist.api.verify.assertTrue
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Architectural invariants for the `:core` module, enforced with
 * [Konsist](https://docs.konsist.lemonappdev.com). These catch design drift on the introducing PR
 * — with a readable failure — rather than waiting for an ABI dump diff (`checkKotlinAbi`) to notice a leak.
 *
 * The scan covers every module's main sources (`src/`, `src@<platform>/`), so every rule is scoped to
 * `/core/src…` to keep `:core`'s contract independent of the transport modules. Mirrors AGENTS.md §Rules and the ADRs:
 *  - `:core`'s common sources (`core/src/`) have zero platform-API bleed (no `java.`/`javax.`/`android.`/`platform.`).
 *  - The codec internals stay `internal`: `MqttProperties`, the sealed `MqttPacket`, and every
 *    packet implementation (which must also be an immutable `data class`).
 *  - Every public top-level type in `:core` is on an explicit allowlist (ADR-0008).
 *
 * Note: there is intentionally no "no `println`" rule — [org.meshtastic.mqtt.MqttLogger.println]
 * is a legitimate println-backed logger factory. Logging discipline is the `MqttLogger` abstraction,
 * not a blanket ban.
 */
class ArchitectureTest {
    private val coreCommonMainFiles by lazy {
        production
            .files
            .filter { it.scanPath.startsWith("/core/src/") }
    }

    @Test
    fun `core commonMain scope is not empty`() {
        assertTrue(coreCommonMainFiles.isNotEmpty(), "no /core/src/ files matched, so every rule here verified nothing")
    }

    @Test
    fun `core commonMain does not import java_ APIs`() {
        coreCommonMainFiles.assertFalse { file ->
            file.imports.any { import ->
                import.name.startsWith("java.") ||
                    import.name.startsWith("javax.")
            }
        }
    }

    @Test
    fun `core commonMain does not import android_ APIs`() {
        coreCommonMainFiles.assertFalse { file ->
            file.imports.any { import -> import.name.startsWith("android.") }
        }
    }

    @Test
    fun `core commonMain does not import kotlin native platform_ APIs`() {
        coreCommonMainFiles.assertFalse { file ->
            file.imports.any { import -> import.name.startsWith("platform.") }
        }
    }

    @Test
    fun `MqttProperties stays internal`() {
        production
            .classes()
            .filter { it.name == "MqttProperties" }
            .assertTrue { it.hasInternalModifier }
    }

    @Test
    fun `MqttPacket sealed interface stays internal`() {
        production
            .interfaces()
            .filter { it.name == "MqttPacket" }
            .assertTrue { it.hasInternalModifier }
    }

    @Test
    fun `MqttPacket implementations stay internal`() {
        production
            .classes()
            .filter { it.hasParentWithName("MqttPacket") }
            .assertTrue { it.hasInternalModifier }
    }

    @Test
    fun `MqttPacket implementations are data classes`() {
        production
            .classes()
            .filter { it.hasParentWithName("MqttPacket") }
            .assertTrue { it.hasDataModifier }
    }

    @Test
    fun `MqttPacket implementation fields are immutable`() {
        production
            .classes()
            .filter { it.hasParentWithName("MqttPacket") }
            .flatMap { it.properties() }
            .assertTrue { it.isVal }
    }

    @Test
    fun `core public top-level classes are on the allowlist`() {
        production
            .classes()
            .filter { it.isCoreMain && it.isTopLevel && !it.hasInternalModifier && !it.hasPrivateModifier }
            .assertTrue { it.name in PUBLIC_API_ALLOWLIST }
    }

    @Test
    fun `core public top-level interfaces are on the allowlist`() {
        production
            .interfaces()
            .filter { it.isCoreMain && it.isTopLevel && !it.hasInternalModifier && !it.hasPrivateModifier }
            .assertTrue { it.name in PUBLIC_API_ALLOWLIST }
    }

    @Test
    fun `core public top-level objects are on the allowlist`() {
        production
            .objects()
            .filter { it.isCoreMain && it.isTopLevel && !it.hasInternalModifier && !it.hasPrivateModifier }
            .assertTrue { it.name in PUBLIC_API_ALLOWLIST }
    }

    private companion object {
        /**
         * The checkout under test: the nearest directory holding `project.yaml`. Konsist's own root search
         * looks for `gradlew` or a `.git` directory, so in a git worktree it lands on the enclosing checkout.
         */
        val projectRoot: File by lazy {
            generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
                .first { File(it, "project.yaml").isFile }
        }

        /** Path relative to [projectRoot], with a leading `/`. */
        val KoPathProvider.scanPath: String
            get() = path.replace('\\', '/').removePrefix(projectRoot.path.replace('\\', '/'))

        /** Any of core's main sources: the common `src/` or a platform `src@<platform>/`. */
        val KoPathProvider.isCoreMain: Boolean
            get() = scanPath.startsWith("/core/src/") || scanPath.startsWith("/core/src@")

        /** Every module's main source directories; `test/` and `test@<platform>/` are never scanned. */
        val production: KoScope by lazy {
            val modules = projectRoot.listFiles().orEmpty().toList() + File(projectRoot, "sample").listFiles().orEmpty()
            val sourceDirs =
                modules
                    .flatMap { it.listFiles().orEmpty().toList() }
                    .filter { it.isDirectory && (it.name == "src" || it.name.startsWith("src@")) }
                    .map { it.path }
            Konsist.scopeFromExternalDirectories(sourceDirs)
        }

        /**
         * The complete set of public top-level types `:core` exposes. Promoting a new type to
         * `public` is a deliberate SemVer commitment — add it here in the same PR, or mark it
         * `internal`. The transport SPI ([org.meshtastic.mqtt.MqttTransport] /
         * [org.meshtastic.mqtt.MqttTransportFactory]) and the VBI framing helper
         * ([org.meshtastic.mqtt.packet.VariableByteInt]) are public on purpose — see ADR-0006/0008.
         */
        val PUBLIC_API_ALLOWLIST =
            setOf(
                "AuthChallenge",
                "ConnectionState",
                "MqttClient",
                "MqttConfig",
                "MqttDsl",
                "MqttEndpoint",
                "MqttException",
                "MqttLogLevel",
                "MqttLogger",
                "MqttMessage",
                "MqttProtocolVersion",
                "MqttTransport",
                "MqttTransportFactory",
                "ProbeResult",
                "ProbeServerInfo",
                "PublishProperties",
                "QoS",
                "ReasonCode",
                "RetainHandling",
                "Subscription",
                "VariableByteInt",
                "VbiResult",
                "WillConfig",
            )
    }
}
