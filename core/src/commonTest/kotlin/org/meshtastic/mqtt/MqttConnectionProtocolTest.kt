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
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.meshtastic.mqtt.packet.Auth
import org.meshtastic.mqtt.packet.ConnAck
import org.meshtastic.mqtt.packet.Connect
import org.meshtastic.mqtt.packet.Disconnect
import org.meshtastic.mqtt.packet.MqttProperties
import org.meshtastic.mqtt.packet.PingReq
import org.meshtastic.mqtt.packet.PingResp
import org.meshtastic.mqtt.packet.PubAck
import org.meshtastic.mqtt.packet.PubComp
import org.meshtastic.mqtt.packet.PubRel
import org.meshtastic.mqtt.packet.Publish
import org.meshtastic.mqtt.packet.SubAck
import org.meshtastic.mqtt.packet.Subscribe
import org.meshtastic.mqtt.packet.Subscription
import org.meshtastic.mqtt.packet.decodePacket
import org.meshtastic.mqtt.packet.encode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MqttConnectionProtocolTest {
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

    // --- Inbound topic alias validation (§3.3.2.3.4) ---

    @Test
    fun inboundTopicAliasExceedingMaximum_triggersError() =
        runTest {
            val transport = FakeTransport()
            // Advertise topicAliasMaximum = 5
            val connection = MqttConnection(transport, defaultConfig().copy(topicAliasMaximum = 5), this)

            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
            connection.connect(endpoint)
            advanceUntilIdle()

            // Send a PUBLISH with alias 10 which exceeds the advertised maximum of 5
            transport.enqueuePacket(
                Publish(
                    topicName = "device/status",
                    payload = "ok".encodeToByteArray(),
                    properties = MqttProperties(topicAlias = 10),
                ),
            )
            advanceUntilIdle()

            // The connection should be in DISCONNECTED state due to the protocol error
            val state = connection.connectionState.value
            assertIs<ConnectionState.Disconnected>(state)
            assertIs<MqttException.ConnectionLost>(state.reason)
        }

    // --- Safe ACK casts — wrong packet type for pending ACK ---

    @Test
    fun wrongAckPacketType_throwsProtocolError() =
        runTest {
            val transport = FakeTransport()
            val connection = MqttConnection(transport, defaultConfig(), this)

            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
            connection.connect(endpoint)
            advanceUntilIdle()

            // Start a subscribe — expects SubAck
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

            // Instead of SubAck, send a PubAck with the same packet ID
            val subPacket = decodePacket(transport.sentPackets.last()) as Subscribe
            transport.enqueuePacket(
                PubAck(packetIdentifier = subPacket.packetIdentifier),
            )
            advanceUntilIdle()

            subscribeJob.join()
            // Should get MqttConnectionException, not ClassCastException
            assertNotNull(subscribeException, "Wrong ACK type should cause an error")
            assertIs<MqttConnectionException>(subscribeException)
            assertEquals(ReasonCode.PROTOCOL_ERROR, (subscribeException as MqttConnectionException).reasonCode)

            // Clean up — disconnect to stop read loop
            connection.disconnect()
            advanceUntilIdle()
        }

    // --- handleFatalError sends DISCONNECT (protocol violation teardown) ---

    @Test
    fun protocolViolation_triggersDisconnectPacket() =
        runTest {
            val transport = FakeTransport()
            val connection = MqttConnection(transport, defaultConfig(), this)

            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
            connection.connect(endpoint)
            advanceUntilIdle()

            // Sending a CONNECT packet from the broker is a protocol violation
            transport.enqueuePacket(
                ConnAck(reasonCode = ReasonCode.SUCCESS),
            )
            advanceUntilIdle()

            // Connection should be torn down with PROTOCOL_ERROR reason
            val state = connection.connectionState.value
            assertIs<ConnectionState.Disconnected>(state)
            val reason = state.reason
            assertIs<MqttException.ConnectionLost>(reason)
            assertEquals(ReasonCode.PROTOCOL_ERROR, reason.reasonCode)

            // Verify a DISCONNECT was sent with PROTOCOL_ERROR reason code
            val disconnects = transport.decodeSentPackets().filterIsInstance<Disconnect>()
            assertTrue(disconnects.isNotEmpty(), "Should send DISCONNECT on protocol violation")
            assertEquals(
                ReasonCode.PROTOCOL_ERROR,
                disconnects.last().reasonCode,
                "DISCONNECT should carry PROTOCOL_ERROR reason code",
            )
        }

    // --- AUTH During Connect ---

    @Test
    fun authDuringConnectHandshake() =
        runTest {
            val transport = FakeTransport()
            val config =
                MqttConfig(
                    clientId = "auth-client",
                    keepAliveSeconds = 0,
                    cleanStart = true,
                    authenticationMethod = "SCRAM-SHA-256",
                )
            val connection = MqttConnection(transport, config, this)

            val challenges = mutableListOf<AuthChallenge>()
            val authJob =
                launch {
                    connection.authChallenges.collect { challenge ->
                        challenges.add(challenge)
                        // Respond to auth challenge
                        connection.sendAuthResponse("response-data".encodeToByteArray())
                    }
                }
            // Let the collector coroutine start
            advanceUntilIdle()

            // Enqueue: AUTH challenge then CONNACK
            transport.enqueuePacket(
                Auth(
                    reasonCode = ReasonCode.CONTINUE_AUTHENTICATION,
                    properties =
                        MqttProperties(
                            authenticationMethod = "SCRAM-SHA-256",
                            authenticationData = "challenge-data".encodeToByteArray(),
                        ),
                ),
            )
            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))

            val connAck = connection.connect(endpoint)
            advanceUntilIdle()

            assertEquals(ReasonCode.SUCCESS, connAck.reasonCode)
            assertEquals(1, challenges.size)
            assertEquals(ReasonCode.CONTINUE_AUTHENTICATION, challenges[0].reasonCode)

            authJob.cancel()
            connection.disconnect()
            advanceUntilIdle()
        }

    // --- QoS 2 inbound ordering (§4.3.3) ---

    @Test
    fun qos2InboundDeliveredOnPubRelInOrder() =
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

            // Send two QoS 2 PUBLISH packets with different packet IDs
            transport.enqueuePacket(
                Publish(
                    topicName = "order/test",
                    payload = "first".encodeToByteArray(),
                    qos = QoS.EXACTLY_ONCE,
                    packetIdentifier = 1,
                    properties = MqttProperties.EMPTY,
                ),
            )
            transport.enqueuePacket(
                Publish(
                    topicName = "order/test",
                    payload = "second".encodeToByteArray(),
                    qos = QoS.EXACTLY_ONCE,
                    packetIdentifier = 2,
                    properties = MqttProperties.EMPTY,
                ),
            )
            advanceUntilIdle()

            // Neither should be delivered yet — both pending PUBREL
            assertEquals(0, received.size, "No messages before PUBREL")

            // Release second first (out of order)
            transport.enqueuePacket(PubRel(packetIdentifier = 2))
            advanceUntilIdle()
            assertEquals(1, received.size)
            assertEquals("second", received[0].payload.toByteArray().decodeToString())

            // Release first
            transport.enqueuePacket(PubRel(packetIdentifier = 1))
            advanceUntilIdle()
            assertEquals(2, received.size)
            assertEquals("first", received[1].payload.toByteArray().decodeToString())

            collectJob.cancel()
            connection.disconnect()
            advanceUntilIdle()
        }

    // --- Connect timeout ---

    @Test
    fun connectTimesOutWithoutConnAck() =
        runTest {
            val transport = FakeTransport()
            val connection = MqttConnection(transport, defaultConfig(), this)

            // Don't enqueue a CONNACK — the connection should time out
            val exception =
                assertFailsWith<MqttConnectionException> {
                    connection.connect(endpoint)
                }

            assertTrue(
                exception.message?.contains("timed out") == true,
                "Expected timeout message, got: ${exception.message}",
            )
            assertEquals(ConnectionState.Disconnected.Idle, connection.connectionState.value)
        }

    // --- Stray PUBREL (session resumption) ---

    @Test
    fun strayPubRelSendsPubCompWithoutEmitting() =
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

            // Send PUBREL for unknown packet ID (session resumption scenario)
            transport.enqueuePacket(PubRel(packetIdentifier = 99))
            advanceUntilIdle()

            // Should NOT emit any message
            assertEquals(0, received.size, "Stray PUBREL should not emit a message")

            // Should still send PUBCOMP with PACKET_IDENTIFIER_NOT_FOUND (§3.7.2.1)
            val pubComps = transport.decodeSentPackets().filterIsInstance<PubComp>()
            assertEquals(1, pubComps.size, "PUBCOMP should be sent for stray PUBREL")
            assertEquals(99, pubComps.first().packetIdentifier)
            assertEquals(
                ReasonCode.PACKET_IDENTIFIER_NOT_FOUND,
                pubComps.first().reasonCode,
                "PUBCOMP for unknown PUBREL must use PACKET_IDENTIFIER_NOT_FOUND (§3.7.2.1)",
            )

            collectJob.cancel()
            connection.disconnect()
            advanceUntilIdle()
        }

    // --- Keepalive ---

    @Test
    fun keepaliveSendsPingreq() =
        runTest {
            val transport = FakeTransport()
            val config = defaultConfig(keepAliveSeconds = 10)
            val connection = MqttConnection(transport, config, this, timeSource = testScheduler.timeSource)

            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
            connection.connect(endpoint)

            // Advance precisely past the 75% keepalive interval (10s * 0.75 = 7.5s).
            // Don't use advanceUntilIdle — it would process the entire keepalive loop to timeout.
            advanceTimeBy(7_600)

            val pingreqs = transport.decodeSentPackets().filterIsInstance<PingReq>()
            assertEquals(1, pingreqs.size, "PINGREQ should be sent after 75% of keepalive interval")

            connection.disconnect()
            advanceUntilIdle()
        }

    @Test
    fun keepalivePingrespResetsTimer() =
        runTest {
            val transport = FakeTransport()
            val config = defaultConfig(keepAliveSeconds = 10)
            val connection = MqttConnection(transport, config, this, timeSource = testScheduler.timeSource)

            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
            connection.connect(endpoint)

            // Trigger PINGREQ at 75% interval
            advanceTimeBy(7_600)

            val pingreqs = transport.decodeSentPackets().filterIsInstance<PingReq>()
            assertEquals(1, pingreqs.size)

            // Respond with PINGRESP and allow read loop to process it
            transport.enqueuePacket(PingResp)
            advanceTimeBy(100)

            // Connection should still be alive
            assertEquals(ConnectionState.Connected, connection.connectionState.value)

            connection.disconnect()
            advanceUntilIdle()
        }

    @Test
    fun keepalivePingrespTimeoutDisconnects() =
        runTest {
            val transport = FakeTransport()
            val config = defaultConfig(keepAliveSeconds = 10)
            val connection = MqttConnection(transport, config, this, timeSource = testScheduler.timeSource)

            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
            connection.connect(endpoint)

            // Advance through keepalive loop until PINGRESP timeout fires:
            //   t=7500 → PINGREQ sent, pingSentMark set
            //   t=15000 → elapsed=7500 < deadline=10000, no timeout yet
            //   t=22500 → elapsed=15000 >= deadline=10000 → TIMEOUT
            advanceTimeBy(23_000)

            val state = connection.connectionState.value
            assertIs<ConnectionState.Disconnected>(
                state,
                "Connection should be DISCONNECTED after PINGRESP timeout",
            )
            assertIs<MqttException.ConnectionLost>(state.reason)
        }

    @Test
    fun v5ConnectionDecodesV311PublishGracefully() =
        runTest {
            val transport = FakeTransport()
            val connection = MqttConnection(transport, defaultConfig(), this)

            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
            connection.connect(endpoint)
            advanceUntilIdle()

            // Some brokers accept a v5 CONNECT but relay PUBLISH messages from
            // v3.1.1 clients without a properties section.  The decoder should
            // fall back gracefully (empty properties) instead of disconnecting.
            val v311Publish =
                Publish(
                    topicName = "test/topic",
                    payload = "hello".encodeToByteArray(),
                    qos = QoS.AT_MOST_ONCE,
                )
            transport.enqueueReceive(v311Publish.encode(MqttProtocolVersion.V3_1_1))
            advanceUntilIdle()

            val state = connection.connectionState.value
            assertIs<ConnectionState.Connected>(
                state,
                "Connection should stay connected when receiving a v3.1.1 PUBLISH in a v5 session",
            )

            connection.disconnect()
            advanceUntilIdle()
        }

    // --- Session Present validation (§3.2.2.1.1) ---

    @Test
    fun connectRejectsSessionPresentWithCleanStart() =
        runTest {
            val transport = FakeTransport()
            val connection = MqttConnection(transport, defaultConfig(cleanStart = true), this)

            // Server returns sessionPresent=true despite cleanStart=true — protocol violation
            transport.enqueuePacket(
                ConnAck(sessionPresent = true, reasonCode = ReasonCode.SUCCESS),
            )

            val exception =
                assertFailsWith<MqttConnectionException> {
                    connection.connect(endpoint)
                }
            assertEquals(ReasonCode.PROTOCOL_ERROR, exception.reasonCode)
            assertTrue(exception.message!!.contains("sessionPresent"))
        }

    @Test
    fun connectAllowsSessionPresentWithCleanStartFalse() =
        runTest {
            val transport = FakeTransport()
            val connection = MqttConnection(transport, defaultConfig(cleanStart = false), this)

            transport.enqueuePacket(
                ConnAck(sessionPresent = true, reasonCode = ReasonCode.SUCCESS),
            )

            val connAck = connection.connect(endpoint)
            advanceUntilIdle()

            assertEquals(ReasonCode.SUCCESS, connAck.reasonCode)
            assertEquals(true, connAck.sessionPresent)
            assertEquals(ConnectionState.Connected, connection.connectionState.value)

            connection.disconnect()
            advanceUntilIdle()
        }
}
