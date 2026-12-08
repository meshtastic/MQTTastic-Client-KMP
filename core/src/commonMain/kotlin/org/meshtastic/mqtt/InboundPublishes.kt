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

import kotlinx.io.bytestring.ByteString
import org.meshtastic.mqtt.packet.PubAck
import org.meshtastic.mqtt.packet.PubComp
import org.meshtastic.mqtt.packet.PubRec
import org.meshtastic.mqtt.packet.PubRel
import org.meshtastic.mqtt.packet.Publish
import org.meshtastic.mqtt.packet.REASON_CODE_FAILURE_THRESHOLD

/** Delivery of inbound PUBLISH packets and the QoS 1/2 acknowledgements the broker expects back (§4.3). */
internal class InboundPublishes(
    private val events: ConnectionEvents,
    private val acks: AckTracker,
    private val aliases: TopicAliases,
    private val writer: TransportWriter,
    private val log: MqttLoggerInternal,
) {
    suspend fun handlePubRel(packet: PubRel) {
        log.debug(CONNECTION_LOG_TAG) { "Received PUBREL packetId=${packet.packetIdentifier}" }
        val deferredMessage = acks.releaseInboundQos2(packet.packetIdentifier)
        // §3.7.2.1: PACKET_IDENTIFIER_NOT_FOUND if we don't recognize this ID
        val pubCompReasonCode =
            if (deferredMessage != null) {
                ReasonCode.SUCCESS
            } else {
                ReasonCode.PACKET_IDENTIFIER_NOT_FOUND
            }
        writer.send(
            PubComp(
                packetIdentifier = packet.packetIdentifier,
                reasonCode = pubCompReasonCode,
            ),
        )
        // §3.6.2.1: Only deliver message if PUBREL reason code indicates success
        if (deferredMessage != null && packet.reasonCode.value < REASON_CODE_FAILURE_THRESHOLD) {
            events.incomingMessages.emit(deferredMessage)
        } else if (deferredMessage == null) {
            log.warn(CONNECTION_LOG_TAG) {
                "PUBREL for unknown packetId=${packet.packetIdentifier} — no stored message"
            }
        } else {
            log.warn(CONNECTION_LOG_TAG) {
                "PUBREL error for packetId=${packet.packetIdentifier}: " +
                    "${packet.reasonCode} — discarding message"
            }
        }
    }

    /**
     * Handle an incoming PUBLISH packet: resolve topic aliases, send QoS acks, emit the message.
     *
     * For QoS 2, the message is stored and NOT emitted until PUBREL is received (§4.3.3).
     * This ensures exactly-once delivery semantics — the message is only delivered to the
     * application after the sender has committed (PUBREL).
     */
    suspend fun handleIncomingPublish(packet: Publish) {
        // QoS 2 duplicate suppression — track packet IDs to prevent double delivery (§4.3.3)
        val packetId = packet.packetIdentifier
        if (packet.qos == QoS.EXACTLY_ONCE && packetId != null && acks.isDuplicateInboundQos2(packetId)) {
            log.debug(CONNECTION_LOG_TAG) {
                "QoS 2 duplicate PUBLISH packetId=$packetId, resending PUBREC"
            }
            writer.send(PubRec(packetIdentifier = packetId))
        } else {
            deliver(packet)
        }
    }

    private suspend fun deliver(packet: Publish) {
        val resolvedTopic = aliases.resolveInbound(packet)
        log.debug(CONNECTION_LOG_TAG) {
            "Incoming PUBLISH topic='$resolvedTopic' qos=${packet.qos} retain=${packet.retain}" +
                (packet.packetIdentifier?.let { " packetId=$it" } ?: "")
        }

        val message =
            MqttMessage(
                topic = resolvedTopic,
                payload = ByteString(packet.payload),
                qos = packet.qos,
                retain = packet.retain,
                properties = packet.properties.toPublishProperties(),
            )

        when (packet.qos) {
            QoS.AT_MOST_ONCE -> {
                events.incomingMessages.emit(message)
            }

            QoS.AT_LEAST_ONCE -> {
                // Send PUBACK before emitting to prevent slow consumers from stalling ACKs
                packet.packetIdentifier?.let { writer.send(PubAck(packetIdentifier = it)) }
                events.incomingMessages.emit(message)
            }

            QoS.EXACTLY_ONCE -> {
                // §4.3.3: Send PUBREC but defer delivery until PUBREL arrives.
                // Store the resolved message so topic alias state can't change under us.
                packet.packetIdentifier?.let { packetId ->
                    acks.storeInboundQos2(packetId, message)
                    writer.send(PubRec(packetIdentifier = packetId))
                }
            }
        }
    }
}
