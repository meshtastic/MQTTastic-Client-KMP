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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile

private const val MAX_REDIRECTS = 5

/**
 * The connection lifecycle behind [MqttClient]: at most one live [MqttConnection], the flows that
 * outlive it, redirect following, version fallback and auto-reconnect.
 */
internal class ClientSession(
    private val config: MqttConfig,
    scope: CoroutineScope,
    private val log: MqttLoggerInternal,
) {
    val events = ConnectionEvents()
    val subscriptions = SubscriptionRegistry(log)
    val connectionMutex = Mutex()

    @Volatile
    var transportFactory: (MqttEndpoint) -> MqttTransport = { endpoint ->
        (
            config.transportFactory ?: error(
                "No MqttTransportFactory configured. Add a transport module " +
                    "(e.g. org.meshtastic:mqtt-client-transport-tcp) and set transportFactory " +
                    "in the client config, e.g. transportFactory = TcpTransportFactory().",
            )
        ).create(endpoint)
    }

    @Volatile
    var connection: MqttConnection? = null

    @Volatile
    var currentEndpoint: MqttEndpoint? = null

    @Volatile
    var negotiatedProtocolVersion: MqttProtocolVersion = config.protocolVersion

    @Volatile
    var intentionalDisconnect = false

    @Volatile
    private var closed = false

    private val reconnector = Reconnector(this, config, scope, log)
    private val opener = ConnectionOpener(config, scope, log) { transportFactory }
    private val forwarder =
        ConnectionForwarder(
            scope,
            events,
            onDisconnected = {
                if (config.autoReconnect && !intentionalDisconnect) {
                    reconnector.start()
                }
            },
            onRedirect = ::handleServerRedirect,
        )

    suspend fun connect(endpoint: MqttEndpoint) {
        try {
            connectionMutex.withLock {
                check(!closed) { "Client has been closed and cannot be reused" }
                // Close any existing connection to prevent resource leaks
                connection?.let { existing ->
                    log.warn(CLIENT_LOG_TAG) { "Already connected — closing existing connection before reconnecting" }
                    try {
                        existing.disconnect()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (
                        _: Exception,
                    ) {
                        // Best-effort close of old connection
                    } finally {
                        forwarder.stop()
                        connection = null
                    }
                }

                log.info(CLIENT_LOG_TAG) { "Connecting to $endpoint" }
                intentionalDisconnect = false
                currentEndpoint = endpoint
                negotiatedProtocolVersion = config.protocolVersion
                connectWithRedirect(endpoint, redirectsRemaining = MAX_REDIRECTS)
            }
        } catch (e: MqttConnectionException) {
            throw failConnect(e)
        }
    }

    /** Record the failed connect as the client state and return the public exception for it. */
    private fun failConnect(error: MqttConnectionException): MqttException {
        val failure = error.toConnectException()
        // Forwarding hasn't started yet (connection==null on failure), so we own the state.
        events.state.value = ConnectionState.Disconnected(reason = failure)
        return failure
    }

    suspend fun disconnect() {
        connectionMutex.withLock {
            log.info(CLIENT_LOG_TAG) { "Disconnecting" }
            try {
                tearDown { it.disconnect() }
            } finally {
                log.info(CLIENT_LOG_TAG) { "Disconnected" }
            }
        }
    }

    /** Disconnect for good: no further [connect] is accepted. */
    suspend fun close() {
        closed = true
        connectionMutex.withLock { tearDown { it.disconnect() } }
    }

    /** Drop the connection without a DISCONNECT, so the broker publishes the Will Message (§3.1.2.5). */
    suspend fun abort() {
        connectionMutex.withLock { tearDown { it.abort() } }
    }

    /** Stop reconnecting, run [closeConnection] on the live connection if any, and reset to idle. The caller holds [connectionMutex]. */
    private suspend fun tearDown(closeConnection: suspend (MqttConnection) -> Unit) {
        intentionalDisconnect = true
        reconnector.cancel()
        try {
            connection?.let { closeConnection(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (
            _: Exception,
        ) {
            // Best-effort — the transport may already be closed
        } finally {
            forwarder.stop()
            connection = null
            events.state.value = ConnectionState.Disconnected.Idle
        }
    }

    /**
     * Close the connection a failed reconnect attempt published, without touching the reconnector.
     * The caller holds [connectionMutex] and the reconnect loop stays in charge of the next attempt.
     */
    suspend fun discardFailedAttempt() {
        forwarder.stop()
        try {
            connection?.disconnect()
        } catch (e: CancellationException) {
            throw e
        } catch (
            _: Exception,
        ) {
            // Best-effort - the transport may already be closed
        } finally {
            connection = null
        }
    }

    fun requireConnection(): MqttConnection {
        check(!closed) { "Client has been closed and cannot be reused" }
        return connection ?: error("Not connected")
    }

    /** Open a connection to [endpoint] at the negotiated protocol version, falling back to 3.1.1 if needed. */
    suspend fun connectInternal(endpoint: MqttEndpoint) {
        val opened = opener.open(endpoint, negotiatedProtocolVersion)
        // Only set after a successful connect — don't leave stale state on failure
        negotiatedProtocolVersion = opened.version
        connection = opened.connection
        forwarder.start(opened.connection)
        log.info(CLIENT_LOG_TAG) {
            if (opened.viaFallback) "Connected to $endpoint (MQTT 3.1.1 via fallback)" else "Connected to $endpoint"
        }
    }

    /**
     * Attempt connection with automatic redirect following (§4.13).
     *
     * If the broker responds with USE_ANOTHER_SERVER (0x9C) or SERVER_MOVED (0x9D)
     * and includes a Server Reference property, parse the reference and retry.
     */
    private suspend fun connectWithRedirect(
        endpoint: MqttEndpoint,
        redirectsRemaining: Int,
    ) {
        try {
            connectInternal(endpoint)
        } catch (e: MqttConnectionException) {
            val isRedirect =
                e.reasonCode == ReasonCode.USE_ANOTHER_SERVER ||
                    e.reasonCode == ReasonCode.SERVER_MOVED
            val ref = e.serverReference

            if (isRedirect && ref != null && redirectsRemaining > 0) {
                val newEndpoint =
                    try {
                        parseServerReference(ref, endpoint)
                    } catch (
                        parseErr: IllegalArgumentException,
                    ) {
                        log.error(CLIENT_LOG_TAG) { "Failed to parse server reference '$ref': ${parseErr.message}" }
                        throw e
                    }
                log.info(CLIENT_LOG_TAG) {
                    "Server redirect (${e.reasonCode}): following to $newEndpoint " +
                        "(${redirectsRemaining - 1} redirects remaining)"
                }
                currentEndpoint = newEndpoint
                connectWithRedirect(newEndpoint, redirectsRemaining - 1)
            } else {
                throw e
            }
        }
    }

    /**
     * Handle a server redirect received via DISCONNECT (§4.13).
     *
     * Parses the server reference, updates the current endpoint, and triggers
     * reconnection to the new broker address.
     */
    private suspend fun handleServerRedirect(redirect: ServerRedirect) {
        val currentEp = currentEndpoint
        val newEndpoint =
            currentEp?.let {
                try {
                    parseServerReference(redirect.serverReference, it)
                } catch (
                    e: IllegalArgumentException,
                ) {
                    log.error(CLIENT_LOG_TAG) { "Failed to parse redirect reference '${redirect.serverReference}': ${e.message}" }
                    null
                }
            }
        if (newEndpoint != null) {
            log.info(CLIENT_LOG_TAG) {
                "Handling server redirect (${redirect.reasonCode}): reconnecting to $newEndpoint"
            }
            currentEndpoint = newEndpoint
            if (config.autoReconnect && !intentionalDisconnect) {
                reconnector.start()
            }
        }
    }
}

/**
 * Wrap internal [MqttConnectionException] into the public [MqttException] hierarchy.
 *
 * The internal exception is deliberately not chained as the cause: its own cause and reason code
 * are carried over, and the internal type is not part of the public API.
 */
internal suspend inline fun wrapConnectionErrors(block: () -> Unit) {
    try {
        block()
    } catch (e: MqttConnectionException) {
        throw e.toOperationException()
    }
}
