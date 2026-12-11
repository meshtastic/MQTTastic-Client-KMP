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

/** Ill-formed UTF-8 is a Malformed Packet (§1.5.4), never a cue to try another packet layout. */
internal class IllFormedUtf8Exception(
    message: String,
    cause: Throwable,
) : IllegalArgumentException(message, cause)

/**
 * Wire format encoding/decoding helpers for MQTT 5.0 strings, binary data and string pairs (§1.5);
 * integers live in [WireIntegers].
 *
 * All multi-byte integers use big-endian byte order per the MQTT spec.
 */
internal object WireFormat {
    // --- UTF-8 String (§1.5.4): 2-byte big-endian length prefix + UTF-8 bytes ---

    fun encodeUtf8String(value: String): ByteArray {
        val utf8 = value.encodeToByteArray()
        requireValidMqttUtf8(value)
        require(utf8.size <= UINT16_MAX) { "UTF-8 string length ${utf8.size} exceeds max $UINT16_MAX" }
        return WireIntegers.encodeTwoByteInt(utf8.size) + utf8
    }

    /** @return Pair of (decoded string, total bytes consumed including length prefix). */
    fun decodeUtf8String(
        bytes: ByteArray,
        offset: Int,
    ): Pair<String, Int> {
        require(offset + TWO_BYTE_SIZE <= bytes.size) { "Not enough bytes for UTF-8 string length at offset $offset" }
        val length = WireIntegers.readUInt16(bytes, offset)
        val start = offset + TWO_BYTE_SIZE
        require(start + length <= bytes.size) {
            "Not enough bytes for UTF-8 string data: need $length at offset $start"
        }
        val str =
            try {
                bytes.decodeToString(start, start + length, throwOnInvalidSequence = true)
            } catch (e: CharacterCodingException) {
                throw IllFormedUtf8Exception("UTF-8 string is not well-formed UTF-8 (§1.5.4)", e)
            }
        requireValidMqttUtf8(str)
        return str to (TWO_BYTE_SIZE + length)
    }

    /**
     * Validate a string conforms to MQTT UTF-8 requirements (§1.5.4):
     * - Must not contain null character U+0000
     * - Must not contain unpaired surrogates U+D800..U+DFFF
     */
    private fun requireValidMqttUtf8(value: String) {
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            require(ch != '\u0000') {
                "UTF-8 string must not contain null character U+0000 (§1.5.4)"
            }
            if (ch.isHighSurrogate()) {
                val next = value.getOrNull(i + 1)
                require(next != null && next.isLowSurrogate()) {
                    "UTF-8 string must not contain unpaired surrogate U+${ch.code.toString(radix = 16).uppercase()} (§1.5.4)"
                }
                i += 2 // skip the valid pair
            } else {
                require(!ch.isLowSurrogate()) {
                    "UTF-8 string must not contain unpaired surrogate U+${ch.code.toString(radix = 16).uppercase()} (§1.5.4)"
                }
                i++
            }
        }
    }

    // --- Binary Data (§1.5.6): 2-byte big-endian length prefix + raw bytes ---

    fun encodeBinaryData(value: ByteArray): ByteArray {
        require(value.size <= UINT16_MAX) { "Binary data length ${value.size} exceeds max $UINT16_MAX" }
        return WireIntegers.encodeTwoByteInt(value.size) + value
    }

    /** @return Pair of (decoded bytes, total bytes consumed including length prefix). */
    fun decodeBinaryData(
        bytes: ByteArray,
        offset: Int,
    ): Pair<ByteArray, Int> {
        require(offset + TWO_BYTE_SIZE <= bytes.size) { "Not enough bytes for binary data length at offset $offset" }
        val length = WireIntegers.readUInt16(bytes, offset)
        val start = offset + TWO_BYTE_SIZE
        require(start + length <= bytes.size) {
            "Not enough bytes for binary data: need $length at offset $start"
        }
        return bytes.copyOfRange(start, start + length) to (TWO_BYTE_SIZE + length)
    }

    // --- UTF-8 String Pair (§1.5.7) ---

    fun encodeStringPair(
        key: String,
        value: String,
    ): ByteArray {
        val encodedKey = encodeUtf8String(key)
        val encodedValue = encodeUtf8String(value)
        return encodedKey + encodedValue
    }

    /** @return Triple of (key, value, total bytes consumed). */
    fun decodeStringPair(
        bytes: ByteArray,
        offset: Int,
    ): Triple<String, String, Int> {
        val (key, keyConsumed) = decodeUtf8String(bytes, offset)
        val (value, valueConsumed) = decodeUtf8String(bytes, offset + keyConsumed)
        return Triple(key, value, keyConsumed + valueConsumed)
    }
}
