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

import io.ktor.client.plugins.websocket.WebSocketException
import kotlinx.coroutines.test.runTest
import org.meshtastic.mqtt.MqttEndpoint
import kotlin.test.Test
import kotlin.test.assertFailsWith

// Nothing listens on port 1, so each connect fails: what differs is how.
class WebSocketTransportWebTest {
    @Test
    fun severalSubProtocolsReachTheNetwork() =
        runTest {
            val transport = WebSocketTransport()
            try {
                assertFailsWith<WebSocketException> { transport.connect(endpoint("mqtt", "mqttv5")) }
            } finally {
                transport.close()
            }
        }

    @Test
    fun javaScriptErrorSurfacesAsException() =
        runTest {
            val transport = WebSocketTransport()
            try {
                // A repeated sub-protocol makes the WebSocket constructor itself throw.
                assertFailsWith<IllegalStateException> { transport.connect(endpoint("mqtt", "mqtt")) }
            } finally {
                transport.close()
            }
        }

    private fun endpoint(vararg protocols: String) = MqttEndpoint.WebSocket("ws://127.0.0.1:1/mqtt", protocols.toList())
}
