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

// Primitive widths and limits from MQTT 5.0 §1.5.

internal const val BYTE_MASK: Int = 0xFF
internal const val BITS_PER_BYTE: Int = 8

/** Largest Two Byte Integer (§1.5.2). */
internal const val UINT16_MAX: Int = 65_535

/** Largest Four Byte Integer (§1.5.3). */
internal const val UINT32_MAX: Long = 4_294_967_295L

/** Bytes in a Two Byte Integer or a length prefix (§1.5.2, §1.5.4). */
internal const val TWO_BYTE_SIZE: Int = 2

/** Bytes in a Four Byte Integer (§1.5.3). */
internal const val FOUR_BYTE_SIZE: Int = 4

// Variable Byte Integer (§1.5.5): 7 data bits per byte plus a continuation bit, at most 4 bytes.
internal const val VBI_MAX_BYTES: Int = 4
internal const val VBI_DATA_MASK: Int = 0x7F
internal const val VBI_CONTINUATION_BIT: Int = 0x80
internal const val VBI_DATA_BITS: Int = 7
internal const val VBI_MULTIPLIER_STEP: Int = 128

/** Success is below 0x80 and every failure reason code is at or above it (§2.4). */
internal const val REASON_CODE_FAILURE_THRESHOLD: Int = 0x80

// Fixed header byte 1 (§2.1.1): packet type in the high nibble, flags in the low nibble.
internal const val NIBBLE_BITS: Int = 4
internal const val NIBBLE_MASK: Int = 0x0F

// CONNECT flags byte (§3.1.2.3).
internal const val CONNECT_FLAG_WILL: Int = 0x04
internal const val CONNECT_WILL_QOS_SHIFT: Int = 3
internal const val CONNECT_WILL_QOS_MASK: Int = 0x03
internal const val CONNECT_FLAG_WILL_RETAIN: Int = 0x20
internal const val CONNECT_FLAG_PASSWORD: Int = 0x40
internal const val CONNECT_FLAG_USERNAME: Int = 0x80
internal const val CONNECT_FLAG_RESERVED_MASK: Int = 0x01

// PUBLISH fixed header flags (§3.3.1).
internal const val PUBLISH_FLAG_DUP: Int = 0x08
internal const val PUBLISH_QOS_SHIFT: Int = 1
internal const val PUBLISH_QOS_MASK: Int = 0x03

// SUBSCRIBE options byte (§3.8.3.1); MQTT 3.1.1 carries only the QoS bits.
internal const val SUB_QOS_MASK: Int = 0x03
internal const val SUB_FLAG_NO_LOCAL: Int = 0x04
internal const val SUB_FLAG_RETAIN_AS_PUBLISHED: Int = 0x08
internal const val SUB_RETAIN_HANDLING_SHIFT: Int = 4
internal const val SUB_RETAIN_HANDLING_MASK: Int = 0x03
internal const val SUB_V5_RESERVED_MASK: Int = 0xC0
internal const val SUB_V311_RESERVED_MASK: Int = 0xFC

// Protocol levels in the CONNECT variable header (§3.1.2.2).
internal const val PROTOCOL_LEVEL_V3_1_1: Int = 4
internal const val PROTOCOL_LEVEL_V5_0: Int = 5

// MQTT 3.1.1 CONNACK return codes (3.1.1 §3.2.2.3).
internal const val V311_CONNACK_SERVER_UNAVAILABLE: Int = 3
internal const val V311_CONNACK_BAD_CREDENTIALS: Int = 4
internal const val V311_CONNACK_NOT_AUTHORIZED: Int = 5
internal const val V311_SUBACK_FAILURE: Int = 0x80

internal const val HEX_RADIX: Int = 16
internal const val CONNECT_FLAG_CLEAN_START: Int = 0x02

/** Bits 7-1 of the CONNACK acknowledge flags are reserved (§3.2.2.1). */
internal const val CONNACK_RESERVED_MASK: Int = 0xFE
