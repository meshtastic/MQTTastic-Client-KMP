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

import org.meshtastic.mqtt.ReasonCode

private const val HEX_DIGITS = "0123456789abcdef"
private const val HEX_DUMP_LIMIT = 64

/** Sequential reader over a packet body; each call consumes what it decodes. */
internal class BodyReader(
    private val body: ByteArray,
    var pos: Int = 0,
) {
    fun hasRemaining(): Boolean = pos < body.size

    fun byte(): Int = body[pos++].toInt() and BYTE_MASK

    fun twoByteInt(): Int = WireIntegers.decodeTwoByteInt(body, pos).also { pos += TWO_BYTE_SIZE }

    fun utf8String(): String = WireFormat.decodeUtf8String(body, pos).also { pos += it.second }.first

    fun binaryData(): ByteArray = WireFormat.decodeBinaryData(body, pos).also { pos += it.second }.first

    fun properties(): MqttProperties = decodePropertiesSection(body, pos).also { pos += it.second }.first

    /** Properties if the bytes form a valid section, else empty and nothing consumed. */
    fun propertiesOrEmpty(): MqttProperties =
        tryDecodePropertiesSection(body, pos)?.also { pos += it.second }?.first ?: MqttProperties.EMPTY

    fun rest(): ByteArray = body.copyOfRange(pos, body.size)
}

internal fun ByteArray.u8(index: Int): Int = this[index].toInt() and BYTE_MASK

/**
 * Decode a properties section: VBI property-length followed by property bytes.
 * @return Pair of (decoded properties, total bytes consumed including length VBI).
 */
internal fun decodePropertiesSection(
    bytes: ByteArray,
    offset: Int,
): Pair<MqttProperties, Int> {
    require(offset < bytes.size) {
        "Properties section offset $offset is beyond body (${bytes.size} bytes). " +
            "Hex: ${bytes.hexDump()}"
    }
    val lengthResult = VariableByteInt.decode(bytes, offset)
    val propsLength = lengthResult.value
    require(offset + lengthResult.bytesConsumed + propsLength <= bytes.size) {
        "Properties section overflows body: offset=$offset, " +
            "vbiLen=${lengthResult.bytesConsumed}, propsLen=$propsLength, " +
            "bodySize=${bytes.size}. Hex: ${bytes.hexDump()}"
    }
    val props = decodeProperties(bytes, offset + lengthResult.bytesConsumed, propsLength)
    return props to (lengthResult.bytesConsumed + propsLength)
}

/**
 * Try to decode a properties section. Returns null if the bytes don't form a valid
 * properties section — this handles brokers that accept a v5 CONNECT but respond with
 * 3.1.1-style packets (no properties section in SUBACK/UNSUBACK/etc.).
 */
internal fun tryDecodePropertiesSection(
    bytes: ByteArray,
    offset: Int,
): Pair<MqttProperties, Int>? =
    try {
        decodePropertiesSection(bytes, offset)
    } catch (e: IllFormedUtf8Exception) {
        throw e
    } catch (_: IllegalArgumentException) {
        null
    }

internal fun ByteArray.hexDump(): String {
    fun Byte.hex(): String {
        val i = toInt() and BYTE_MASK
        return "${HEX_DIGITS[i ushr NIBBLE_BITS]}${HEX_DIGITS[i and NIBBLE_MASK]}"
    }
    return if (size <= HEX_DUMP_LIMIT) {
        joinToString("") { it.hex() }
    } else {
        take(HEX_DUMP_LIMIT).joinToString("") { it.hex() } + "...($size total)"
    }
}

/**
 * Map an MQTT 3.1.1 SUBACK return code (§3.9.3) to a [ReasonCode].
 *
 * 3.1.1 values: 0x00=Maximum QoS 0, 0x01=Maximum QoS 1, 0x02=Maximum QoS 2, 0x80=Failure.
 */
internal fun reasonCodeFromSubAckReturnCode(returnCode: Int): ReasonCode =
    when (returnCode) {
        0x00 -> ReasonCode.SUCCESS
        0x01 -> ReasonCode.GRANTED_QOS_1
        0x02 -> ReasonCode.GRANTED_QOS_2
        V311_SUBACK_FAILURE -> ReasonCode.UNSPECIFIED_ERROR
        else -> ReasonCode.UNSPECIFIED_ERROR
    }
