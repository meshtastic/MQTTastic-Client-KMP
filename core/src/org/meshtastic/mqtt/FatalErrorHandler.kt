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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.meshtastic.mqtt.packet.Disconnect

/** Centralized fatal error handler: tear down resources and fail all pending waiters, once per connection. */
internal class FatalErrorHandler(
    private val writer: TransportWriter,
    private val acks: AckTracker,
    private val events: ConnectionEvents,
    private val version: MqttProtocolVersion,
    private val log: MqttLoggerInternal,
) {
    private val mutex = Mutex()
    private var handling = false

    /** Allow the next fatal error to be handled again, after a caller-initiated reset. */
    fun reset() {
        handling = false
    }

    suspend fun handle(
        reasonCode: ReasonCode = ReasonCode.UNSPECIFIED_ERROR,
        cause: Throwable? = null,
    ) {
        // Atomic guard against re-entrant/concurrent calls
        mutex.withLock {
            if (handling) return
            handling = true
        }

        // Coerce the cause to a public MqttException to derive the reason code and reason value.
        val mappedReason: MqttException? = cause?.toMqttException(defaultReasonCode = reasonCode)
        // Prefer the explicit reasonCode argument; fall back to the cause's reasonCode if present.
        val effectiveReasonCode =
            if (reasonCode == ReasonCode.UNSPECIFIED_ERROR && mappedReason != null) {
                mappedReason.reasonCode
            } else {
                reasonCode
            }

        log.error(CONNECTION_LOG_TAG) { "Fatal error — tearing down connection" }
        try {
            // §4.13: MQTT 5.0 announces the reason before closing; 3.1.1 has no DISCONNECT
            // reason code, so it just closes.
            writer.shutdown(
                disconnect = if (version.supportsProperties) Disconnect(reasonCode = effectiveReasonCode) else null,
            )
        } catch (
            _: Exception,
        ) {
            // Best-effort teardown — the transport may already be broken
        }
        // Use NonCancellable to ensure cleanup completes even when the calling job
        // (read loop or keepalive) was cancelled by the shutdown above.
        withContext(NonCancellable) {
            acks.failAll()
            val reason =
                mappedReason
                    ?: MqttException.ConnectionLost(
                        reasonCode = effectiveReasonCode,
                        message = "Connection lost (${effectiveReasonCode.name})",
                    )
            events.state.value = ConnectionState.Disconnected(reason = reason)
        }
    }
}
