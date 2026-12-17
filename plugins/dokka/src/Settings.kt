// SPDX-License-Identifier: GPL-3.0-or-later
package org.meshtastic.toolchain.dokka

import org.jetbrains.amper.plugins.Configurable

@Configurable
interface Settings {
    /**
     * Markdown files, relative to the module, whose `# Module <name>` and `# Package <name>` sections Dokka puts
     * on the module and package pages.
     */
    val includes: List<String> get() = emptyList()

    /** The name the pages show and `# Module <name>` matches; the module's own name when unset. */
    val moduleName: String?

    /** The web URL of the module's `src` directory, such as a GitHub blob URL; each declaration links to its line there. */
    val sourceUrl: String?
}
