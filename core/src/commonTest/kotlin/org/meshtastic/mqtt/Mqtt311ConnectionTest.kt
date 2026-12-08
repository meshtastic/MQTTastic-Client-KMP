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

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.io.bytestring.ByteString
import org.meshtastic.mqtt.packet.ConnAck
import org.meshtastic.mqtt.packet.Connect
import org.meshtastic.mqtt.packet.PubAck
import org.meshtastic.mqtt.packet.Publish
import org.meshtastic.mqtt.packet.SubAck
import org.meshtastic.mqtt.packet.Subscription
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class Mqtt311ConnectionTest {
    private val endpoint = MqttEndpoint.Tcp("localhost", 1883)

    private fun v311Config(
        keepAliveSeconds: Int = 0,
        cleanStart: Boolean = true,
        clientId: String = "test-client",
    ): MqttConfig =
        MqttConfig(
            protocolVersion = MqttProtocolVersion.V3_1_1,
            clientId = clientId,
            keepAliveSeconds = keepAliveSeconds,
            cleanStart = cleanStart,
        )

    // ===== Config validation for 3.1.1 =====

    @Test
    fun configRejectsSessionExpiryForV311() {
        assertFailsWith<IllegalArgumentException> {
            MqttConfig(
                protocolVersion = MqttProtocolVersion.V3_1_1,
                clientId = "test",
                sessionExpiryInterval = 60L,
            )
        }
    }

    @Test
    fun configRejectsAuthForV311() {
        assertFailsWith<IllegalArgumentException> {
            MqttConfig(
                protocolVersion = MqttProtocolVersion.V3_1_1,
                clientId = "test",
                authenticationMethod = "SCRAM-SHA-256",
            )
        }
    }

    @Test
    fun configRejectsPasswordWithoutUsernameForV311() {
        assertFailsWith<IllegalArgumentException> {
            MqttConfig(
                protocolVersion = MqttProtocolVersion.V3_1_1,
                clientId = "test",
                password = kotlinx.io.bytestring.ByteString("secret".encodeToByteArray()),
            )
        }
    }

    @Test
    fun configAllowsPasswordWithUsernameForV311() {
        val config =
            MqttConfig(
                protocolVersion = MqttProtocolVersion.V3_1_1,
                clientId = "test",
                username = "user",
                password = kotlinx.io.bytestring.ByteString("secret".encodeToByteArray()),
            )
        assertEquals(MqttProtocolVersion.V3_1_1, config.protocolVersion)
    }

    // ===== Connection-level tests =====

    @Test
    fun connectV311Success() =
        runTest {
            val transport = FakeTransport(MqttProtocolVersion.V3_1_1)
            val config = v311Config()
            val connection = MqttConnection(transport, config, this)

            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))

            val connAck = connection.connect(endpoint)
            assertEquals(ReasonCode.SUCCESS, connAck.reasonCode)

            // Verify the sent CONNECT packet has protocolLevel 4
            val sentConnect = transport.decodeSentPackets().first() as Connect
            assertEquals(4, sentConnect.protocolLevel)
            assertEquals("MQTT", sentConnect.protocolName)

            connection.disconnect()
        }

    @Test
    fun connectV311Rejected() =
        runTest {
            val transport = FakeTransport(MqttProtocolVersion.V3_1_1)
            val config = v311Config()
            val connection = MqttConnection(transport, config, this)

            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.NOT_AUTHORIZED))

            assertFailsWith<MqttConnectionException> {
                connection.connect(endpoint)
            }
        }

    @Test
    fun publishQos1V311Connection() =
        runTest {
            val transport = FakeTransport(MqttProtocolVersion.V3_1_1)
            val config = v311Config()
            val connection = MqttConnection(transport, config, this)

            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
            connection.connect(endpoint)

            // Enqueue PUBACK for the publish
            transport.enqueuePacket(PubAck(packetIdentifier = 1))

            val reasonCode =
                connection.publish(
                    MqttMessage(
                        topic = "test/topic",
                        payload = kotlinx.io.bytestring.ByteString(byteArrayOf(1, 2, 3)),
                        qos = QoS.AT_LEAST_ONCE,
                    ),
                )
            assertEquals(ReasonCode.SUCCESS, reasonCode)

            connection.disconnect()
        }

    @Test
    fun subscribeV311Connection() =
        runTest {
            val transport = FakeTransport(MqttProtocolVersion.V3_1_1)
            val config = v311Config()
            val connection = MqttConnection(transport, config, this)

            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
            connection.connect(endpoint)

            transport.enqueuePacket(SubAck(packetIdentifier = 1, reasonCodes = listOf(ReasonCode.SUCCESS)))

            val subAck =
                connection.subscribe(
                    listOf(Subscription("test/#", QoS.AT_LEAST_ONCE)),
                )
            assertEquals(1, subAck.reasonCodes.size)
            assertEquals(ReasonCode.SUCCESS, subAck.reasonCodes[0])

            connection.disconnect()
        }

    @Test
    fun subscribeV311RejectsNoLocal() =
        runTest {
            val transport = FakeTransport(MqttProtocolVersion.V3_1_1)
            val config = v311Config()
            val connection = MqttConnection(transport, config, this)

            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
            connection.connect(endpoint)

            assertFailsWith<IllegalArgumentException> {
                connection.subscribe(
                    listOf(Subscription("test/#", QoS.AT_LEAST_ONCE, noLocal = true)),
                )
            }

            connection.disconnect()
        }

    @Test
    fun subscribeV311RejectsRetainAsPublished() =
        runTest {
            val transport = FakeTransport(MqttProtocolVersion.V3_1_1)
            val config = v311Config()
            val connection = MqttConnection(transport, config, this)

            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
            connection.connect(endpoint)

            assertFailsWith<IllegalArgumentException> {
                connection.subscribe(
                    listOf(Subscription("test/#", QoS.AT_LEAST_ONCE, retainAsPublished = true)),
                )
            }

            connection.disconnect()
        }

    @Test
    fun subscribeV311RejectsRetainHandling() =
        runTest {
            val transport = FakeTransport(MqttProtocolVersion.V3_1_1)
            val config = v311Config()
            val connection = MqttConnection(transport, config, this)

            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
            connection.connect(endpoint)

            assertFailsWith<IllegalArgumentException> {
                connection.subscribe(
                    listOf(
                        Subscription(
                            "test/#",
                            QoS.AT_LEAST_ONCE,
                            retainHandling = RetainHandling.DO_NOT_SEND,
                        ),
                    ),
                )
            }

            connection.disconnect()
        }

    @Test
    fun disconnectV311SendsNoBodyPacket() =
        runTest {
            val transport = FakeTransport(MqttProtocolVersion.V3_1_1)
            val config = v311Config()
            val connection = MqttConnection(transport, config, this)

            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
            connection.connect(endpoint)
            connection.disconnect()

            // Find the DISCONNECT among sent packets (last packet before close)
            val sentBytes = transport.sentPackets.last()
            // MQTT 3.1.1 DISCONNECT is exactly 0xE0 0x00
            assertEquals(2, sentBytes.size)
            assertEquals(0xE0.toByte(), sentBytes[0])
            assertEquals(0x00.toByte(), sentBytes[1])
        }

    @Test
    fun receivePublishV311() =
        runTest {
            val transport = FakeTransport(MqttProtocolVersion.V3_1_1)
            val config = v311Config()
            val connection = MqttConnection(transport, config, this)

            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
            connection.connect(endpoint)

            val incomingJob =
                launch {
                    val msg = withTimeout(1000) { connection.incomingMessages.first() }
                    assertEquals("test/topic", msg.topic)
                    assertContentEquals(byteArrayOf(0x42), msg.payload.toByteArray())
                    assertEquals(QoS.AT_MOST_ONCE, msg.qos)
                }

            transport.enqueuePacket(
                Publish(
                    topicName = "test/topic",
                    payload = byteArrayOf(0x42),
                    qos = QoS.AT_MOST_ONCE,
                ),
            )

            advanceUntilIdle()
            incomingJob.join()

            connection.disconnect()
        }

    @Test
    fun protocolVersionEnum() {
        assertEquals(4, MqttProtocolVersion.V3_1_1.protocolLevel)
        assertEquals(5, MqttProtocolVersion.V5_0.protocolLevel)
        assertTrue(!MqttProtocolVersion.V3_1_1.supportsProperties)
        assertTrue(MqttProtocolVersion.V5_0.supportsProperties)
        assertEquals(MqttProtocolVersion.V3_1_1, MqttProtocolVersion.fromProtocolLevel(4))
        assertEquals(MqttProtocolVersion.V5_0, MqttProtocolVersion.fromProtocolLevel(5))
        assertFailsWith<IllegalArgumentException> { MqttProtocolVersion.fromProtocolLevel(3) }
    }
}
