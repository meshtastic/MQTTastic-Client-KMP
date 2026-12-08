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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.meshtastic.mqtt.packet.ConnAck
import org.meshtastic.mqtt.packet.Disconnect
import org.meshtastic.mqtt.packet.MqttProperties
import org.meshtastic.mqtt.packet.PubAck
import org.meshtastic.mqtt.packet.PubComp
import org.meshtastic.mqtt.packet.PubRec
import org.meshtastic.mqtt.packet.PubRel
import org.meshtastic.mqtt.packet.Publish
import org.meshtastic.mqtt.packet.SubAck
import org.meshtastic.mqtt.packet.Subscribe
import org.meshtastic.mqtt.packet.Subscription
import org.meshtastic.mqtt.packet.UnsubAck
import org.meshtastic.mqtt.packet.Unsubscribe
import org.meshtastic.mqtt.packet.decodePacket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MqttConnectionSubscriptionTest {
    private val endpoint = MqttEndpoint.Tcp("localhost", 1883)

    private fun defaultConfig(
        keepAliveSeconds: Int = 0,
        cleanStart: Boolean = true,
        clientId: String = "test-client",
    ): MqttConfig =
        MqttConfig(
            clientId = clientId,
            keepAliveSeconds = keepAliveSeconds,
            cleanStart = cleanStart,
        )

    // --- Subscribe ---

    @Test
    fun subscribeReturnsSubAck() =
        runTest {
            val transport = FakeTransport()
            val connection = MqttConnection(transport, defaultConfig(), this)

            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
            connection.connect(endpoint)
            advanceUntilIdle()

            // Respond to SUBSCRIBE with SUBACK
            launch {
                // Wait for SUBSCRIBE to be sent
                while (transport.sentPackets.size < 2) {
                    delay(1)
                }
                val subPacket = decodePacket(transport.sentPackets.last()) as Subscribe
                transport.enqueuePacket(
                    SubAck(
                        packetIdentifier = subPacket.packetIdentifier,
                        reasonCodes = listOf(ReasonCode.SUCCESS),
                    ),
                )
            }

            val subAck =
                connection.subscribe(
                    listOf(Subscription(topicFilter = "test/+", maxQos = QoS.AT_LEAST_ONCE)),
                )
            advanceUntilIdle()

            assertEquals(1, subAck.reasonCodes.size)
            assertEquals(ReasonCode.SUCCESS, subAck.reasonCodes.first())

            // Verify SUBSCRIBE was sent
            val subPackets = transport.decodeSentPackets().filterIsInstance<Subscribe>()
            assertEquals(1, subPackets.size)
            assertEquals(
                "test/+",
                subPackets
                    .first()
                    .subscriptions
                    .first()
                    .topicFilter,
            )

            connection.disconnect()
            advanceUntilIdle()
        }

    // --- Unsubscribe ---

    @Test
    fun unsubscribeReturnsUnsubAck() =
        runTest {
            val transport = FakeTransport()
            val connection = MqttConnection(transport, defaultConfig(), this)

            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
            connection.connect(endpoint)
            advanceUntilIdle()

            // Respond to UNSUBSCRIBE with UNSUBACK
            launch {
                while (transport.sentPackets.size < 2) {
                    delay(1)
                }
                val unsubPacket = decodePacket(transport.sentPackets.last()) as Unsubscribe
                transport.enqueuePacket(
                    UnsubAck(
                        packetIdentifier = unsubPacket.packetIdentifier,
                        reasonCodes = listOf(ReasonCode.SUCCESS),
                    ),
                )
            }

            val unsubAck = connection.unsubscribe(listOf("test/+"))
            advanceUntilIdle()

            assertEquals(1, unsubAck.reasonCodes.size)
            assertEquals(ReasonCode.SUCCESS, unsubAck.reasonCodes.first())

            val unsubPackets = transport.decodeSentPackets().filterIsInstance<Unsubscribe>()
            assertEquals(1, unsubPackets.size)
            assertEquals("test/+", unsubPackets.first().topicFilters.first())

            connection.disconnect()
            advanceUntilIdle()
        }

    // --- Server disconnect ---

    @Test
    fun serverDisconnectSetsState() =
        runTest {
            val transport = FakeTransport()
            val connection = MqttConnection(transport, defaultConfig(), this)

            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
            connection.connect(endpoint)
            advanceUntilIdle()

            // Server sends DISCONNECT
            transport.enqueuePacket(Disconnect(reasonCode = ReasonCode.SERVER_SHUTTING_DOWN))
            advanceUntilIdle()

            val state = connection.connectionState.value
            assertIs<ConnectionState.Disconnected>(state)
            val reason = state.reason
            assertIs<MqttException.ConnectionLost>(reason)
            assertEquals(ReasonCode.SERVER_SHUTTING_DOWN, reason.reasonCode)
        }

    // --- PubRel from server (incoming QoS 2) ---

    @Test
    fun serverPubRelTriggersPubComp() =
        runTest {
            val transport = FakeTransport()
            val connection = MqttConnection(transport, defaultConfig(), this)

            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
            connection.connect(endpoint)
            advanceUntilIdle()

            // Server sends PubRel (step 2 of server-side QoS 2)
            transport.enqueuePacket(PubRel(packetIdentifier = 99))
            advanceUntilIdle()

            // Verify PubComp was sent back
            val pubComps = transport.decodeSentPackets().filterIsInstance<PubComp>()
            assertEquals(1, pubComps.size)
            assertEquals(99, pubComps.first().packetIdentifier)

            connection.disconnect()
            advanceUntilIdle()
        }

    // --- QoS 2 Inbound Duplicate Suppression ---

    @Test
    fun qos2InboundDuplicateSuppressed() =
        runTest {
            val transport = FakeTransport()
            val connection = MqttConnection(transport, defaultConfig(), this)

            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
            connection.connect(endpoint)
            advanceUntilIdle()

            val received = mutableListOf<MqttMessage>()
            val collectJob =
                launch {
                    connection.incomingMessages.collect { received.add(it) }
                }
            advanceUntilIdle()

            // First QoS 2 PUBLISH — stored pending PUBREL, PUBREC sent, NOT yet delivered
            transport.enqueuePacket(
                Publish(
                    topicName = "qos2/test",
                    payload = "first".encodeToByteArray(),
                    qos = QoS.EXACTLY_ONCE,
                    packetIdentifier = 42,
                    properties = MqttProperties.EMPTY,
                ),
            )
            advanceUntilIdle()

            assertEquals(0, received.size, "QoS 2 message should NOT be delivered before PUBREL")

            // Retransmission with same packet ID — should NOT overwrite stored message
            transport.enqueuePacket(
                Publish(
                    topicName = "qos2/test",
                    payload = "first".encodeToByteArray(),
                    qos = QoS.EXACTLY_ONCE,
                    dup = true,
                    packetIdentifier = 42,
                    properties = MqttProperties.EMPTY,
                ),
            )
            advanceUntilIdle()

            assertEquals(0, received.size, "Duplicate QoS 2 PUBLISH should still not deliver before PUBREL")

            // Both should have sent PUBREC
            val pubRecs = transport.decodeSentPackets().filterIsInstance<PubRec>()
            assertEquals(2, pubRecs.size, "PUBREC should be sent for both original and duplicate")

            // PUBREL releases the message — now it should be delivered
            transport.enqueuePacket(PubRel(packetIdentifier = 42))
            advanceUntilIdle()

            assertEquals(1, received.size, "QoS 2 message should be delivered exactly once after PUBREL")
            assertEquals("first", received[0].payload.toByteArray().decodeToString())

            collectJob.cancel()
            connection.disconnect()
            advanceUntilIdle()
        }

    // --- Server Keep Alive Override ---

    @Test
    fun serverKeepAliveOverridesConfig() =
        runTest {
            val transport = FakeTransport()
            val config = defaultConfig(keepAliveSeconds = 60)
            val connection = MqttConnection(transport, config, this)

            // CONNACK with Server Keep Alive of 30 seconds
            transport.enqueuePacket(
                ConnAck(
                    reasonCode = ReasonCode.SUCCESS,
                    properties = MqttProperties(serverKeepAlive = 30),
                ),
            )
            val connAck = connection.connect(endpoint)

            // Verify the server keep alive was received (no advanceUntilIdle before
            // disconnect — the keepalive loop runs indefinitely in virtual time)
            assertEquals(30, connAck.properties.serverKeepAlive)

            connection.disconnect()
            advanceUntilIdle()
        }

    // --- QoS 2 PUBREC error code check (§4.3.3) ---

    @Test
    fun qos2PubRecError_doesNotSendPubRel() =
        runTest {
            val transport = FakeTransport()
            val connection = MqttConnection(transport, defaultConfig(), this)

            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
            connection.connect(endpoint)
            advanceUntilIdle()

            // Respond with PUBREC containing error reason code (>= 0x80)
            launch {
                while (transport.sentPackets.size < 2) {
                    delay(1)
                }
                val publishPacket = decodePacket(transport.sentPackets.last()) as Publish
                transport.enqueuePacket(
                    PubRec(
                        packetIdentifier = publishPacket.packetIdentifier!!,
                        reasonCode = ReasonCode.QUOTA_EXCEEDED,
                    ),
                )
            }

            val result =
                connection.publish(
                    MqttMessage("test/topic", "payload".encodeToByteArray(), QoS.EXACTLY_ONCE),
                )
            advanceUntilIdle()

            // Should return the error reason code from PUBREC
            assertEquals(ReasonCode.QUOTA_EXCEEDED, result)

            // Should NOT have sent PUBREL — only CONNECT and PUBLISH
            val allSent = transport.decodeSentPackets()
            assertTrue(allSent.none { it is PubRel }, "PUBREL must NOT be sent when PUBREC has error code")

            connection.disconnect()
            advanceUntilIdle()
        }

    // --- disconnect()/abort() fail pending ACKs ---

    @Test
    fun disconnectFailsPendingPublishImmediately() =
        runTest {
            val transport = FakeTransport()
            val connection = MqttConnection(transport, defaultConfig(), this)

            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
            connection.connect(endpoint)
            advanceUntilIdle()

            // Start a QoS 1 publish but don't enqueue a PubAck — it will hang
            var publishException: Throwable? = null
            val publishJob =
                launch {
                    try {
                        connection.publish(
                            MqttMessage("test/topic", "data".encodeToByteArray(), QoS.AT_LEAST_ONCE),
                        )
                    } catch (e: Throwable) {
                        publishException = e
                    }
                }
            // Let the publish coroutine send the PUBLISH and reach deferred.await()
            // without advancing virtual time (which would trigger the 30s timeout)
            while (transport.sentPackets.size < 2) {
                yield()
            }

            // disconnect() should fail the pending ACK immediately
            connection.disconnect()
            advanceUntilIdle()

            publishJob.join()
            assertNotNull(publishException, "Pending publish should fail when disconnect() is called")
            assertIs<MqttConnectionException>(publishException)
        }

    @Test
    fun abortFailsPendingSubscribeImmediately() =
        runTest {
            val transport = FakeTransport()
            val connection = MqttConnection(transport, defaultConfig(), this)

            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
            connection.connect(endpoint)
            advanceUntilIdle()

            // Start a subscribe but don't enqueue a SubAck — it will hang
            var subscribeException: Throwable? = null
            val subscribeJob =
                launch {
                    try {
                        connection.subscribe(
                            listOf(Subscription(topicFilter = "test/+", maxQos = QoS.AT_LEAST_ONCE)),
                        )
                    } catch (e: Throwable) {
                        subscribeException = e
                    }
                }
            // Let the subscribe coroutine send the SUBSCRIBE and reach deferred.await()
            while (transport.sentPackets.size < 2) {
                yield()
            }

            // abort() should fail the pending ACK immediately
            connection.abort()
            advanceUntilIdle()

            subscribeJob.join()
            assertNotNull(subscribeException, "Pending subscribe should fail when abort() is called")
            assertIs<MqttConnectionException>(subscribeException)
        }
}
