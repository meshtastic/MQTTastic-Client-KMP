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
package org.meshtastic.mqtt.packet

import org.meshtastic.mqtt.MqttProtocolVersion
import org.meshtastic.mqtt.ReasonCode

// Connection-lifecycle packets: CONNECT, CONNACK, DISCONNECT, AUTH.

// --- §3.1 CONNECT ---

internal fun Connect.encodeConnect(version: MqttProtocolVersion): Pair<Int, ByteArray> {
    val parts = mutableListOf<ByteArray>()

    // Variable header
    parts += WireFormat.encodeUtf8String(protocolName)
    parts += byteArrayOf(protocolLevel.toByte())

    // Connect flags
    var connectFlags = 0
    if (cleanStart) connectFlags = connectFlags or CONNECT_FLAG_CLEAN_START
    if (willTopic != null) {
        connectFlags = connectFlags or CONNECT_FLAG_WILL
        connectFlags = connectFlags or (willQos.value shl CONNECT_WILL_QOS_SHIFT)
        if (willRetain) connectFlags = connectFlags or CONNECT_FLAG_WILL_RETAIN
    }
    if (password != null) connectFlags = connectFlags or CONNECT_FLAG_PASSWORD
    if (username != null) connectFlags = connectFlags or CONNECT_FLAG_USERNAME
    parts += byteArrayOf(connectFlags.toByte())

    parts += WireIntegers.encodeTwoByteInt(keepAliveSeconds)
    if (version.supportsProperties) {
        parts += properties.encode()
    }

    // Payload
    parts += WireFormat.encodeUtf8String(clientId)
    if (willTopic != null) {
        if (version.supportsProperties) {
            parts += willProperties.encode()
        }
        parts += WireFormat.encodeUtf8String(willTopic)
        parts += WireFormat.encodeBinaryData(willPayload ?: byteArrayOf())
    }
    username?.let { parts += WireFormat.encodeUtf8String(it) }
    password?.let { parts += WireFormat.encodeBinaryData(it) }

    return 0b0000 to joinByteArrays(parts)
}

// --- §3.2 CONNACK ---

internal fun ConnAck.encodeConnAck(version: MqttProtocolVersion): Pair<Int, ByteArray> {
    val parts = mutableListOf<ByteArray>()
    parts += byteArrayOf(if (sessionPresent) 0x01 else 0x00)
    if (version.supportsProperties) {
        parts += byteArrayOf(reasonCode.value.toByte())
        parts += properties.encode()
    } else {
        // MQTT 3.1.1: single return code byte (§3.2.2.3)
        parts += byteArrayOf(connAckReturnCodeFromReasonCode(reasonCode).toByte())
    }
    return 0b0000 to joinByteArrays(parts)
}

// --- §3.14 DISCONNECT ---

internal fun Disconnect.encodeDisconnect(version: MqttProtocolVersion): Pair<Int, ByteArray> {
    // MQTT 3.1.1 has no variable header or payload (§3.14); v5 short form is SUCCESS with no properties, empty body
    val shortForm = !version.supportsProperties || (reasonCode == ReasonCode.SUCCESS && properties == MqttProperties.EMPTY)
    val body =
        if (shortForm) {
            byteArrayOf()
        } else {
            val parts = mutableListOf<ByteArray>()
            parts += byteArrayOf(reasonCode.value.toByte())
            if (properties != MqttProperties.EMPTY) {
                parts += properties.encode()
            }
            joinByteArrays(parts)
        }
    return 0b0000 to body
}

// --- §3.15 AUTH ---

internal fun Auth.encodeAuth(version: MqttProtocolVersion): Pair<Int, ByteArray> {
    require(version == MqttProtocolVersion.V5_0) {
        "AUTH packets are not supported in MQTT 3.1.1"
    }
    // §3.15.1: Short form — if reason code is SUCCESS and no properties, Remaining Length is 0
    if (reasonCode == ReasonCode.SUCCESS && properties == MqttProperties.EMPTY) {
        return 0b0000 to byteArrayOf()
    }
    val parts = mutableListOf<ByteArray>()
    parts += byteArrayOf(reasonCode.value.toByte())
    parts += properties.encode()
    return 0b0000 to joinByteArrays(parts)
}

// --- Return-code mapping ---

/** Map a [ReasonCode] to an MQTT 3.1.1 CONNACK return code byte (§3.2.2.3). */
internal fun connAckReturnCodeFromReasonCode(rc: ReasonCode): Int =
    when (rc) {
        ReasonCode.SUCCESS -> 0
        ReasonCode.UNSUPPORTED_PROTOCOL_VERSION -> 1
        ReasonCode.CLIENT_IDENTIFIER_NOT_VALID -> 2
        ReasonCode.SERVER_UNAVAILABLE -> V311_CONNACK_SERVER_UNAVAILABLE
        ReasonCode.BAD_USER_NAME_OR_PASSWORD -> V311_CONNACK_BAD_CREDENTIALS
        ReasonCode.NOT_AUTHORIZED -> V311_CONNACK_NOT_AUTHORIZED
        else -> V311_CONNACK_NOT_AUTHORIZED // Map unknown failures to "Not authorized" as a safe fallback
    }
