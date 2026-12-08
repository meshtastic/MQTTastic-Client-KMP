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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.meshtastic.mqtt.packet.MqttPacket

/** Pending outbound acknowledgements and inbound QoS 2 state for one connection, guarded by one mutex. */
internal class AckTracker {
    private val mutex = Mutex()
    private val pendingAcks = mutableMapOf<Int, CompletableDeferred<MqttPacket>>()
    private val inboundQos2PacketIds = mutableSetOf<Int>()

    // QoS 2 inbound: store resolved messages until PUBREL arrives (§4.3.3)
    private val pendingQos2Messages = mutableMapOf<Int, MqttMessage>()

    /** Register a pending ack deferred for the given packet ID. */
    suspend fun register(
        packetId: Int,
        deferred: CompletableDeferred<MqttPacket>,
    ) {
        mutex.withLock { pendingAcks[packetId] = deferred }
    }

    /** Remove a pending ack for the given packet ID. */
    suspend fun remove(packetId: Int) {
        mutex.withLock { pendingAcks.remove(packetId) }
    }

    /** Complete a pending ack if one exists for the given packet ID. */
    suspend fun complete(
        packetId: Int,
        packet: MqttPacket,
    ) {
        mutex.withLock { pendingAcks[packetId]?.complete(packet) }
    }

    /** Complete all pending ACK deferreds exceptionally so callers don't hang. */
    suspend fun failAll() {
        val error = MqttConnectionException(ReasonCode.UNSPECIFIED_ERROR, "Connection lost")
        mutex.withLock {
            pendingAcks.values.forEach { it.completeExceptionally(error) }
            pendingAcks.clear()
        }
    }

    /** Record an inbound QoS 2 packet ID; returns `true` if it was already seen (§4.3.3). */
    suspend fun isDuplicateInboundQos2(packetId: Int): Boolean = mutex.withLock { !inboundQos2PacketIds.add(packetId) }

    suspend fun storeInboundQos2(
        packetId: Int,
        message: MqttMessage,
    ) {
        mutex.withLock { pendingQos2Messages[packetId] = message }
    }

    /** Forget an inbound QoS 2 packet ID and return the message stored for it, if any. */
    suspend fun releaseInboundQos2(packetId: Int): MqttMessage? =
        mutex.withLock {
            inboundQos2PacketIds.remove(packetId)
            pendingQos2Messages.remove(packetId)
        }

    suspend fun clearInboundQos2() {
        mutex.withLock {
            inboundQos2PacketIds.clear()
            pendingQos2Messages.clear()
        }
    }
}

/**
 * Wait up to [MqttConnection.ACK_TIMEOUT_MS] for [deferred] and require it to be a [T], named [expected] in the error.
 *
 * A timeout throws [MqttConnectionException], never [kotlinx.coroutines.TimeoutCancellationException], which a
 * caller's coroutine would treat as its own cancellation.
 */
internal suspend inline fun <reified T : MqttPacket> awaitAck(
    deferred: CompletableDeferred<MqttPacket>,
    packetId: Int,
    expected: String,
): T {
    val packet =
        withTimeoutOrNull(MqttConnection.ACK_TIMEOUT_MS) { deferred.await() }
            ?: throw MqttConnectionException(
                ReasonCode.UNSPECIFIED_ERROR,
                "Timed out waiting for $expected for packetId=$packetId after ${MqttConnection.ACK_TIMEOUT_MS}ms",
            )
    return packet as? T
        ?: throw MqttConnectionException(
            ReasonCode.PROTOCOL_ERROR,
            "Expected $expected for packetId=$packetId",
        )
}
