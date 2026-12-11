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

import okio.IOException
import org.meshtastic.mqtt.MqttMessage
import org.meshtastic.proto.PortNum
import org.meshtastic.proto.ServiceEnvelope
import kotlin.time.TimeSource

internal fun MqttMessage.toDisplayMessage(id: Long): DisplayMessage {
    val rawUtf8 = payloadAsString()
    val meshtastic =
        try {
            decodeMeshtastic(this)
        } catch (_: IOException) {
            null
        }
    return DisplayMessage(
        id = id,
        topic = topic,
        payload = meshtastic?.let { formatMeshtastic(it) } ?: rawUtf8,
        rawUtf8 = rawUtf8,
        receivedAt = TimeSource.Monotonic.markNow(),
        qos = qos,
        retained = retain,
        meshtastic = meshtastic,
    )
}

private fun decodeMeshtastic(msg: MqttMessage): MeshtasticInfo? {
    val bytes = msg.payload.toByteArray()
    val envelope = bytes.takeIf { it.isNotEmpty() }?.let { ServiceEnvelope.ADAPTER.decode(it) }
    val packet = envelope?.packet ?: return null

    val isEncrypted = packet.encrypted.let { it != null && it.size > 0 }
    val decoded = packet.decoded

    val portnum = decoded?.portnum?.takeIf { it != PortNum.UNKNOWN_APP }
    val payloadText =
        if (portnum == PortNum.TEXT_MESSAGE_APP && decoded != null) {
            decoded.payload.utf8()
        } else {
            null
        }

    return MeshtasticInfo(
        gatewayId = envelope.gateway_id,
        channelId = envelope.channel_id,
        from = "!${formatNodeId(packet.from)}",
        to = "!${formatNodeId(packet.to)}",
        packetId = "0x${packet.id.toUInt().toString(radix = 16)}",
        portnum = portnum?.name,
        payloadText = payloadText,
        hopLimit = packet.hop_limit,
        rxSnr = packet.rx_snr,
        rxRssi = packet.rx_rssi,
        isEncrypted = isEncrypted,
    )
}

private fun formatNodeId(nodeNum: Int): String = nodeNum.toUInt().toString(radix = 16).padStart(length = 8, padChar = '0')

private fun formatMeshtastic(info: MeshtasticInfo): String =
    buildString {
        append("${info.from} → ${info.to}")
        if (info.isEncrypted) {
            append(" [encrypted]")
        } else if (info.portnum != null) {
            append(" [${info.portnum}]")
            if (info.payloadText != null) {
                append(": ${info.payloadText}")
            }
        }
        append(" via ${info.gatewayId}")
    }
