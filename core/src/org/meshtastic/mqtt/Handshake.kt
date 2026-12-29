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

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.meshtastic.mqtt.packet.Auth
import org.meshtastic.mqtt.packet.ConnAck
import org.meshtastic.mqtt.packet.decodePacket
import kotlin.coroutines.cancellation.CancellationException

private const val HTTP_PREFIX = "HTTP/"

/** The CONNECT/CONNACK handshake (§3.1, §3.2) and what it starts: capabilities, flow control, read loop, keepalive. */
internal class Handshake(
    env: ConnectionEnv,
    private val writer: TransportWriter,
    private val capabilities: ServerCapabilities,
    private val flows: OutboundFlows,
    private val inbound: InboundPipeline,
    private val keepAlive: KeepAlive,
) {
    private val transport = env.transport
    private val config = env.config
    private val log = env.log
    private val events = env.events
    private val version = config.protocolVersion

    // Tracks the handshake phase so a failure can tell a broker that closed the connection *after*
    // the CONNECT packet was written (some brokers silently drop unsupported protocol versions
    // instead of answering with an UNSUPPORTED_PROTOCOL_VERSION CONNACK) apart from TCP/TLS/DNS
    // failures that happen before CONNECT was ever sent.
    private var awaitingConnAck = false

    /**
     * Connect the transport, exchange CONNECT/CONNACK, apply what the broker granted, and start the
     * read loop and keepalive.
     *
     * @return The CONNACK packet from the broker.
     * @throws MqttConnectionException if the broker rejects the connection or violates the spec.
     */
    suspend fun establish(endpoint: MqttEndpoint): ConnAck {
        awaitingConnAck = false
        if (!config.cleanStart) {
            log.warn(CONNECTION_LOG_TAG) {
                "cleanStart=false: client-side session persistence is not yet implemented. " +
                    "In-flight QoS 1/2 messages may be lost across reconnects."
            }
        }

        log.debug(CONNECTION_LOG_TAG) { "Establishing transport connection to $endpoint" }

        transport.connect(endpoint)
        val connectPacket = config.toConnectPacket(version)
        log.debug(CONNECTION_LOG_TAG) { "Sending CONNECT (clientId='${config.clientId}', cleanStart=${config.cleanStart})" }
        writer.send(connectPacket)
        awaitingConnAck = true

        // Read responses until CONNACK; AUTH packets may interleave for enhanced auth (§4.12)
        val connAck = awaitConnAck()
        awaitingConnAck = false

        requireAccepted(connAck)
        log.debug(CONNECTION_LOG_TAG) { "Received CONNACK: reasonCode=${connAck.reasonCode}" }
        requireConsistentSession(connAck)
        applyConnAck(connAck)

        events.state.value = ConnectionState.Connected
        writer.readLoopJob = inbound.startReadLoop()
        writer.keepAliveJob = keepAlive.start(capabilities.effectiveKeepAliveSeconds)

        return connAck
    }

    private fun requireAccepted(connAck: ConnAck) {
        if (connAck.reasonCode != ReasonCode.SUCCESS) {
            log.error(CONNECTION_LOG_TAG) { "Connection refused: ${connAck.reasonCode}" }
            val serverRef = connAck.properties.serverReference
            throw MqttConnectionException(
                connAck.reasonCode,
                "Connection refused: ${connAck.reasonCode}",
                serverReference = serverRef,
                failure = ConnectFailure.BROKER_REFUSAL,
            )
        }
    }

    private fun requireConsistentSession(connAck: ConnAck) {
        // §3.2.2.1.1: If cleanStart=true and the server returns sessionPresent=true,
        // this is a protocol error — the server MUST NOT set sessionPresent when
        // the client requested a clean start.
        if (config.cleanStart && connAck.sessionPresent) {
            log.error(CONNECTION_LOG_TAG) {
                "Protocol error: sessionPresent=true with cleanStart=true (§3.2.2.1.1)"
            }
            throw MqttConnectionException(
                ReasonCode.PROTOCOL_ERROR,
                "Server set sessionPresent=true with cleanStart=true (§3.2.2.1.1)",
                failure = ConnectFailure.PROTOCOL_VIOLATION,
            )
        }
    }

    private fun applyConnAck(connAck: ConnAck) {
        if (version.supportsProperties) {
            // Store server-assigned values from CONNACK properties
            capabilities.applyConnAck(connAck.properties, config.keepAliveSeconds)

            // Initialize flow control semaphore based on server's Receive Maximum (§3.3.4)
            flows.inflightSemaphore = Semaphore(capabilities.receiveMaximum)
        } else {
            // MQTT 3.1.1: no properties in CONNACK, use config values
            capabilities.applyV311(config.keepAliveSeconds)
        }

        log.debug(CONNECTION_LOG_TAG) {
            "Session established: keepAlive=${capabilities.effectiveKeepAliveSeconds}s, " +
                "serverReceiveMax=${capabilities.receiveMaximum}, " +
                "topicAliasMax=${capabilities.topicAliasMaximum}" +
                (capabilities.assignedClientId?.let { ", assignedClientId=$it" } ?: "")
        }
    }

    /**
     * Read packets from the transport until CONNACK is received.
     * Handles interleaved AUTH packets for enhanced authentication (§4.12).
     * Times out after [MqttConnection.ACK_TIMEOUT_MS] to prevent hanging on unresponsive brokers.
     */
    private suspend fun awaitConnAck(): ConnAck =
        withTimeout(MqttConnection.ACK_TIMEOUT_MS) {
            while (true) {
                val responseBytes = transport.receive()
                requireNotHttp(responseBytes)
                val response = decodePacket(responseBytes, version)

                when (response) {
                    is ConnAck -> {
                        return@withTimeout response
                    }

                    is Auth -> {
                        // AUTH is only valid in MQTT 5.0
                        if (!version.supportsProperties) {
                            throw MqttConnectionException(
                                ReasonCode.PROTOCOL_ERROR,
                                "Received AUTH packet during MQTT 3.1.1 handshake",
                                failure = ConnectFailure.PROTOCOL_VIOLATION,
                            )
                        }
                        events.authChallenges.emit(response.toChallenge())
                        // Application must call sendAuthResponse() to continue the handshake
                    }

                    else -> {
                        throw MqttConnectionException(
                            ReasonCode.PROTOCOL_ERROR,
                            "Expected CONNACK or AUTH during handshake, got ${response.packetType}",
                            failure = ConnectFailure.PROTOCOL_VIOLATION,
                        )
                    }
                }
            }
            error("Unreachable")
        }

    // 'H' parses as a PUBACK fixed header with illegal flags, so without this a web server's reply reads as a
    // broker closing on MQTT 5.0 and costs a pointless 3.1.1 attempt.
    private fun requireNotHttp(response: ByteArray) {
        val isHttp =
            response.size >= HTTP_PREFIX.length &&
                HTTP_PREFIX.indices.all { response[it] == HTTP_PREFIX[it].code.toByte() }
        if (isHttp) {
            throw MqttConnectionException(
                ReasonCode.PROTOCOL_ERROR,
                "The server answered with HTTP, not MQTT: check the broker port",
                failure = ConnectFailure.PROTOCOL_VIOLATION,
            )
        }
    }

    /**
     * Release the socket and map [error] to the exception [establish]'s caller should see.
     *
     * Every handshake rejection lands here, including the ones [awaitConnAck] raises, so the socket
     * is released on all of them rather than only where the throw is inline.
     */
    suspend fun failureFor(error: Exception): Exception =
        when (error) {
            is MqttConnectionException -> {
                abandon()
                error
            }

            is TimeoutCancellationException -> {
                // awaitConnAck timed out — map to a meaningful connection error
                log.error(CONNECTION_LOG_TAG) { "Connection timed out waiting for CONNACK" }
                abandon()
                MqttConnectionException(
                    ReasonCode.UNSPECIFIED_ERROR,
                    "Connection timed out: no CONNACK received within ${MqttConnection.ACK_TIMEOUT_MS}ms",
                    error,
                    failure = ConnectFailure.TRANSPORT,
                )
            }

            is CancellationException -> {
                // Cancelled mid-handshake, so the socket may already be open. Cleanup runs on a
                // non-cancellable context because this coroutine is already cancelled and a plain
                // suspending close would abort immediately, leaking the transport.
                withContext(NonCancellable) { abandon() }
                error // Preserve structured concurrency — do not wrap cancellation
            }

            else -> {
                log.error(CONNECTION_LOG_TAG, throwable = error) { "Connection failed: ${error.message}" }
                abandon()
                if (awaitingConnAck) {
                    ConnectionClosedBeforeConnAckException(
                        "Connection closed before CONNACK: ${error.message}",
                        error,
                    )
                } else {
                    MqttConnectionException(
                        ReasonCode.UNSPECIFIED_ERROR,
                        "Connection failed: ${error.message}",
                        error,
                        failure = ConnectFailure.TRANSPORT,
                    )
                }
            }
        }

    /** Release the socket and reset state after a failed CONNECT/CONNACK handshake. */
    private suspend fun abandon() {
        try {
            writer.shutdown()
        } catch (
            _: Exception,
        ) {
            // Best-effort transport close on handshake failure
        }
        events.state.value = ConnectionState.Disconnected.Idle
    }
}
