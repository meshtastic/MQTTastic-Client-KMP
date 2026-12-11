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
}
