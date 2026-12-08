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
package org.meshtastic.mqtt

import org.meshtastic.mqtt.packet.ConnAck
import org.meshtastic.mqtt.packet.Connect
import org.meshtastic.mqtt.packet.Disconnect
import org.meshtastic.mqtt.packet.MqttProperties
import org.meshtastic.mqtt.packet.PubAck
import org.meshtastic.mqtt.packet.PubComp
import org.meshtastic.mqtt.packet.PubRec
import org.meshtastic.mqtt.packet.PubRel
import org.meshtastic.mqtt.packet.Publish
import org.meshtastic.mqtt.packet.Subscribe
import org.meshtastic.mqtt.packet.Subscription
import org.meshtastic.mqtt.packet.decodePacket
import org.meshtastic.mqtt.packet.encode
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MqttEncoderDecoderEdgeCaseTest {
    private fun roundTrip(packet: org.meshtastic.mqtt.packet.MqttPacket): org.meshtastic.mqtt.packet.MqttPacket {
        val bytes = packet.encode()
        return decodePacket(bytes)
    }

    // ===== Edge case tests =====

    @Test
    fun truncatedPacketThrows() {
        // Just a fixed header byte with no remaining length
        assertFailsWith<IllegalArgumentException> {
            decodePacket(byteArrayOf())
        }
    }

    @Test
    fun wrongRemainingLengthThrows() {
        // PINGREQ with remaining length 5 but no body bytes
        val bytes = byteArrayOf(0xC0.toByte(), 0x05)
        assertFailsWith<IllegalArgumentException> {
            decodePacket(bytes)
        }
    }

    // Regression: malformed UTF-8 in a topic was replaced with U+FFFD and delivered; §1.5.4 makes it a Malformed Packet,
    // while a literal U+FFFD (EF BF BD) is well-formed.
    @Test
    fun publishTopicWithIllFormedUtf8IsRejectedButEncodedReplacementCharIsAccepted() {
        val illFormed = byteArrayOf(0x30, 0x04, 0x00, 0x01, 0xFF.toByte(), 0x00)
        assertFailsWith<IllegalArgumentException> { decodePacket(illFormed) }

        val replacementChar = byteArrayOf(0x30, 0x06, 0x00, 0x03, 0xEF.toByte(), 0xBF.toByte(), 0xBD.toByte(), 0x00)
        assertEquals("�", (decodePacket(replacementChar) as Publish).topicName)
    }

    @Test
    fun publishPropertyWithIllFormedUtf8IsRejectedNotReadAsPayload() {
        // Topic "t", properties length 4: Content Type (0x03) = 00 01 FF, then payload 41.
        val bytes = byteArrayOf(0x30, 0x09, 0x00, 0x01, 0x74, 0x04, 0x03, 0x00, 0x01, 0xFF.toByte(), 0x41)
        assertFailsWith<IllegalArgumentException> { decodePacket(bytes) }
    }

    @Test
    fun invalidFlagsThrows() {
        // CONNACK (type 2) with wrong flags (0x01 instead of 0x00)
        // Build: type=2, flags=1 → 0x21, remaining length=3, body=3 bytes
        val bytes = byteArrayOf(0x21, 0x03, 0x00, 0x00, 0x00)
        assertFailsWith<IllegalArgumentException> {
            decodePacket(bytes)
        }
    }

    @Test
    fun utf8MultiByteTopic() {
        val packet = Publish(topicName = "sensor/温度/data", payload = "日本語".encodeToByteArray())
        val decoded = roundTrip(packet) as Publish
        assertEquals(packet.topicName, decoded.topicName)
        assertContentEquals(packet.payload, decoded.payload)
    }

    @Test
    fun connectEmptyWillPayload() {
        val packet =
            Connect(
                clientId = "will-test",
                willTopic = "will/t",
                willPayload = byteArrayOf(),
            )
        val decoded = roundTrip(packet) as Connect
        assertEquals(packet.willTopic, decoded.willTopic)
        assertContentEquals(byteArrayOf(), decoded.willPayload)
    }

    @Test
    fun publishMaxPacketIdentifier() {
        val packet =
            Publish(
                qos = QoS.AT_LEAST_ONCE,
                topicName = "max-id",
                packetIdentifier = 65535,
            )
        val decoded = roundTrip(packet) as Publish
        assertEquals(65535, decoded.packetIdentifier)
    }

    @Test
    fun pubAckLikeRoundTripAllTypes() {
        // Verify all four PubAck-like types decode back correctly
        val types =
            listOf(
                PubAck(packetIdentifier = 1, reasonCode = ReasonCode.SUCCESS),
                PubRec(packetIdentifier = 2, reasonCode = ReasonCode.SUCCESS),
                PubRel(packetIdentifier = 3, reasonCode = ReasonCode.SUCCESS),
                PubComp(packetIdentifier = 4, reasonCode = ReasonCode.SUCCESS),
            )
        for (packet in types) {
            val decoded = roundTrip(packet)
            assertEquals(packet, decoded)
        }
    }

    @Test
    fun connectNoCleanStart() {
        val packet = Connect(cleanStart = false, clientId = "resuming")
        val decoded = roundTrip(packet) as Connect
        assertEquals(false, decoded.cleanStart)
    }

    @Test
    fun publishRetainOnly() {
        val packet = Publish(retain = true, topicName = "retained")
        val decoded = roundTrip(packet) as Publish
        assertTrue(decoded.retain)
        assertEquals(QoS.AT_MOST_ONCE, decoded.qos)
    }

    @Test
    fun subscriptionOptionsRoundTrip() {
        // All retain handling values
        for (rh in RetainHandling.entries) {
            val packet =
                Subscribe(
                    packetIdentifier = 1,
                    subscriptions =
                        listOf(
                            Subscription(
                                topicFilter = "test",
                                maxQos = QoS.EXACTLY_ONCE,
                                noLocal = true,
                                retainAsPublished = true,
                                retainHandling = rh,
                            ),
                        ),
                )
            val decoded = roundTrip(packet) as Subscribe
            assertEquals(rh, decoded.subscriptions[0].retainHandling)
        }
    }

    @Test
    fun emptyPropertiesVsNonEmpty() {
        // Packet with EMPTY properties
        val minimal = ConnAck()
        val minBytes = minimal.encode()
        val minDecoded = roundTrip(minimal) as ConnAck
        assertEquals(MqttProperties.EMPTY, minDecoded.properties)

        // Packet with non-empty properties
        val withProps = ConnAck(properties = MqttProperties(receiveMaximum = 100))
        val decoded = roundTrip(withProps) as ConnAck
        assertEquals(100, decoded.properties.receiveMaximum)
        assertTrue(minBytes.size < withProps.encode().size)
    }

    @Test
    fun disconnectSuccessShortForm() {
        // SUCCESS + EMPTY properties should produce 0-byte body
        val bytes = Disconnect().encode()
        assertEquals(2, bytes.size)
    }

    @Test
    fun disconnectNonSuccessReasonCodeOnly() {
        // Non-SUCCESS reason code with EMPTY properties
        val packet = Disconnect(reasonCode = ReasonCode.UNSPECIFIED_ERROR)
        val decoded = roundTrip(packet) as Disconnect
        assertEquals(ReasonCode.UNSPECIFIED_ERROR, decoded.reasonCode)
        assertEquals(MqttProperties.EMPTY, decoded.properties)
    }

    // ===== Reserved Bits Validation (§3.1.2.3, §3.2.2.1, §3.8.3.1) =====

    @Test
    fun connectFlagsBit0MustBeZero() {
        // Build a valid CONNECT, then corrupt bit 0 of the Connect Flags byte
        val validConnect = Connect(clientId = "test")
        val bytes = validConnect.encode().copyOf()
        // Connect Flags byte is at: fixed header (2 bytes) + protocol name (6) + protocol level (1) = offset 9
        val flagsOffset = 9
        bytes[flagsOffset] = (bytes[flagsOffset].toInt() or 0x01).toByte()
        assertFailsWith<IllegalArgumentException>("Bit 0 of Connect Flags") {
            decodePacket(bytes)
        }
    }

    @Test
    fun connackReservedBitsMustBeZero() {
        // Build a CONNACK with reserved bits set in the acknowledge flags byte
        // CONNACK fixed header: 0x20, remaining length, then ack flags, reason code, properties
        val bytes =
            byteArrayOf(
                0x20, // CONNACK type
                0x03, // remaining length: 3
                0x02, // acknowledge flags: bit 1 set (reserved - should be rejected)
                0x00, // reason code: SUCCESS
                0x00, // properties length: 0
            )
        assertFailsWith<IllegalArgumentException>("Reserved bits in Connect Acknowledge Flags") {
            decodePacket(bytes)
        }
    }

    @Test
    fun subscriptionOptionsReservedBitsMustBeZero() {
        // Build a SUBSCRIBE with reserved bits 6-7 set in subscription options
        val validSub =
            Subscribe(
                packetIdentifier = 1,
                subscriptions = listOf(Subscription(topicFilter = "test")),
            )
        val bytes = validSub.encode().copyOf()
        // The options byte is the last byte before properties end — find it
        // Set bits 6-7 on the last byte (the subscription options byte)
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() or 0xC0).toByte()
        assertFailsWith<IllegalArgumentException>("Reserved bits 6-7") {
            decodePacket(bytes)
        }
    }
}
