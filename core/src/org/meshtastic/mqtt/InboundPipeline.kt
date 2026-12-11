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

import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.io.bytestring.ByteString
import org.meshtastic.mqtt.packet.Auth
import org.meshtastic.mqtt.packet.ConnAck
import org.meshtastic.mqtt.packet.Connect
import org.meshtastic.mqtt.packet.Disconnect
import org.meshtastic.mqtt.packet.MqttPacket
import org.meshtastic.mqtt.packet.PingReq
import org.meshtastic.mqtt.packet.PingResp
import org.meshtastic.mqtt.packet.PubAck
import org.meshtastic.mqtt.packet.PubComp
import org.meshtastic.mqtt.packet.PubRec
import org.meshtastic.mqtt.packet.PubRel
import org.meshtastic.mqtt.packet.Publish
import org.meshtastic.mqtt.packet.SubAck
import org.meshtastic.mqtt.packet.Subscribe
import org.meshtastic.mqtt.packet.UnsubAck
import org.meshtastic.mqtt.packet.Unsubscribe
import org.meshtastic.mqtt.packet.decodePacket
import org.meshtastic.mqtt.packet.hexDump

/** Reads packets from the transport and dispatches each to its handler. */
internal class InboundPipeline(
    env: ConnectionEnv,
    private val acks: AckTracker,
    private val publishes: InboundPublishes,
    private val writer: TransportWriter,
    private val keepAlive: KeepAlive,
    private val fatal: FatalErrorHandler,
) {
    private val scope = env.scope
    private val transport = env.transport
    private val config = env.config
    private val log = env.log
    private val events = env.events
    private val version = config.protocolVersion

    /** Start the background coroutine that continuously reads and dispatches incoming packets. */
    fun startReadLoop(): Job =
        scope.launch {
            log.debug(CONNECTION_LOG_TAG) { "Read loop started" }
            try {
                while (isActive && transport.isConnected) {
                    val bytes = transport.receive()
                    log.trace(CONNECTION_LOG_TAG) { "Received ${bytes.size} bytes from transport" }

                    // Enforce Maximum Packet Size advertised in CONNECT (§3.1.2.11.5)
                    if (exceedsMaximumPacketSize(bytes)) {
                        fatal.handle(ReasonCode.PACKET_TOO_LARGE)
                        return@launch
                    }

                    val packet = decode(bytes)
                    log.debug(CONNECTION_LOG_TAG) { "Received ${packet.packetType}" }
                    handlePacket(packet)
                }
            } catch (
                _: kotlin.coroutines.cancellation.CancellationException,
            ) {
                // Job was cancelled — expected during disconnect
            } catch (
                // Last resort for the read loop: the transport, the decoders and the packet handlers all run here,
                // and anything that escapes would leave the client Connected on a dead loop.
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                if (isActive) {
                    log.error(CONNECTION_LOG_TAG, throwable = e) { "Read loop error: ${e.message}" }
                    fatal.handle(cause = e)
                }
            }
            log.debug(CONNECTION_LOG_TAG) { "Read loop stopped" }
        }

    private fun exceedsMaximumPacketSize(bytes: ByteArray): Boolean {
        val maxSize = config.maximumPacketSize
        val exceeds = maxSize != null && bytes.size > maxSize
        if (exceeds) {
            log.error(CONNECTION_LOG_TAG) {
                "Received packet (${bytes.size} bytes) exceeds " +
                    "Maximum Packet Size ($maxSize) — disconnecting"
            }
        }
        return exceeds
    }

    private fun decode(bytes: ByteArray): MqttPacket =
        try {
            decodePacket(bytes, version)
        } catch (e: IllegalArgumentException) {
            log.error(CONNECTION_LOG_TAG) {
                "Failed to decode packet (${bytes.size} bytes, " +
                    "version=$version): ${e.message}. " +
                    "Raw hex: ${bytes.hexDump()}"
            }
            throw e
        }

    /** Dispatch an incoming packet to the appropriate handler (§3). */
    private suspend fun handlePacket(packet: MqttPacket) {
        when (packet) {
            is PubAck -> {
                completeAck(packet, packet.packetIdentifier)
            }

            is PubRec -> {
                completeAck(packet, packet.packetIdentifier)
            }

            is PubComp -> {
                completeAck(packet, packet.packetIdentifier)
            }

            is SubAck -> {
                completeAck(packet, packet.packetIdentifier)
            }

            is UnsubAck -> {
                completeAck(packet, packet.packetIdentifier)
            }

            is PubRel -> {
                publishes.handlePubRel(packet)
            }

            is Publish -> {
                publishes.handleIncomingPublish(packet)
            }

            is Disconnect -> {
                handleDisconnect(packet)
            }

            is Auth -> {
                handleAuth(packet)
            }

            is ConnAck, is Connect, is Subscribe, is Unsubscribe -> {
                protocolViolation("unexpected ${packet.packetType} from broker — disconnecting")
            }

            PingReq -> {
                protocolViolation("received PINGREQ from broker — disconnecting")
            }

            is PingResp -> {
                keepAlive.pongReceived()
            }
        }
    }

    private suspend fun completeAck(
        packet: MqttPacket,
        packetId: Int,
    ) {
        log.debug(CONNECTION_LOG_TAG) { "Received ${packet.packetType} packetId=$packetId" }
        acks.complete(packetId, packet)
    }

    private suspend fun protocolViolation(detail: String) {
        log.error(CONNECTION_LOG_TAG) { "Protocol violation: $detail" }
        fatal.handle(ReasonCode.PROTOCOL_ERROR)
    }

    private suspend fun handleDisconnect(packet: Disconnect) {
        if (!version.supportsProperties) {
            // MQTT 3.1.1: server should never send DISCONNECT
            protocolViolation("received DISCONNECT from broker in MQTT 3.1.1")
        } else {
            log.warn(CONNECTION_LOG_TAG) { "Received DISCONNECT from broker: reasonCode=${packet.reasonCode}" }
            announceRedirect(packet)
            writer.shutdown()
            // shutdown cancels this read-loop job; the cleanup must still run.
            withContext(NonCancellable) {
                acks.failAll()
                events.state.value =
                    ConnectionState.Disconnected(
                        reason =
                            MqttException.ConnectionLost(
                                reasonCode = packet.reasonCode,
                                message = "Server initiated disconnect (${packet.reasonCode})",
                            ),
                    )
            }
        }
    }

    /** Emit a [ServerRedirect] if the broker's DISCONNECT names another server to use (§4.13). */
    private suspend fun announceRedirect(packet: Disconnect) {
        val isRedirect =
            packet.reasonCode == ReasonCode.USE_ANOTHER_SERVER ||
                packet.reasonCode == ReasonCode.SERVER_MOVED
        val serverRef = packet.properties.serverReference
        if (isRedirect && serverRef != null) {
            log.info(CONNECTION_LOG_TAG) {
                "Server redirect (${packet.reasonCode}): $serverRef"
            }
            events.serverRedirect.emit(
                ServerRedirect(
                    reasonCode = packet.reasonCode,
                    serverReference = serverRef,
                    permanent = packet.reasonCode == ReasonCode.SERVER_MOVED,
                ),
            )
        }
    }

    private suspend fun handleAuth(packet: Auth) {
        if (!version.supportsProperties) {
            // MQTT 3.1.1: AUTH packet does not exist
            protocolViolation("received AUTH packet in MQTT 3.1.1")
        } else {
            log.debug(CONNECTION_LOG_TAG) { "Received AUTH: reasonCode=${packet.reasonCode}" }
            events.authChallenges.emit(packet.toChallenge())
        }
    }
}

/** The [AuthChallenge] the application sees for an AUTH packet (§4.12). */
internal fun Auth.toChallenge(): AuthChallenge =
    AuthChallenge(
        reasonCode = reasonCode,
        authenticationMethod = properties.authenticationMethod,
        authenticationData = properties.authenticationData?.let { ByteString(it) },
    )
