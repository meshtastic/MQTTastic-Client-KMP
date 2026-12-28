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
package org.meshtastic.mqtt.transport.ws

import io.ktor.client.plugins.plugin
import io.ktor.client.plugins.websocket.WebSockets
import kotlin.test.Test
import kotlin.test.assertEquals

class WsHttpClientWebTest {
    // The Js engine's session throws from the maxFrameSize setter, which Ktor calls for any value but its default,
    // so a custom cap fails every connection.
    @Test
    fun webClientLeavesFrameSizeAtKtorDefault() {
        val client = buildWsHttpClient("broker.example", 16L * 1024 * 1024, configureTls = null)
        try {
            assertEquals(Int.MAX_VALUE.toLong(), client.plugin(WebSockets).maxFrameSize)
        } finally {
            client.close()
        }
    }
}
