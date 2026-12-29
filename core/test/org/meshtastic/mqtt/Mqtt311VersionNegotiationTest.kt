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
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.ByteString
import org.meshtastic.mqtt.packet.ConnAck
import org.meshtastic.mqtt.packet.Connect
import org.meshtastic.mqtt.packet.PingResp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class Mqtt311VersionNegotiationTest {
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

    private fun assertRejectedForV311(config: MqttConfig) {
        assertFailsWith<IllegalArgumentException> {
            config.validateV311Compatibility()
        }
    }

    // ===== Version negotiation =====

    @Test
    fun negotiateVersionDefaultIsTrue() {
        val config = MqttConfig(clientId = "test")
        assertEquals(true, config.negotiateVersion)
        assertEquals(MqttProtocolVersion.V5_0, config.protocolVersion)
    }

    @Test
    fun negotiateVersionCanBeDisabled() {
        val config = MqttConfig(clientId = "test", negotiateVersion = false)
        assertEquals(false, config.negotiateVersion)
    }

    @Test
    fun v311CompatibilityValidation() {
        // Should pass — no 5.0-only features
        val basic = MqttConfig(clientId = "test")
        basic.validateV311Compatibility()

        // Should fail — sessionExpiryInterval is 5.0-only
        val withExpiry = MqttConfig(clientId = "test", sessionExpiryInterval = 60L)
        assertRejectedForV311(withExpiry)

        // Should fail — enhanced auth is 5.0-only
        val withAuth = MqttConfig(clientId = "test", authenticationMethod = "SCRAM")
        assertRejectedForV311(withAuth)

        // Should fail — userProperties are 5.0-only
        val withProps = MqttConfig(clientId = "test", userProperties = listOf("k" to "v"))
        assertRejectedForV311(withProps)

        // Should fail — maximumPacketSize is 5.0-only
        val withMaxPacket = MqttConfig(clientId = "test", maximumPacketSize = 1024L)
        assertRejectedForV311(withMaxPacket)

        // Should fail — topicAliasMaximum > 0 is 5.0-only
        val withTopicAlias = MqttConfig(clientId = "test", topicAliasMaximum = 10)
        assertRejectedForV311(withTopicAlias)

        // Should fail — requestResponseInformation is 5.0-only
        val withRRI = MqttConfig(clientId = "test", requestResponseInformation = true)
        assertRejectedForV311(withRRI)

        // Should fail — receiveMaximum != 65535 is 5.0-only
        val withRecvMax = MqttConfig(clientId = "test", receiveMaximum = 10)
        assertRejectedForV311(withRecvMax)

        // Should fail — will with 5.0-only properties
        val withWillDelay =
            MqttConfig(
                clientId = "test",
                will =
                    WillConfig(
                        topic = "t",
                        payload = ByteString(),
                        willDelayInterval = 60L,
                    ),
            )
        assertRejectedForV311(withWillDelay)

        val withWillContentType =
            MqttConfig(
                clientId = "test",
                will =
                    WillConfig(
                        topic = "t",
                        payload = ByteString(),
                        contentType = "application/json",
                    ),
            )
        assertRejectedForV311(withWillContentType)

        val withWillUserProperties =
            MqttConfig(
                clientId = "test",
                will = WillConfig(topic = "t", payload = ByteString(), userProperties = listOf("k" to "v")),
            )
        assertRejectedForV311(withWillUserProperties)

        // Should pass — will with basic fields only
        val withBasicWill =
            MqttConfig(
                clientId = "test",
                will = WillConfig(topic = "t", payload = ByteString()),
            )
        withBasicWill.validateV311Compatibility()
    }

    @Test
    fun versionFallbackOnUnsupportedProtocol() =
        runTest {
            // Simulate: first transport rejects V5 with UNSUPPORTED_PROTOCOL_VERSION,
            // second transport accepts V3.1.1
            val v5Transport = FakeTransport(MqttProtocolVersion.V5_0)
            val v311Transport = FakeTransport(MqttProtocolVersion.V3_1_1)
            val transports = mutableListOf(v5Transport, v311Transport)

            // Enqueue rejection for V5
            v5Transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.UNSUPPORTED_PROTOCOL_VERSION))
            // Enqueue success for V3.1.1
            v311Transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))

            val config =
                MqttConfig(
                    clientId = "test-client",
                    keepAliveSeconds = 0,
                    negotiateVersion = true,
                )
            val client = MqttClient(config, this) { transports.removeAt(0) }

            client.connect(endpoint)
            advanceUntilIdle()

            assertEquals(ConnectionState.Connected, client.connectionState.value)
            assertEquals(MqttProtocolVersion.V3_1_1, client.negotiatedProtocolVersion)

            // Verify the V3.1.1 CONNECT used protocolLevel 4
            val sentConnect = v311Transport.decodeSentPackets().first() as Connect
            assertEquals(4, sentConnect.protocolLevel)

            client.close()
        }

    @Test
    fun noFallbackWhenNegotiateVersionDisabled() =
        runTest {
            val transport = FakeTransport(MqttProtocolVersion.V5_0)
            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.UNSUPPORTED_PROTOCOL_VERSION))

            val config =
                MqttConfig(
                    clientId = "test-client",
                    keepAliveSeconds = 0,
                    negotiateVersion = false,
                )
            val client = MqttClient(config, transport, this)

            assertFailsWith<MqttException.ConnectionRejected> {
                client.connect(endpoint)
            }
            assertEquals(MqttProtocolVersion.V5_0, client.negotiatedProtocolVersion)

            client.close()
        }

    @Test
    fun noFallbackWhenAlreadyV311() =
        runTest {
            val transport = FakeTransport(MqttProtocolVersion.V3_1_1)
            transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.UNSUPPORTED_PROTOCOL_VERSION))

            val config = v311Config()
            val client = MqttClient(config, transport, this)

            assertFailsWith<MqttException.ConnectionRejected> {
                client.connect(endpoint)
            }

            client.close()
        }

    @Test
    fun noFallbackWhenIncompatibleConfig() =
        runTest {
            val v5Transport = FakeTransport(MqttProtocolVersion.V5_0)
            v5Transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.UNSUPPORTED_PROTOCOL_VERSION))

            // Config has sessionExpiryInterval — can't fall back to 3.1.1
            val config =
                MqttConfig(
                    clientId = "test-client",
                    keepAliveSeconds = 0,
                    negotiateVersion = true,
                    sessionExpiryInterval = 60L,
                )
            val client = MqttClient(config, v5Transport, this)

            assertFailsWith<MqttException.ConnectionRejected> {
                client.connect(endpoint)
            }
            // Should still be V5 — fallback was not attempted
            assertEquals(MqttProtocolVersion.V5_0, client.negotiatedProtocolVersion)

            client.close()
        }

    @Test
    fun versionFallbackDropsTheTopicAliasOffer() =
        runTest {
            val v5Transport = FakeTransport(MqttProtocolVersion.V5_0)
            val v311Transport = FakeTransport(MqttProtocolVersion.V3_1_1)
            val transports = mutableListOf(v5Transport, v311Transport)
            v5Transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.UNSUPPORTED_PROTOCOL_VERSION))
            v311Transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))

            val config =
                MqttConfig(
                    clientId = "test-client",
                    keepAliveSeconds = 0,
                    negotiateVersion = true,
                    topicAliasMaximum = 16,
                )
            val client = MqttClient(config, this) { transports.removeAt(0) }

            client.connect(endpoint)
            advanceUntilIdle()

            assertEquals(ConnectionState.Connected, client.connectionState.value)
            assertEquals(MqttProtocolVersion.V3_1_1, client.negotiatedProtocolVersion)
            assertEquals(16, (v5Transport.decodeSentPackets().first() as Connect).properties.topicAliasMaximum)

            client.close()
        }

    @Test
    fun reconnectAfterFallbackStaysOn311() =
        runTest {
            val v5Transport = FakeTransport(MqttProtocolVersion.V5_0)
            val firstV311 = FakeTransport(MqttProtocolVersion.V3_1_1)
            val secondV311 = FakeTransport(MqttProtocolVersion.V3_1_1)
            val transports = mutableListOf(v5Transport, firstV311, secondV311)
            v5Transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.UNSUPPORTED_PROTOCOL_VERSION))
            firstV311.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))
            secondV311.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))

            val config =
                MqttConfig(
                    clientId = "test-client",
                    keepAliveSeconds = 0,
                    negotiateVersion = true,
                    topicAliasMaximum = 16,
                    autoReconnect = true,
                    maxReconnectAttempts = 3,
                )
            val client = MqttClient(config, this) { transports.removeAt(0) }

            client.connect(endpoint)
            advanceUntilIdle()
            assertEquals(MqttProtocolVersion.V3_1_1, client.negotiatedProtocolVersion)

            firstV311.receiveError = RuntimeException("Connection reset")
            firstV311.enqueuePacket(PingResp)
            advanceUntilIdle()
            advanceTimeBy(10_000)
            advanceUntilIdle()

            assertTrue(transports.isEmpty(), "the reconnect opened a third transport")
            assertEquals(ConnectionState.Connected, client.connectionState.value)
            assertEquals(4, (secondV311.decodeSentPackets().first() as Connect).protocolLevel)

            client.close()
            advanceUntilIdle()
        }

    @Test
    fun versionFallbackOnSilentCloseBeforeConnack() =
        runTest {
            // Some brokers (e.g. older brokers/gateways behind TLS terminators) close the
            // connection on an MQTT 5.0 CONNECT without ever answering — no
            // UNSUPPORTED_PROTOCOL_VERSION CONNACK. The client must still fall back to 3.1.1.
            val v5Transport = FakeTransport(MqttProtocolVersion.V5_0)
            val v311Transport = FakeTransport(MqttProtocolVersion.V3_1_1)
            val transports = mutableListOf(v5Transport, v311Transport)

            // V5 attempt: connect succeeds, CONNECT is written, then the broker closes.
            v5Transport.receiveError = RuntimeException("Not enough data available")
            // 3.1.1 retry: broker answers a normal CONNACK.
            v311Transport.enqueuePacket(ConnAck(reasonCode = ReasonCode.SUCCESS))

            val config =
                MqttConfig(
                    clientId = "test-client",
                    keepAliveSeconds = 0,
                    negotiateVersion = true,
                )
            val client = MqttClient(config, this) { transports.removeAt(0) }

            client.connect(endpoint)
            advanceUntilIdle()

            assertEquals(ConnectionState.Connected, client.connectionState.value)
            assertEquals(MqttProtocolVersion.V3_1_1, client.negotiatedProtocolVersion)

            // The V5 CONNECT really was written before the silent close…
            assertIs<Connect>(v5Transport.decodeSentPackets().first())
            // …and the retry used protocolLevel 4 (MQTT 3.1.1).
            val sentConnect = v311Transport.decodeSentPackets().first() as Connect
            assertEquals(4, sentConnect.protocolLevel)

            client.close()
        }

    @Test
    fun httpReplyIsAProtocolErrorWithoutFallback() =
        runTest {
            var transportsCreated = 0
            val transport = FakeTransport(MqttProtocolVersion.V5_0)
            transport.enqueueReceive("HTTP/1.1 400 Bad Request\r\nServer: nginx\r\n".encodeToByteArray())

            val config =
                MqttConfig(
                    clientId = "test-client",
                    keepAliveSeconds = 0,
                    negotiateVersion = true,
                )
            val client =
                MqttClient(config, this) {
                    transportsCreated++
                    transport
                }

            val error =
                assertFailsWith<MqttException.ProtocolError> {
                    client.connect(endpoint)
                }
            assertTrue("HTTP" in error.message.orEmpty(), "message should name HTTP: ${error.message}")
            assertEquals(1, transportsCreated)

            client.close()
        }

    @Test
    fun noFallbackOnSilentCloseWhenNegotiateVersionDisabled() =
        runTest {
            var transportsCreated = 0
            val transport = FakeTransport(MqttProtocolVersion.V5_0)
            transport.receiveError = RuntimeException("Not enough data available")

            val config =
                MqttConfig(
                    clientId = "test-client",
                    keepAliveSeconds = 0,
                    negotiateVersion = false,
                )
            val client =
                MqttClient(config, this) {
                    transportsCreated++
                    transport
                }

            // The broker closed without answering, so this is a transport failure — not a refusal.
            assertFailsWith<MqttException.ConnectionFailed> {
                client.connect(endpoint)
            }
            assertEquals(1, transportsCreated)
            assertEquals(MqttProtocolVersion.V5_0, client.negotiatedProtocolVersion)

            client.close()
        }

    @Test
    fun noFallbackWhenTransportFailsBeforeConnectWritten() =
        runTest {
            // A TCP/TLS/DNS failure happens before the CONNECT packet is ever written.
            // Falling back would mask the real network error and double connect latency
            // on dead hosts, so exactly one transport must be created.
            var transportsCreated = 0
            val transport = FakeTransport(MqttProtocolVersion.V5_0)
            transport.connectError = RuntimeException("Connection refused")

            val config =
                MqttConfig(
                    clientId = "test-client",
                    keepAliveSeconds = 0,
                    negotiateVersion = true,
                )
            val client =
                MqttClient(config, this) {
                    transportsCreated++
                    transport
                }

            assertFailsWith<MqttException.ConnectionFailed> {
                client.connect(endpoint)
            }
            assertEquals(1, transportsCreated)
            assertEquals(MqttProtocolVersion.V5_0, client.negotiatedProtocolVersion)

            client.close()
        }

    @Test
    fun noFallbackWhenConnectWriteItselfFails() =
        runTest {
            // A failure while WRITING the CONNECT packet (broken pipe) is not a
            // silent close while awaiting CONNACK — no fallback, and still a transport failure.
            var transportsCreated = 0
            val transport = FakeTransport(MqttProtocolVersion.V5_0)
            transport.sendError = RuntimeException("Broken pipe")

            val config =
                MqttConfig(
                    clientId = "test-client",
                    keepAliveSeconds = 0,
                    negotiateVersion = true,
                )
            val client =
                MqttClient(config, this) {
                    transportsCreated++
                    transport
                }

            assertFailsWith<MqttException.ConnectionFailed> {
                client.connect(endpoint)
            }
            assertEquals(1, transportsCreated)
            assertEquals(MqttProtocolVersion.V5_0, client.negotiatedProtocolVersion)

            client.close()
        }
}
