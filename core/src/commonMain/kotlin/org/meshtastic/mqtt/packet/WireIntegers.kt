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

/** Big-endian Two Byte (§1.5.2) and Four Byte (§1.5.3) Integer codecs. */
internal object WireIntegers {
    fun encodeTwoByteInt(value: Int): ByteArray {
        require(value in 0..UINT16_MAX) { "Two Byte Integer $value out of range 0..$UINT16_MAX" }
        return byteArrayOf(
            (value shr BITS_PER_BYTE).toByte(),
            (value and BYTE_MASK).toByte(),
        )
    }

    fun decodeTwoByteInt(
        bytes: ByteArray,
        offset: Int,
    ): Int {
        require(offset + TWO_BYTE_SIZE <= bytes.size) { "Not enough bytes for Two Byte Integer at offset $offset" }
        return readUInt16(bytes, offset)
    }

    fun encodeFourByteInt(value: Long): ByteArray {
        require(value in 0..UINT32_MAX) { "Four Byte Integer $value out of range 0..$UINT32_MAX" }
        return ByteArray(FOUR_BYTE_SIZE) { i ->
            (value shr (BITS_PER_BYTE * (FOUR_BYTE_SIZE - 1 - i)) and BYTE_MASK.toLong()).toByte()
        }
    }

    fun decodeFourByteInt(
        bytes: ByteArray,
        offset: Int,
    ): Long {
        require(offset + FOUR_BYTE_SIZE <= bytes.size) { "Not enough bytes for Four Byte Integer at offset $offset" }
        var result = 0L
        repeat(FOUR_BYTE_SIZE) { i ->
            result = (result shl BITS_PER_BYTE) or (bytes[offset + i].toInt() and BYTE_MASK).toLong()
        }
        return result
    }

    /** Reads an unchecked big-endian UInt16; callers have already bounds-checked [offset]. */
    fun readUInt16(
        bytes: ByteArray,
        offset: Int,
    ): Int = ((bytes[offset].toInt() and BYTE_MASK) shl BITS_PER_BYTE) or (bytes[offset + 1].toInt() and BYTE_MASK)
}
