// SPDX-License-Identifier: GPL-3.0-or-later
package org.meshtastic.toolchain.kover

import org.jetbrains.amper.plugins.Configurable

@Configurable
interface Settings {
    /** Kover class-name wildcards to measure; empty measures every class. */
    val includes: List<String> get() = emptyList()

    /** Kover class-name wildcards left out. */
    val excludes: List<String> get() = emptyList()
}
