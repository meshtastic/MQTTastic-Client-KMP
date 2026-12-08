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
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.meshtastic.mqtt.packet.ConnAck
import org.meshtastic.mqtt.packet.Connect
import org.meshtastic.mqtt.packet.MqttProperties
import org.meshtastic.mqtt.packet.PingResp
import org.meshtastic.mqtt.packet.PubRec
import org.meshtastic.mqtt.packet.Publish
import org.meshtastic.mqtt.packet.SubAck
import org.meshtastic.mqtt.packet.Subscribe
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MqttClientReconnectTest {
    private val endpoint = MqttEndpoint.Tcp("localhost", 1883)

    private fun defaultConfig(autoReconnect: Boolean = false): MqttConfig =
        MqttConfig(
            clientId = "test-client",
            keepAliveSeconds = 0,
            cleanStart = true,
            autoReconnect = autoReconnect,
            reconnectBaseDelayMs = 100,
            reconnectMaxDelayMs = 500,
        )

    private fun connectedClient(
        transport: FakeTransport,
        config: MqttConfig = defaultConfig(),
        scope: kotlinx.coroutines.CoroutineScope,
    ): MqttClient {
        transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
        return MqttClient(config, transport, scope)
    }

    // --- Auto-reconnect ---

    @Test
    fun autoReconnectAfterConnectionLoss() =
        runTest {
            val transport = FakeTransport()
            val config = defaultConfig(autoReconnect = true)
            val client = connectedClient(transport, config, scope = this)

            // Initial connect
            client.connect(endpoint)
            advanceUntilIdle()
            assertEquals(ConnectionState.Connected, client.connectionState.value)

            // Subscribe so we can verify resubscription after reconnect
            transport.enqueuePacket(
                SubAck(packetIdentifier = 1, reasonCodes = listOf(ReasonCode.GRANTED_QOS_1)),
            )
            client.subscribe("test/topic", QoS.AT_LEAST_ONCE)
            advanceUntilIdle()

            // Set up callback to enqueue CONNACK + SUBACK when reconnect calls transport.connect()
            transport.onConnect = {
                transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
                transport.enqueuePacket(
                    SubAck(packetIdentifier = 1, reasonCodes = listOf(ReasonCode.GRANTED_QOS_1)),
                )
            }

            // Simulate connection loss: set the error, then wake up the read loop with a
            // dummy packet so it re-enters receive() and hits the error on the next call.
            transport.receiveError = RuntimeException("Connection reset")
            transport.enqueuePacket(PingResp)
            advanceUntilIdle()

            // Advance past reconnect base delay (100ms) to trigger reconnect attempt
            advanceTimeBy(200)
            advanceUntilIdle()

            assertEquals(ConnectionState.Connected, client.connectionState.value)

            // The reconnect re-sent the subscription on the new connection and was acknowledged without
            // running out the ack timeout.
            val subscribes = transport.decodeSentPackets().filterIsInstance<Subscribe>()
            assertEquals(2, subscribes.size, "SUBSCRIBE should be sent once per connection")
            assertEquals(listOf("test/topic"), subscribes.last().subscriptions.map { it.topicFilter })
            assertTrue(testScheduler.currentTime < MqttConnection.ACK_TIMEOUT_MS, "SUBACK should have matched")

            // Verify reconnect sent a new CONNECT
            val connectPackets = transport.decodeSentPackets().filterIsInstance<Connect>()
            assertTrue(
                connectPackets.size >= 2,
                "Should have sent at least 2 CONNECT packets (initial + reconnect)",
            )

            transport.onConnect = null
            client.close()
            advanceUntilIdle()
        }

    // Regression: a resubscribe whose SUBACK never arrives left the client Connected with no
    // subscriptions (the timeout was swallowed) and the half-open connection leaked on the next attempt.
    @Test
    fun reconnectRetriesAndClosesTheConnectionWhenResubscribeGetsNoSuback() =
        runTest {
            val transport = FakeTransport()
            val client = connectedClient(transport, defaultConfig(autoReconnect = true), scope = this)
            client.connect(endpoint)
            runCurrent()
            transport.enqueuePacket(SubAck(packetIdentifier = 1, reasonCodes = listOf(ReasonCode.GRANTED_QOS_1)))
            client.subscribe("test/topic", QoS.AT_LEAST_ONCE)
            val received = mutableListOf<MqttMessage>()
            val collector = launch { client.messages.collect { received += it } }
            runCurrent()

            transport.onConnect = { transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS)) }
            transport.receiveError = RuntimeException("Connection reset")
            transport.enqueuePacket(PingResp)
            runCurrent()
            val closesAfterLoss = transport.closeCount

            // Reconnect (base delay 100ms) is accepted but its SUBSCRIBE is never answered.
            advanceTimeBy(150)
            runCurrent()
            assertEquals(2, transport.decodeSentPackets().filterIsInstance<Subscribe>().size)
            advanceTimeBy(MqttConnection.ACK_TIMEOUT_MS)
            runCurrent()
            assertEquals(closesAfterLoss + 1, transport.closeCount, "the half-open connection must be closed")
            assertTrue(
                client.connectionState.value is ConnectionState.Reconnecting,
                "the discarded connection's Disconnected must not reach the client state: ${client.connectionState.value}",
            )

            // The retry connects again and, answered this time, replays the subscription.
            transport.onConnect = {
                transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
                transport.enqueuePacket(SubAck(packetIdentifier = 1, reasonCodes = listOf(ReasonCode.GRANTED_QOS_1)))
            }
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(ConnectionState.Connected, client.connectionState.value)
            assertEquals(3, transport.decodeSentPackets().filterIsInstance<Connect>().size)
            assertEquals(3, transport.decodeSentPackets().filterIsInstance<Subscribe>().size)

            transport.enqueuePacket(
                Publish(
                    topicName = "test/topic",
                    payload = "x".encodeToByteArray(),
                    qos = QoS.AT_MOST_ONCE,
                    properties = MqttProperties.EMPTY,
                ),
            )
            runCurrent()
            assertEquals(listOf("test/topic"), received.map { it.topic })

            collector.cancel()
            transport.onConnect = null
            client.close()
            advanceUntilIdle()
        }

    // Regression: an ack timeout escaped publish as TimeoutCancellationException, which ends the caller's
    // coroutine as if cancelled, instead of the documented MqttException.ConnectionLost.
    @Test
    fun publishWithoutPubackThrowsConnectionLost() =
        runTest {
            val transport = FakeTransport()
            val client = connectedClient(transport, scope = this)
            client.connect(endpoint)
            runCurrent()

            val outcome =
                async {
                    runCatching { client.publish(MqttMessage(topic = "t", payload = "x".encodeToByteArray(), qos = QoS.AT_LEAST_ONCE)) }
                }
            advanceTimeBy(MqttConnection.ACK_TIMEOUT_MS + 1)
            runCurrent()

            assertIs<MqttException.ConnectionLost>(outcome.await().exceptionOrNull())
            client.close()
            advanceUntilIdle()
        }

    // Regression: a transport failure while sending an operation's packet reached the caller raw instead of
    // as the documented MqttException.ConnectionLost.
    @Test
    fun transportSendFailureOnOperationsThrowsConnectionLostWithCause() =
        runTest {
            val transport = FakeTransport()
            val client = connectedClient(transport, scope = this)
            client.connect(endpoint)
            runCurrent()
            val brokenPipe = RuntimeException("Broken pipe")
            transport.sendError = brokenPipe

            val failures =
                listOf(
                    assertFailsWith<MqttException.ConnectionLost> {
                        client.publish(MqttMessage(topic = "t", payload = "x".encodeToByteArray(), qos = QoS.AT_LEAST_ONCE))
                    },
                    assertFailsWith<MqttException.ConnectionLost> { client.subscribe("t") },
                    assertFailsWith<MqttException.ConnectionLost> { client.unsubscribe("t") },
                )
            failures.forEach { assertTrue(it.cause === brokenPipe) }

            transport.sendError = null
            client.close()
            advanceUntilIdle()
        }

    // Regression: QoS 0 and QoS 2 PUBLISH sends bypassed the ConnectionLost mapping.
    @Test
    fun transportSendFailureOnQos0AndQos2PublishThrowsConnectionLostWithCause() =
        runTest {
            val transport = FakeTransport()
            val client = connectedClient(transport, scope = this)
            client.connect(endpoint)
            runCurrent()
            val brokenPipe = RuntimeException("Broken pipe")
            transport.sendError = brokenPipe

            listOf(QoS.AT_MOST_ONCE, QoS.EXACTLY_ONCE).forEach { qos ->
                val failure =
                    assertFailsWith<MqttException.ConnectionLost> {
                        client.publish(MqttMessage(topic = "t", payload = "x".encodeToByteArray(), qos = qos))
                    }
                assertTrue(failure.cause === brokenPipe, "cause for $qos")
            }

            transport.sendError = null
            client.close()
            advanceUntilIdle()
        }

    // Regression: a PUBREL send failure after PUBREC bypassed the ConnectionLost mapping.
    @Test
    fun transportSendFailureOnPubRelThrowsConnectionLostWithCause() =
        runTest {
            val transport = FakeTransport()
            val client = connectedClient(transport, scope = this)
            client.connect(endpoint)
            runCurrent()

            val outcome =
                async {
                    runCatching {
                        client.publish(MqttMessage(topic = "t", payload = "x".encodeToByteArray(), qos = QoS.EXACTLY_ONCE))
                    }
                }
            runCurrent()
            val packetId =
                transport
                    .decodeSentPackets()
                    .filterIsInstance<Publish>()
                    .single()
                    .packetIdentifier!!
            val brokenPipe = RuntimeException("Broken pipe")
            transport.sendError = brokenPipe
            transport.enqueuePacket(PubRec(packetIdentifier = packetId))
            runCurrent()

            val failure = assertIs<MqttException.ConnectionLost>(outcome.await().exceptionOrNull())
            assertTrue(failure.cause === brokenPipe)
            transport.sendError = null
            client.close()
            advanceUntilIdle()
        }

    // Regression: a packet over the server's Maximum Packet Size must stay the documented
    // IllegalArgumentException, not be reported as a lost connection.
    @Test
    fun publishOverServerMaximumPacketSizeThrowsIllegalArgument() =
        runTest {
            val transport = FakeTransport()
            transport.enqueuePacket(
                ConnAck(reasonCode = ReasonCode.SUCCESS, properties = MqttProperties(maximumPacketSize = 50)),
            )
            val client = MqttClient(defaultConfig(), transport, this)
            client.connect(endpoint)
            runCurrent()

            QoS.entries.forEach { qos ->
                assertFailsWith<IllegalArgumentException>("$qos") {
                    client.publish(MqttMessage(topic = "t", payload = ByteArray(100), qos = qos))
                }
            }

            client.close()
            advanceUntilIdle()
        }

    // --- Non-retriable reconnect ---

    @Test
    fun reconnectStopsOnBadCredentials() =
        runTest {
            val transport = FakeTransport()
            val config = defaultConfig(autoReconnect = true)
            val client = connectedClient(transport, config, scope = this)

            // Initial connect
            client.connect(endpoint)
            advanceUntilIdle()
            assertEquals(ConnectionState.Connected, client.connectionState.value)

            // Set up callback to reject reconnect with BAD_USER_NAME_OR_PASSWORD
            transport.onConnect = {
                transport.enqueuePacket(
                    ConnAck(reasonCode = ReasonCode.BAD_USER_NAME_OR_PASSWORD),
                )
            }

            // Simulate connection loss
            transport.receiveError = RuntimeException("Connection reset")
            transport.enqueuePacket(PingResp)
            advanceUntilIdle()

            // Advance past reconnect delay
            advanceTimeBy(200)
            advanceUntilIdle()

            // Should NOT be Connected or Reconnecting — should be Disconnected
            val state = client.connectionState.value
            assertIs<ConnectionState.Disconnected>(state)
            assertIs<MqttException.ConnectionRejected>(state.reason)
            assertEquals(ReasonCode.BAD_USER_NAME_OR_PASSWORD, state.reason!!.reasonCode)

            transport.onConnect = null
            client.close()
            advanceUntilIdle()
        }

    @Test
    fun reconnectStopsOnBanned() =
        runTest {
            val transport = FakeTransport()
            val config = defaultConfig(autoReconnect = true)
            val client = connectedClient(transport, config, scope = this)

            client.connect(endpoint)
            advanceUntilIdle()

            transport.onConnect = {
                transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.BANNED))
            }

            transport.receiveError = RuntimeException("Connection reset")
            transport.enqueuePacket(PingResp)
            advanceUntilIdle()

            advanceTimeBy(200)
            advanceUntilIdle()

            val state = client.connectionState.value
            assertIs<ConnectionState.Disconnected>(state)
            assertIs<MqttException.ConnectionRejected>(state.reason)
            assertEquals(ReasonCode.BANNED, state.reason!!.reasonCode)

            transport.onConnect = null
            client.close()
            advanceUntilIdle()
        }
}
