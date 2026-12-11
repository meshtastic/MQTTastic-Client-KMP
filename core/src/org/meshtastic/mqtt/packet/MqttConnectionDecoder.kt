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
import org.meshtastic.mqtt.QoS
import org.meshtastic.mqtt.ReasonCode

// Connection-lifecycle packets: CONNECT, CONNACK, DISCONNECT, AUTH.

private const val CONNACK_V5_MIN_SIZE = 3
private const val CONNACK_V311_SIZE = 2

/** MQTT 3.1.1 CONNACK return codes 0..5 in wire order (3.1.1 §3.2.2.3), as the 5.0 reason codes they correspond to. */
internal val V311_CONNACK_RETURN_CODES: List<ReasonCode> =
    listOf(
        ReasonCode.SUCCESS,
        ReasonCode.UNSUPPORTED_PROTOCOL_VERSION,
        ReasonCode.CLIENT_IDENTIFIER_NOT_VALID,
        ReasonCode.SERVER_UNAVAILABLE,
        ReasonCode.BAD_USER_NAME_OR_PASSWORD,
        ReasonCode.NOT_AUTHORIZED,
    )

// --- §3.1 CONNECT ---

internal fun decodeConnect(
    body: ByteArray,
    version: MqttProtocolVersion,
): Connect {
    val reader = BodyReader(body)

    val protocolName = reader.utf8String()
    val protocolLevel = reader.byte()

    // Connect Flags — bit 0 is reserved and MUST be 0 (§3.1.2.3)
    val connectFlags = reader.byte()
    require((connectFlags and CONNECT_FLAG_RESERVED_MASK) == 0) { "Bit 0 of Connect Flags must be 0 (§3.1.2.3)" }
    val willFlag = (connectFlags and CONNECT_FLAG_WILL) != 0
    val willQos = QoS.fromValue((connectFlags shr CONNECT_WILL_QOS_SHIFT) and CONNECT_WILL_QOS_MASK)
    val hasPassword = (connectFlags and CONNECT_FLAG_PASSWORD) != 0
    val hasUsername = (connectFlags and CONNECT_FLAG_USERNAME) != 0

    val keepAlive = reader.twoByteInt()
    val properties = if (version.supportsProperties) reader.properties() else MqttProperties.EMPTY
    val clientId = reader.utf8String()

    val willProperties = if (willFlag && version.supportsProperties) reader.properties() else MqttProperties.EMPTY
    val willTopic = if (willFlag) reader.utf8String() else null
    val willPayload = if (willFlag) reader.binaryData() else null
    val username = if (hasUsername) reader.utf8String() else null
    val password = if (hasPassword) reader.binaryData() else null

    return Connect(
        protocolName = protocolName,
        protocolLevel = protocolLevel,
        cleanStart = (connectFlags and CONNECT_FLAG_CLEAN_START) != 0,
        keepAliveSeconds = keepAlive,
        clientId = clientId,
        willTopic = willTopic,
        willPayload = willPayload,
        willQos = willQos,
        willRetain = (connectFlags and CONNECT_FLAG_WILL_RETAIN) != 0,
        willProperties = willProperties,
        username = username,
        password = password,
        properties = properties,
    )
}

// --- §3.2 CONNACK ---

internal fun decodeConnAck(
    body: ByteArray,
    version: MqttProtocolVersion,
): ConnAck {
    // Determine effective decode version. A 3.1.1-only broker receiving a V5.0 CONNECT
    // responds with a 3.1.1 CONNACK (2 bytes, no properties). Detect this and decode
    // as 3.1.1 so the version negotiation layer can handle the rejection gracefully.
    val effectiveVersion =
        if (version.supportsProperties && body.size == CONNACK_V311_SIZE) {
            MqttProtocolVersion.V3_1_1
        } else {
            version
        }

    if (effectiveVersion.supportsProperties) {
        require(body.size >= CONNACK_V5_MIN_SIZE) { "CONNACK body too short" }
    } else {
        require(body.size == CONNACK_V311_SIZE) { "CONNACK body must be exactly 2 bytes for MQTT 3.1.1" }
    }
    // Connect Acknowledge Flags — bits 7-1 are reserved and MUST be 0 (§3.2.2.1)
    require((body[0].toInt() and CONNACK_RESERVED_MASK) == 0) {
        "Reserved bits in Connect Acknowledge Flags must be 0 (§3.2.2.1)"
    }
    val sessionPresent = (body[0].toInt() and 0x01) != 0

    return if (effectiveVersion.supportsProperties) {
        val reasonCode = ReasonCode.fromValue(body.u8(1))
        val (properties, _) = decodePropertiesSection(body, 2)
        ConnAck(sessionPresent = sessionPresent, reasonCode = reasonCode, properties = properties)
    } else {
        // MQTT 3.1.1: single return code byte, no properties (§3.2.2.3)
        val reasonCode = reasonCodeFromConnAckReturnCode(body.u8(1))
        // §3.2.2.3: If return code is non-zero, session present MUST be 0
        if (reasonCode != ReasonCode.SUCCESS) {
            require(!sessionPresent) {
                "MQTT 3.1.1: sessionPresent must be 0 when return code is non-zero (§3.2.2.3)"
            }
        }
        ConnAck(sessionPresent = sessionPresent, reasonCode = reasonCode)
    }
}

// --- §3.14 DISCONNECT ---

internal fun decodeDisconnect(
    body: ByteArray,
    version: MqttProtocolVersion,
): Disconnect =
    // MQTT 3.1.1 has no variable header or payload (§3.14); an empty v5 body is SUCCESS with no properties
    if (!version.supportsProperties || body.isEmpty()) {
        Disconnect()
    } else {
        val reasonCode = ReasonCode.fromValue(body.u8(0))
        if (body.size == 1) {
            Disconnect(reasonCode = reasonCode)
        } else {
            Disconnect(reasonCode = reasonCode, properties = decodePropertiesSection(body, 1).first)
        }
    }

// --- §3.15 AUTH ---

internal fun decodeAuth(body: ByteArray): Auth =
    // §3.15.2.1: Remaining length may be 0 for SUCCESS with no properties
    if (body.isEmpty()) {
        Auth()
    } else {
        val reasonCode = ReasonCode.fromValue(body.u8(0))
        if (body.size == 1) {
            Auth(reasonCode = reasonCode)
        } else {
            Auth(reasonCode = reasonCode, properties = decodePropertiesSection(body, 1).first)
        }
    }

/**
 * Map an MQTT 3.1.1 CONNACK return code (§3.2.2.3) to a [ReasonCode].
 *
 * The 3.1.1 return codes use different wire values than MQTT 5.0 reason codes,
 * so this is NOT a simple `ReasonCode.fromValue()` lookup.
 */
internal fun reasonCodeFromConnAckReturnCode(returnCode: Int): ReasonCode =
    V311_CONNACK_RETURN_CODES.getOrElse(returnCode) { ReasonCode.UNSPECIFIED_ERROR }
