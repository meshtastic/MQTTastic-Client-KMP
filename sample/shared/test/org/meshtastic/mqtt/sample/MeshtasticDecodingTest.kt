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
package org.meshtastic.mqtt.sample

import org.meshtastic.mqtt.MqttMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MeshtasticDecodingTest {
    @Test
    fun malformed_protobuf_payload_shows_raw_text_without_meshtastic_info() {
        val garbage = byteArrayOf(0x0A, 0x7F, 0x01)
        val display = MqttMessage(topic = "msh/test", payload = garbage).toDisplayMessage(id = 7)

        assertNull(display.meshtastic)
        assertEquals(garbage.decodeToString(), display.payload)
        assertEquals(7, display.id)
    }
}
