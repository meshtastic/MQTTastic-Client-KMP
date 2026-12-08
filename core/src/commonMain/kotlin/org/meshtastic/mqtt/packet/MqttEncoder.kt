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

/**
 * Encode any [MqttPacket] subclass into its complete MQTT wire format bytes.
 *
 * The result includes the fixed header (packet type + flags + remaining length VBI)
 * followed by the variable header and payload per the OASIS MQTT specification.
 *
 * @param version The MQTT protocol version to encode for. Determines whether properties,
 *   reason codes, and 5.0-only packets are included.
 */
internal fun MqttPacket.encode(version: MqttProtocolVersion = MqttProtocolVersion.V5_0): ByteArray {
    val (flags, variableHeaderAndPayload) =
        when (this) {
            is Connect -> encodeConnect(version)

            is ConnAck -> encodeConnAck(version)

            is Publish -> encodePublish(version)

            is PubAck -> encodePubAckLike(PacketType.PUBACK, packetIdentifier, reasonCode, properties, version)

            is PubRec -> encodePubAckLike(PacketType.PUBREC, packetIdentifier, reasonCode, properties, version)

            is PubRel -> encodePubAckLike(PacketType.PUBREL, packetIdentifier, reasonCode, properties, version)

            is PubComp -> encodePubAckLike(PacketType.PUBCOMP, packetIdentifier, reasonCode, properties, version)

            is Subscribe -> encodeSubscribe(version)

            is SubAck -> encodeSubAck(version)

            is Unsubscribe -> encodeUnsubscribe(version)

            is UnsubAck -> encodeUnsubAck(version)

            PingReq -> encodePing(PacketType.PINGREQ)

            PingResp -> encodePing(PacketType.PINGRESP)

            is Disconnect -> encodeDisconnect(version)

            is Auth -> encodeAuth(version)
        }

    val fixedHeaderByte = (packetType.value shl NIBBLE_BITS) or flags
    val remainingLength = VariableByteInt.encode(variableHeaderAndPayload.size)
    return byteArrayOf(fixedHeaderByte.toByte()) + remainingLength + variableHeaderAndPayload
}

// --- §3.3 PUBLISH ---

private fun Publish.encodePublish(version: MqttProtocolVersion): Pair<Int, ByteArray> {
    val flags =
        (if (dup) PUBLISH_FLAG_DUP else 0) or
            (qos.value shl PUBLISH_QOS_SHIFT) or
            (if (retain) 0b0001 else 0)

    val parts = mutableListOf<ByteArray>()
    parts += WireFormat.encodeUtf8String(topicName)
    if (qos != QoS.AT_MOST_ONCE) {
        parts += WireIntegers.encodeTwoByteInt(packetIdentifier!!)
    }
    if (version.supportsProperties) {
        parts += properties.encode()
    }
    parts += payload

    return flags to joinByteArrays(parts)
}

// --- §3.4-3.7 PUBACK, PUBREC, PUBREL, PUBCOMP ---

private fun encodePubAckLike(
    type: PacketType,
    packetId: Int,
    rc: ReasonCode,
    props: MqttProperties,
    version: MqttProtocolVersion,
): Pair<Int, ByteArray> {
    val flags = type.requiredFlags ?: 0

    // MQTT 3.1.1 has only the packet ID (§3.4); v5 short form is SUCCESS with no properties
    val shortForm = !version.supportsProperties || (rc == ReasonCode.SUCCESS && props == MqttProperties.EMPTY)
    val body =
        if (shortForm) {
            WireIntegers.encodeTwoByteInt(packetId)
        } else {
            val parts = mutableListOf<ByteArray>()
            parts += WireIntegers.encodeTwoByteInt(packetId)
            parts += byteArrayOf(rc.value.toByte())
            if (props != MqttProperties.EMPTY) {
                parts += props.encode()
            }
            joinByteArrays(parts)
        }
    return flags to body
}

// --- §3.8 SUBSCRIBE ---

private fun Subscribe.encodeSubscribe(version: MqttProtocolVersion): Pair<Int, ByteArray> {
    val parts = mutableListOf<ByteArray>()
    parts += WireIntegers.encodeTwoByteInt(packetIdentifier)
    if (version.supportsProperties) {
        parts += properties.encode()
    }

    for (sub in subscriptions) {
        parts += WireFormat.encodeUtf8String(sub.topicFilter)
        if (version.supportsProperties) {
            val options =
                (sub.retainHandling.value shl SUB_RETAIN_HANDLING_SHIFT) or
                    (if (sub.retainAsPublished) SUB_FLAG_RETAIN_AS_PUBLISHED else 0) or
                    (if (sub.noLocal) SUB_FLAG_NO_LOCAL else 0) or
                    sub.maxQos.value
            parts += byteArrayOf(options.toByte())
        } else {
            // MQTT 3.1.1: subscription options byte contains only QoS (§3.8.3.1)
            parts += byteArrayOf(sub.maxQos.value.toByte())
        }
    }

    return 0b0010 to joinByteArrays(parts)
}

// --- §3.9 SUBACK ---

private fun SubAck.encodeSubAck(version: MqttProtocolVersion): Pair<Int, ByteArray> {
    val parts = mutableListOf<ByteArray>()
    parts += WireIntegers.encodeTwoByteInt(packetIdentifier)
    if (version.supportsProperties) {
        parts += properties.encode()
    }
    if (version.supportsProperties) {
        parts += ByteArray(reasonCodes.size) { reasonCodes[it].value.toByte() }
    } else {
        // MQTT 3.1.1 SUBACK return codes: 0x00, 0x01, 0x02 (granted QoS), 0x80 (failure)
        parts += ByteArray(reasonCodes.size) { subAckReturnCodeFromReasonCode(reasonCodes[it]).toByte() }
    }
    return 0b0000 to joinByteArrays(parts)
}

// --- §3.10 UNSUBSCRIBE ---

private fun Unsubscribe.encodeUnsubscribe(version: MqttProtocolVersion): Pair<Int, ByteArray> {
    val parts = mutableListOf<ByteArray>()
    parts += WireIntegers.encodeTwoByteInt(packetIdentifier)
    if (version.supportsProperties) {
        parts += properties.encode()
    }
    for (filter in topicFilters) {
        parts += WireFormat.encodeUtf8String(filter)
    }
    return 0b0010 to joinByteArrays(parts)
}

// --- §3.11 UNSUBACK ---

private fun UnsubAck.encodeUnsubAck(version: MqttProtocolVersion): Pair<Int, ByteArray> {
    val parts = mutableListOf<ByteArray>()
    parts += WireIntegers.encodeTwoByteInt(packetIdentifier)
    if (version.supportsProperties) {
        parts += properties.encode()
        parts += ByteArray(reasonCodes.size) { reasonCodes[it].value.toByte() }
    }
    // MQTT 3.1.1: UNSUBACK has no payload beyond packet identifier (§3.11)
    return 0b0000 to joinByteArrays(parts)
}

// --- §3.12-3.13 PINGREQ, PINGRESP ---

private fun encodePing(type: PacketType): Pair<Int, ByteArray> {
    val flags = type.requiredFlags ?: 0
    return flags to byteArrayOf()
}

// --- Utility ---

internal fun joinByteArrays(parts: List<ByteArray>): ByteArray {
    val totalSize = parts.sumOf { it.size }
    val result = ByteArray(totalSize)
    var pos = 0
    for (part in parts) {
        part.copyInto(result, pos)
        pos += part.size
    }
    return result
}

/** Map a [ReasonCode] to an MQTT 3.1.1 SUBACK return code byte (§3.9.3). */
internal fun subAckReturnCodeFromReasonCode(rc: ReasonCode): Int =
    when (rc) {
        ReasonCode.SUCCESS -> 0x00
        ReasonCode.GRANTED_QOS_1 -> 0x01
        ReasonCode.GRANTED_QOS_2 -> 0x02
        else -> V311_SUBACK_FAILURE
    }
