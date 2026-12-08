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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Semaphore
import org.meshtastic.mqtt.packet.MqttPacket
import org.meshtastic.mqtt.packet.MqttProperties
import org.meshtastic.mqtt.packet.PacketIdAllocator
import org.meshtastic.mqtt.packet.PubAck
import org.meshtastic.mqtt.packet.PubComp
import org.meshtastic.mqtt.packet.PubRec
import org.meshtastic.mqtt.packet.PubRel
import org.meshtastic.mqtt.packet.Publish
import org.meshtastic.mqtt.packet.REASON_CODE_FAILURE_THRESHOLD
import org.meshtastic.mqtt.packet.SubAck
import org.meshtastic.mqtt.packet.Subscribe
import org.meshtastic.mqtt.packet.Subscription
import org.meshtastic.mqtt.packet.UnsubAck
import org.meshtastic.mqtt.packet.Unsubscribe

/** The client-initiated request/acknowledge flows: QoS 0/1/2 publish, subscribe and unsubscribe (§4.3, §3.8-3.11). */
internal class OutboundFlows(
    private val writer: TransportWriter,
    private val acks: AckTracker,
    private val log: MqttLoggerInternal,
) {
    private val packetIdAllocator = PacketIdAllocator()

    /** Flow control — limits concurrent in-flight QoS 1/2 publishes to the server's Receive Maximum (§3.3.4). */
    var inflightSemaphore: Semaphore? = null

    /**
     * Send one packet of a client operation, mapping a transport failure to [MqttConnectionException] with the
     * transport error as its cause. A packet over the server's Maximum Packet Size stays an [IllegalArgumentException].
     */
    private suspend fun sendOperation(packet: MqttPacket) {
        val failure =
            try {
                writer.send(packet)
                return
            } catch (
                // MqttTransport documents no exceptions: any send failure on an operation is a lost connection.
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                e
            }
        throw when (failure) {
            is CancellationException, is IllegalArgumentException -> {
                failure
            }

            else -> {
                MqttConnectionException(ReasonCode.UNSPECIFIED_ERROR, "Failed to send ${packet.packetType}: ${failure.message}", failure)
            }
        }
    }

    /** Release every packet ID, after a caller-initiated clean-start reset. */
    suspend fun resetPacketIds() {
        packetIdAllocator.reset()
    }

    /** Send an already-resolved PUBLISH at the message's QoS; returns the ack reason code, or `null` for QoS 0. */
    suspend fun publish(
        message: MqttMessage,
        resolvedTopic: String,
        resolvedProperties: MqttProperties,
    ): ReasonCode? =
        when (message.qos) {
            QoS.AT_MOST_ONCE -> {
                log.debug(CONNECTION_LOG_TAG) { "Sending PUBLISH QoS 0 to '${message.topic}'" }
                sendOperation(
                    Publish(
                        topicName = resolvedTopic,
                        payload = message.payload.toByteArray(),
                        qos = QoS.AT_MOST_ONCE,
                        retain = message.retain,
                        properties = resolvedProperties,
                    ),
                )
                null
            }

            QoS.AT_LEAST_ONCE -> {
                log.debug(CONNECTION_LOG_TAG) { "Sending PUBLISH QoS 1 to '${message.topic}'" }
                publishQos1(message, resolvedTopic, resolvedProperties)
            }

            QoS.EXACTLY_ONCE -> {
                log.debug(CONNECTION_LOG_TAG) { "Sending PUBLISH QoS 2 to '${message.topic}'" }
                publishQos2(message, resolvedTopic, resolvedProperties)
            }
        }

    private suspend fun publishQos1(
        message: MqttMessage,
        resolvedTopic: String,
        publishProperties: MqttProperties,
    ): ReasonCode {
        val sem = inflightSemaphore
        sem?.acquire()
        try {
            val packetId = packetIdAllocator.allocate()
            val deferred = CompletableDeferred<MqttPacket>()
            acks.register(packetId, deferred)

            try {
                log.debug(CONNECTION_LOG_TAG) { "QoS 1 PUBLISH packetId=$packetId to '$resolvedTopic'" }
                sendOperation(
                    Publish(
                        topicName = resolvedTopic,
                        payload = message.payload.toByteArray(),
                        qos = QoS.AT_LEAST_ONCE,
                        retain = message.retain,
                        packetIdentifier = packetId,
                        properties = publishProperties,
                    ),
                )

                val ack = awaitAck<PubAck>(deferred, packetId, "PUBACK")
                log.debug(CONNECTION_LOG_TAG) { "Received PUBACK packetId=$packetId reasonCode=${ack.reasonCode}" }
                return ack.reasonCode
            } finally {
                acks.remove(packetId)
                packetIdAllocator.release(packetId)
            }
        } finally {
            sem?.release()
        }
    }

    private suspend fun publishQos2(
        message: MqttMessage,
        resolvedTopic: String,
        publishProperties: MqttProperties,
    ): ReasonCode {
        val sem = inflightSemaphore
        sem?.acquire()
        try {
            val packetId = packetIdAllocator.allocate()
            val pubRecDeferred = CompletableDeferred<MqttPacket>()
            acks.register(packetId, pubRecDeferred)

            try {
                log.debug(CONNECTION_LOG_TAG) { "QoS 2 PUBLISH packetId=$packetId to '$resolvedTopic'" }
                sendOperation(
                    Publish(
                        topicName = resolvedTopic,
                        payload = message.payload.toByteArray(),
                        qos = QoS.EXACTLY_ONCE,
                        retain = message.retain,
                        packetIdentifier = packetId,
                        properties = publishProperties,
                    ),
                )

                // Step 1: Wait for PUBREC
                val pubRec = awaitAck<PubRec>(pubRecDeferred, packetId, "PUBREC")
                log.debug(CONNECTION_LOG_TAG) { "QoS 2 received PUBREC packetId=$packetId reasonCode=${pubRec.reasonCode}" }
                acks.remove(packetId)

                // §4.3.3: If PUBREC reason code >= 0x80, MUST NOT send PUBREL
                return if (pubRec.reasonCode.value >= REASON_CODE_FAILURE_THRESHOLD) {
                    log.warn(CONNECTION_LOG_TAG) { "QoS 2 PUBREC error packetId=$packetId: ${pubRec.reasonCode}" }
                    pubRec.reasonCode
                } else {
                    completeQos2(packetId)
                }
            } finally {
                acks.remove(packetId)
                packetIdAllocator.release(packetId)
            }
        } finally {
            sem?.release()
        }
    }

    /** Step 2 of the QoS 2 handshake: send PUBREL and wait for PUBCOMP. */
    private suspend fun completeQos2(packetId: Int): ReasonCode {
        val pubCompDeferred = CompletableDeferred<MqttPacket>()
        acks.register(packetId, pubCompDeferred)
        log.debug(CONNECTION_LOG_TAG) { "QoS 2 sending PUBREL packetId=$packetId" }
        sendOperation(PubRel(packetIdentifier = packetId))

        val pubComp = awaitAck<PubComp>(pubCompDeferred, packetId, "PUBCOMP")
        log.debug(CONNECTION_LOG_TAG) { "QoS 2 received PUBCOMP packetId=$packetId reasonCode=${pubComp.reasonCode}" }
        return pubComp.reasonCode
    }

    /** Send SUBSCRIBE and await the correlated SUBACK (§3.8, §3.9). */
    suspend fun subscribe(
        subscriptions: List<Subscription>,
        properties: MqttProperties,
    ): SubAck {
        val packetId = packetIdAllocator.allocate()
        val deferred = CompletableDeferred<MqttPacket>()
        acks.register(packetId, deferred)

        try {
            log.debug(CONNECTION_LOG_TAG) {
                "Sending SUBSCRIBE packetId=$packetId filters=${subscriptions.map { it.topicFilter }}"
            }
            sendOperation(
                Subscribe(
                    packetIdentifier = packetId,
                    subscriptions = subscriptions,
                    properties = properties,
                ),
            )

            val ack = awaitAck<SubAck>(deferred, packetId, "SUBACK")
            log.debug(CONNECTION_LOG_TAG) { "Received SUBACK packetId=$packetId reasonCodes=${ack.reasonCodes}" }
            return ack
        } finally {
            acks.remove(packetId)
            packetIdAllocator.release(packetId)
        }
    }

    /** Send UNSUBSCRIBE and await the correlated UNSUBACK (§3.10, §3.11). */
    suspend fun unsubscribe(
        topicFilters: List<String>,
        properties: MqttProperties,
    ): UnsubAck {
        val packetId = packetIdAllocator.allocate()
        val deferred = CompletableDeferred<MqttPacket>()
        acks.register(packetId, deferred)

        try {
            log.debug(CONNECTION_LOG_TAG) { "Sending UNSUBSCRIBE packetId=$packetId filters=$topicFilters" }
            sendOperation(
                Unsubscribe(
                    packetIdentifier = packetId,
                    topicFilters = topicFilters,
                    properties = properties,
                ),
            )

            val ack = awaitAck<UnsubAck>(deferred, packetId, "UNSUBACK")
            log.debug(CONNECTION_LOG_TAG) { "Received UNSUBACK packetId=$packetId" }
            return ack
        } finally {
            acks.remove(packetId)
            packetIdAllocator.release(packetId)
        }
    }
}
