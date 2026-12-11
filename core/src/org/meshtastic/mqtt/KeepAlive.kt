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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.meshtastic.mqtt.packet.PingReq
import kotlin.concurrent.Volatile
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The keepalive timer per §3.1.2.10.
 *
 * Sends PINGREQ every `keepAliveSeconds * 0.75` seconds if no other packet was sent within that
 * interval, and treats a missing PINGRESP within the keepalive period as a dead connection.
 */
internal class KeepAlive(
    private val scope: CoroutineScope,
    private val transport: MqttTransport,
    private val writer: TransportWriter,
    private val fatal: FatalErrorHandler,
    private val log: MqttLoggerInternal,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    @Volatile
    private var awaitingPingResp = false
    private var pingSentMark: TimeMark = timeSource.markNow()

    /** Note that the broker answered a PINGREQ. */
    fun pongReceived() {
        awaitingPingResp = false
    }

    /** Forget any PINGREQ still waiting for an answer, after a caller-initiated reset. */
    fun reset() {
        awaitingPingResp = false
    }

    /**
     * Start the timer for [keepAliveSeconds] (the effective value, honoring Server Keep Alive from
     * CONNACK, §3.2.2.3.14); returns `null` when keepalive is disabled.
     */
    fun start(keepAliveSeconds: Int): Job? =
        if (keepAliveSeconds <= 0) {
            null
        } else {
            val intervalMs = (keepAliveSeconds * MqttConnection.KEEPALIVE_FACTOR).toLong()
            val deadlineMs = keepAliveSeconds * MqttConnection.MILLIS_PER_SECOND.toLong()
            log.debug(CONNECTION_LOG_TAG) { "Keepalive started: interval=${intervalMs}ms, deadline=${deadlineMs}ms" }
            scope.launch { loop(intervalMs, deadlineMs) }
        }

    private suspend fun CoroutineScope.loop(
        intervalMs: Long,
        deadlineMs: Long,
    ) {
        try {
            while (isActive && transport.isConnected) {
                delay(intervalMs)
                if (pingTimedOut(deadlineMs)) {
                    fatal.handle()
                    return
                }
                sendPingIfIdle(intervalMs)
            }
        } catch (
            _: kotlin.coroutines.cancellation.CancellationException,
        ) {
            // Job was cancelled — expected during disconnect
        } catch (
            // Last resort for the keepalive loop: a PINGREQ goes through the transport and the encoder, and anything
            // that escapes would stop pings while the client stays Connected.
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            if (isActive) {
                log.error(CONNECTION_LOG_TAG, throwable = e) { "Keepalive error: ${e.message}" }
                fatal.handle()
            }
        }
    }

    /**
     * Check for PINGRESP timeout — dead connection. Fires if PINGRESP was not received within
     * keepAliveSeconds after PINGREQ.
     */
    private fun pingTimedOut(deadlineMs: Long): Boolean {
        val pingElapsedMs = pingSentMark.elapsedNow().inWholeMilliseconds
        val timedOut = awaitingPingResp && pingElapsedMs >= deadlineMs
        if (timedOut) {
            log.warn(CONNECTION_LOG_TAG) {
                "PINGRESP timeout (${pingElapsedMs}ms since PINGREQ) — connection assumed dead"
            }
        }
        return timedOut
    }

    /**
     * Only send PINGREQ if we're not already awaiting a PINGRESP. Otherwise pingSentMark would
     * keep resetting and the timeout could never fire (interval < deadline, always).
     */
    private suspend fun sendPingIfIdle(intervalMs: Long) {
        if (!awaitingPingResp) {
            val elapsedMs = writer.millisSinceLastSend()
            if (elapsedMs >= intervalMs) {
                log.trace(CONNECTION_LOG_TAG) { "Sending PINGREQ (${elapsedMs}ms since last send)" }
                awaitingPingResp = true
                pingSentMark = timeSource.markNow()
                writer.send(PingReq)
            }
        }
    }
}
