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
import org.meshtastic.mqtt.RetainHandling

/**
 * Decode a complete MQTT packet (including fixed header) into the appropriate [MqttPacket] subclass.
 *
 * @param bytes The complete packet bytes starting with the fixed header.
 * @param version The MQTT protocol version to decode as. Determines whether properties
 *   and reason codes are expected in the packet body.
 * @throws IllegalArgumentException if the packet is malformed or unrecognized.
 */
internal fun decodePacket(
    bytes: ByteArray,
    version: MqttProtocolVersion = MqttProtocolVersion.V5_0,
): MqttPacket {
    require(bytes.isNotEmpty()) { "Packet bytes must not be empty" }

    val firstByte = bytes.u8(0)
    val typeValue = firstByte ushr NIBBLE_BITS
    val flags = firstByte and NIBBLE_MASK

    val type = PacketType.fromValue(typeValue)

    // MQTT 3.1.1 does not have AUTH packets
    require(version.supportsProperties || type != PacketType.AUTH) {
        "AUTH packets are not valid in MQTT 3.1.1"
    }

    // Validate flags (PUBLISH has variable flags)
    type.requiredFlags?.let { required ->
        require(flags == required) {
            "Invalid flags for ${type.name}: expected 0x${required.toString(radix = 16)}, got 0x${flags.toString(radix = 16)}"
        }
    }

    val vbiResult = VariableByteInt.decode(bytes, 1)
    val remainingLength = vbiResult.value
    val headerSize = 1 + vbiResult.bytesConsumed

    require(bytes.size >= headerSize + remainingLength) {
        "Packet too short: expected ${headerSize + remainingLength} bytes, got ${bytes.size}"
    }

    val body = bytes.copyOfRange(headerSize, headerSize + remainingLength)

    return when (type) {
        PacketType.CONNECT -> decodeConnect(body, version)
        PacketType.CONNACK -> decodeConnAck(body, version)
        PacketType.PUBLISH -> decodePublish(body, flags, version)
        PacketType.PUBACK -> decodePubAckLike(body, version, ::PubAck)
        PacketType.PUBREC -> decodePubAckLike(body, version, ::PubRec)
        PacketType.PUBREL -> decodePubAckLike(body, version, ::PubRel)
        PacketType.PUBCOMP -> decodePubAckLike(body, version, ::PubComp)
        PacketType.SUBSCRIBE -> decodeSubscribe(body, version)
        PacketType.SUBACK -> decodeSubAck(body, version)
        PacketType.UNSUBSCRIBE -> decodeUnsubscribe(body, version)
        PacketType.UNSUBACK -> decodeUnsubAck(body, version)
        PacketType.PINGREQ -> PingReq
        PacketType.PINGRESP -> PingResp
        PacketType.DISCONNECT -> decodeDisconnect(body, version)
        PacketType.AUTH -> decodeAuth(body)
    }
}

// --- §3.3 PUBLISH ---

private fun decodePublish(
    body: ByteArray,
    flags: Int,
    version: MqttProtocolVersion,
): Publish {
    val dup = (flags and PUBLISH_FLAG_DUP) != 0
    val qos = QoS.fromValue((flags shr PUBLISH_QOS_SHIFT) and PUBLISH_QOS_MASK)
    val retain = (flags and 0x01) != 0

    val reader = BodyReader(body)
    val topicName = reader.utf8String()
    val packetIdentifier = if (qos != QoS.AT_MOST_ONCE) reader.twoByteInt() else null

    // Some brokers accept a v5 CONNECT but relay messages from 3.1.1 clients
    // without a properties section. Try v5 decode; fall back to treating
    // remaining bytes as raw payload (3.1.1 style).
    val properties = if (version.supportsProperties) reader.propertiesOrEmpty() else MqttProperties.EMPTY

    return Publish(
        dup = dup,
        qos = qos,
        retain = retain,
        topicName = topicName,
        packetIdentifier = packetIdentifier,
        payload = reader.rest(),
        properties = properties,
    )
}

// --- §3.4-3.7 PUBACK, PUBREC, PUBREL, PUBCOMP ---

private fun <T : MqttPacket> decodePubAckLike(
    body: ByteArray,
    version: MqttProtocolVersion,
    factory: (Int, ReasonCode, MqttProperties) -> T,
): T {
    require(body.size >= TWO_BYTE_SIZE) { "Packet body too short for packet identifier" }
    val packetId = WireIntegers.decodeTwoByteInt(body, 0)
    val reasonCodeOffset = TWO_BYTE_SIZE
    val propertiesOffset = reasonCodeOffset + 1

    // MQTT 3.1.1 has only the packet identifier; v5 short form (remaining length 2) is SUCCESS with no properties
    return if (!version.supportsProperties || body.size == reasonCodeOffset) {
        factory(packetId, ReasonCode.SUCCESS, MqttProperties.EMPTY)
    } else {
        val reasonCode = ReasonCode.fromValue(body.u8(reasonCodeOffset))
        // Remaining length 3 is a reason code but no properties
        val properties =
            if (body.size == propertiesOffset) {
                MqttProperties.EMPTY
            } else {
                tryDecodePropertiesSection(body, propertiesOffset)?.first ?: MqttProperties.EMPTY
            }
        factory(packetId, reasonCode, properties)
    }
}

// --- §3.8 SUBSCRIBE ---

private fun decodeSubscribe(
    body: ByteArray,
    version: MqttProtocolVersion,
): Subscribe {
    val reader = BodyReader(body)
    val packetId = reader.twoByteInt()
    val properties = if (version.supportsProperties) reader.properties() else MqttProperties.EMPTY

    val subscriptions = mutableListOf<Subscription>()
    while (reader.hasRemaining()) {
        val topicFilter = reader.utf8String()
        subscriptions += decodeSubscription(topicFilter, reader.byte(), version)
    }

    return Subscribe(
        packetIdentifier = packetId,
        subscriptions = subscriptions,
        properties = properties,
    )
}

private fun decodeSubscription(
    topicFilter: String,
    options: Int,
    version: MqttProtocolVersion,
): Subscription =
    if (version.supportsProperties) {
        // Subscription Options bits 6-7 are reserved and MUST be 0 (§3.8.3.1)
        require((options and SUB_V5_RESERVED_MASK) == 0) {
            "Reserved bits 6-7 in Subscription Options must be 0 (§3.8.3.1)"
        }
        Subscription(
            topicFilter = topicFilter,
            maxQos = QoS.fromValue(options and SUB_QOS_MASK),
            noLocal = (options and SUB_FLAG_NO_LOCAL) != 0,
            retainAsPublished = (options and SUB_FLAG_RETAIN_AS_PUBLISHED) != 0,
            retainHandling = RetainHandling.fromValue((options shr SUB_RETAIN_HANDLING_SHIFT) and SUB_RETAIN_HANDLING_MASK),
        )
    } else {
        // MQTT 3.1.1: options byte is just QoS (bits 0-1), bits 2-7 reserved as 0 (§3.8.3.1)
        require((options and SUB_V311_RESERVED_MASK) == 0) {
            "Reserved bits 2-7 in MQTT 3.1.1 subscription options must be 0 (§3.8.3.1)"
        }
        Subscription(
            topicFilter = topicFilter,
            maxQos = QoS.fromValue(options and SUB_QOS_MASK),
        )
    }

// --- §3.9 SUBACK ---

private fun decodeSubAck(
    body: ByteArray,
    version: MqttProtocolVersion,
): SubAck {
    val reader = BodyReader(body)
    val packetId = reader.twoByteInt()

    // Some brokers accept a v5 CONNECT but respond with 3.1.1-style SUBACKs
    // (no properties section). Detect this by trying v5 decode first; if properties
    // parsing fails, fall back to treating remaining bytes as bare return codes.
    val properties = if (version.supportsProperties) reader.propertiesOrEmpty() else MqttProperties.EMPTY

    val reasonCodes = mutableListOf<ReasonCode>()
    while (reader.hasRemaining()) {
        val codeByte = reader.byte()
        reasonCodes +=
            if (version.supportsProperties) {
                ReasonCode.fromValue(codeByte)
            } else {
                // MQTT 3.1.1 SUBACK return codes: 0x00=QoS0, 0x01=QoS1, 0x02=QoS2, 0x80=Failure
                reasonCodeFromSubAckReturnCode(codeByte)
            }
    }

    require(reasonCodes.isNotEmpty()) {
        "SUBACK must contain at least one reason code (§3.9.3)"
    }

    return SubAck(
        packetIdentifier = packetId,
        reasonCodes = reasonCodes,
        properties = properties,
    )
}

// --- §3.10 UNSUBSCRIBE ---

private fun decodeUnsubscribe(
    body: ByteArray,
    version: MqttProtocolVersion,
): Unsubscribe {
    val reader = BodyReader(body)
    val packetId = reader.twoByteInt()
    val properties = if (version.supportsProperties) reader.properties() else MqttProperties.EMPTY

    val topicFilters = mutableListOf<String>()
    while (reader.hasRemaining()) {
        topicFilters += reader.utf8String()
    }

    return Unsubscribe(
        packetIdentifier = packetId,
        topicFilters = topicFilters,
        properties = properties,
    )
}

// --- §3.11 UNSUBACK ---

private fun decodeUnsubAck(
    body: ByteArray,
    version: MqttProtocolVersion,
): UnsubAck {
    val reader = BodyReader(body)
    val packetId = reader.twoByteInt()

    // MQTT 3.1.1: UNSUBACK has no payload beyond packet identifier (§3.11). Synthesize a
    // single SUCCESS; callers that need per-topic status track the original UNSUBSCRIBE.
    if (!version.supportsProperties) {
        return UnsubAck(
            packetIdentifier = packetId,
            reasonCodes = listOf(ReasonCode.SUCCESS),
        )
    }

    // Some brokers accept a v5 CONNECT but respond with 3.1.1-style packets.
    // Try v5 properties decode; fall back to bare reason codes on failure.
    val properties = reader.propertiesOrEmpty()

    val reasonCodes = mutableListOf<ReasonCode>()
    while (reader.hasRemaining()) {
        reasonCodes += ReasonCode.fromValue(reader.byte())
    }

    require(reasonCodes.isNotEmpty()) {
        "UNSUBACK must contain at least one reason code (§3.11.3)"
    }

    return UnsubAck(
        packetIdentifier = packetId,
        reasonCodes = reasonCodes,
        properties = properties,
    )
}
