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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import org.meshtastic.mqtt.packet.MqttProperties

/** How one reconnect attempt ended. */
private sealed interface ReconnectOutcome {
    /** The client reconnected, or was told to stop: no further attempts. */
    data object Done : ReconnectOutcome

    data class Failed(
        val error: MqttException,
        val cause: Exception,
    ) : ReconnectOutcome
}

/** Mutable bookkeeping for one reconnect run. */
private class Backoff(
    var delayMs: Long,
    var attempts: Int = 0,
    var lastError: MqttException?,
)

/** The reconnect backoff loop: retries [ClientSession.connectInternal], then replays subscriptions. */
internal class Reconnector(
    private val session: ClientSession,
    private val config: MqttConfig,
    private val scope: CoroutineScope,
    private val log: MqttLoggerInternal,
) {
    private var job: Job? = null

    fun cancel() {
        job?.cancel()
        job = null
    }

    suspend fun start() {
        session.connectionMutex.withLock {
            if (job?.isActive != true) {
                job = scope.launch { run() }
            }
        }
    }

    // The backoff loop, its attempt bookkeeping, and the resubscribe-on-success step form a
    // single retry policy.
    private suspend fun run() {
        // Carry forward the cause from the just-observed Disconnected state, if any.
        val backoff =
            Backoff(
                delayMs = config.reconnectBaseDelayMs,
                lastError = (session.events.state.value as? ConnectionState.Disconnected)?.reason,
            )
        session.events.state.value = ConnectionState.Reconnecting(attempt = backoff.attempts, lastError = backoff.lastError)

        log.warn(CLIENT_LOG_TAG) { "Connection lost, starting reconnect" }

        var continuing = true
        while (continuing && currentCoroutineContext().isActive && !session.intentionalDisconnect) {
            continuing = step(backoff)
        }
    }

    /** One pass of the policy; returns `true` if another attempt should follow. */
    private suspend fun step(backoff: Backoff): Boolean {
        // Read endpoint each attempt to honor mid-flight redirects
        val endpoint = session.currentEndpoint
        val exhausted = config.maxReconnectAttempts > 0 && backoff.attempts >= config.maxReconnectAttempts
        return when {
            exhausted -> {
                // Enforce max reconnect attempts if configured
                log.error(CLIENT_LOG_TAG) {
                    "Max reconnect attempts (${backoff.attempts}) exhausted — giving up"
                }
                session.events.state.value = ConnectionState.Disconnected(reason = backoff.lastError)
                false
            }

            endpoint == null -> {
                false
            }

            else -> {
                retry(endpoint, backoff)
            }
        }
    }

    private suspend fun retry(
        endpoint: MqttEndpoint,
        backoff: Backoff,
    ): Boolean {
        log.debug(CLIENT_LOG_TAG) { "Reconnecting to $endpoint in ${backoff.delayMs}ms" }
        delay(backoff.delayMs)
        return when (val outcome = attempt(endpoint)) {
            ReconnectOutcome.Done -> false
            is ReconnectOutcome.Failed -> recordFailure(outcome, backoff)
        }
    }

    private fun recordFailure(
        outcome: ReconnectOutcome.Failed,
        backoff: Backoff,
    ): Boolean {
        backoff.attempts++
        backoff.lastError = outcome.error
        val events = session.events

        // Non-retriable rejections: stop immediately (§3.2.2.2)
        return if (outcome.error is MqttException.ConnectionRejected) {
            log.error(CLIENT_LOG_TAG) {
                "Connection permanently rejected (${outcome.error.reasonCode}), stopping reconnect"
            }
            events.state.value = ConnectionState.Disconnected(reason = outcome.error)
            false
        } else {
            log.warn(CLIENT_LOG_TAG, throwable = outcome.cause) { "Reconnect attempt ${backoff.attempts} failed" }
            events.state.value = ConnectionState.Reconnecting(attempt = backoff.attempts, lastError = outcome.error)
            backoff.delayMs = (backoff.delayMs * 2).coerceAtMost(config.reconnectMaxDelayMs)
            true
        }
    }

    private suspend fun attempt(endpoint: MqttEndpoint): ReconnectOutcome =
        try {
            val reconnected =
                session.connectionMutex.withLock {
                    val proceed = !session.intentionalDisconnect
                    if (proceed) {
                        session.connectInternal(endpoint)
                        resubscribeOrDiscard()
                    }
                    proceed
                }
            if (reconnected) {
                log.info(CLIENT_LOG_TAG) { "Reconnected to $endpoint" }
                job = null
            }
            ReconnectOutcome.Done
        } catch (
            _: CancellationException,
        ) {
            ReconnectOutcome.Done
        } catch (
            // An attempt runs the user's transport factory, the 3.1.1 fallback and the resubscribe: any failure is
            // retried, not thrown out of the reconnect loop.
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            ReconnectOutcome.Failed(e.toMqttException(), e)
        }

    /** connectInternal already published the connection, so a failed resubscribe must close it before the retry. */
    private suspend fun resubscribeOrDiscard() {
        val failure =
            try {
                resubscribe()
                return
            } catch (
                // Whatever fails the resubscribe, the half-open connection is closed before the attempt is retried.
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                e
            }
        if (failure !is CancellationException) session.discardFailedAttempt()
        throw failure
    }

    /**
     * Replay the granted subscriptions after a reconnect.
     *
     * A refusal here drops the filter and logs it rather than raising
     * [MqttException.SubscriptionRefused], unlike a client `subscribe`: this runs inside the
     * reconnect loop, where a throw counts the whole attempt as failed and retries it. A broker
     * that has started refusing one filter would then cost the client every other subscription it
     * just re-established, on a backoff, for ever.
     */
    private suspend fun resubscribe() {
        val subs = session.subscriptions.snapshot()
        if (subs.isNotEmpty()) {
            val subAck = session.connection?.subscribe(subs, MqttProperties.EMPTY)
            if (subAck != null) {
                session.subscriptions.dropRefused(subs, subAck)
            }
        }
    }
}
