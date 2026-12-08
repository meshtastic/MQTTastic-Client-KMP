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
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.io.bytestring.ByteString
import org.meshtastic.mqtt.packet.Auth
import org.meshtastic.mqtt.packet.ConnAck
import org.meshtastic.mqtt.packet.Disconnect
import org.meshtastic.mqtt.packet.MqttProperties
import org.meshtastic.mqtt.packet.SubAck
import org.meshtastic.mqtt.packet.Subscription
import org.meshtastic.mqtt.packet.UnsubAck
import kotlin.time.TimeSource

/**
 * Represents an authentication challenge received from the broker during enhanced authentication (§4.12).
 *
 * @property reasonCode The reason code from the AUTH packet.
 * @property authenticationMethod The authentication method in use.
 * @property authenticationData The challenge data from the broker.
 */
public data class AuthChallenge(
    val reasonCode: ReasonCode,
    val authenticationMethod: String?,
    val authenticationData: ByteString?,
)

/**
 * Internal connection manager implementing the MQTT 5.0 client state machine.
 *
 * Manages the full connection lifecycle: CONNECT/CONNACK handshake, keepalive via PINGREQ/PINGRESP,
 * background read loop, QoS 0/1/2 publish flows, subscribe/unsubscribe, and graceful disconnect.
 * Each concern is its own collaborator ([Handshake], [TransportWriter], [KeepAlive],
 * [InboundPipeline], [OutboundFlows], [TopicAliases], [AckTracker], [ServerCapabilities]); this class
 * wires them together and exposes the lifecycle and request API.
 *
 * Supports advanced MQTT 5.0 features:
 * - **Topic Aliases** — bidirectional client↔server alias mapping (§3.3.2.3.4)
 * - **Flow Control** — semaphore-based Receive Maximum enforcement (§3.3.4)
 * - **Enhanced Authentication** — AUTH packet challenge/response flow (§4.12)
 * - **Server Redirect** — Server Reference handling in CONNACK/DISCONNECT (§4.13)
 *
 * Not part of the public API — consumers use [MqttClient] instead.
 *
 * @param transport The byte-level transport to use for sending/receiving packets.
 * @param config Client configuration mapping to CONNECT packet fields (§3.1).
 * @param scope Coroutine scope for background jobs (read loop, keepalive).
 */
internal class MqttConnection(
    private val transport: MqttTransport,
    private val config: MqttConfig,
    scope: CoroutineScope,
    private val log: MqttLoggerInternal = MqttLoggerInternal.NOOP,
    timeSource: TimeSource = TimeSource.Monotonic,
) {
    /** The MQTT protocol version for this connection. */
    private val version: MqttProtocolVersion = config.protocolVersion

    private val events = ConnectionEvents()
    private val env = ConnectionEnv(scope, transport, config, log, events)
    private val capabilities = ServerCapabilities(log)
    private val writer = TransportWriter(transport, version, capabilities, log, timeSource)
    private val acks = AckTracker()
    private val aliases = TopicAliases(config, capabilities)
    private val flows = OutboundFlows(writer, acks, log)
    private val fatal = FatalErrorHandler(writer, acks, events, version, log)
    private val keepAlive = KeepAlive(scope, transport, writer, fatal, log, timeSource)
    private val inbound =
        InboundPipeline(
            env,
            acks,
            InboundPublishes(events, acks, aliases, writer, log),
            writer,
            keepAlive,
            fatal,
        )
    private val handshake = Handshake(env, writer, capabilities, flows, inbound, keepAlive)

    /** Observable connection state. */
    val connectionState: StateFlow<ConnectionState> = events.state.asStateFlow()

    /** Flow of incoming PUBLISH messages received from the broker. */
    val incomingMessages: SharedFlow<MqttMessage> = events.incomingMessages.asSharedFlow()

    /** Flow of authentication challenges from the broker during enhanced auth (§4.12). */
    val authChallenges: SharedFlow<AuthChallenge> = events.authChallenges.asSharedFlow()

    /** Emitted when the broker sends a DISCONNECT with server redirect reason code (§4.13). */
    val serverRedirect: SharedFlow<ServerRedirect> = events.serverRedirect.asSharedFlow()

    /**
     * Establish an MQTT 5.0 connection to the broker.
     *
     * Performs the CONNECT/CONNACK handshake per §3.1/§3.2, then starts the background
     * read loop and keepalive timer.
     *
     * @param endpoint Broker endpoint (TCP or WebSocket).
     * @return The CONNACK packet from the broker.
     * @throws MqttConnectionException if the broker rejects the connection.
     */
    suspend fun connect(endpoint: MqttEndpoint): ConnAck {
        events.state.value = ConnectionState.Connecting
        try {
            return handshake.establish(endpoint)
        } catch (
            // Every handshake exception, from the transport or the CONNACK checks, is mapped to the caller's exception
            // and releases the socket.
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            throw handshake.failureFor(e)
        }
    }

    /**
     * Gracefully disconnect from the broker per §3.14.
     *
     * Stops keepalive and read loop, sends a DISCONNECT packet, then closes the transport.
     */
    suspend fun disconnect(reasonCode: ReasonCode = ReasonCode.SUCCESS) {
        log.debug(CONNECTION_LOG_TAG) { "Disconnecting with reasonCode=$reasonCode" }
        acks.failAll()

        try {
            if (transport.isConnected) {
                // MQTT 3.1.1: DISCONNECT has no variable header/payload — always send empty
                // MQTT 5.0: send with reason code and optional properties
                writer.shutdown(Disconnect(reasonCode = reasonCode))
            } else {
                writer.shutdown()
            }
        } finally {
            resetConnectionState()
        }
    }

    /**
     * Abort the connection without sending a DISCONNECT packet.
     *
     * This triggers the broker to publish the client's Will Message (§3.1.2.5),
     * since an abrupt close without a clean DISCONNECT is treated as an unexpected
     * disconnection. Used for testing and force-close scenarios.
     */
    suspend fun abort() {
        log.debug(CONNECTION_LOG_TAG) { "Aborting connection (no DISCONNECT)" }
        acks.failAll()

        try {
            writer.shutdown()
        } finally {
            resetConnectionState()
        }
    }

    private suspend fun resetConnectionState() {
        // Caller-initiated graceful disconnect — no failure reason.
        events.state.value = ConnectionState.Disconnected.Idle
        if (config.cleanStart) {
            flows.resetPacketIds()
        }
        aliases.reset()
        acks.clearInboundQos2()
        flows.inflightSemaphore = null
        keepAlive.reset()
        fatal.reset()
        // Server capabilities return to defaults — they will be restored from CONNACK on reconnect
        capabilities.resetNegotiated()
        log.debug(CONNECTION_LOG_TAG) { "Connection state reset" }
    }

    /**
     * Publish a message to the broker.
     *
     * - **QoS 0**: Fire-and-forget, returns `null`.
     * - **QoS 1**: Waits for PUBACK, returns the reason code.
     * - **QoS 2**: Full 4-step handshake (PUBLISH → PUBREC → PUBREL → PUBCOMP), returns the reason code.
     *
     * @param message The message to publish.
     * @return Reason code from the acknowledgement, or `null` for QoS 0.
     */
    suspend fun publish(message: MqttMessage): ReasonCode? {
        check(events.state.value is ConnectionState.Connected) { "Not connected" }
        capabilities.requirePublishable(message)

        val publishProperties = if (version.supportsProperties) message.properties.toWireProperties() else MqttProperties.EMPTY
        val (resolvedTopic, resolvedProperties) =
            if (version.supportsProperties) {
                aliases.applyOutbound(message.topic, publishProperties)
            } else {
                message.topic to MqttProperties.EMPTY
            }

        return flows.publish(message, resolvedTopic, resolvedProperties)
    }

    /**
     * Subscribe to one or more topic filters per §3.8.
     *
     * @param subscriptions List of topic subscriptions with QoS and options.
     * @param properties Optional MQTT 5.0 properties for the SUBSCRIBE packet.
     * @return The SUBACK packet from the broker.
     */
    suspend fun subscribe(
        subscriptions: List<Subscription>,
        properties: MqttProperties = MqttProperties.EMPTY,
    ): SubAck {
        check(events.state.value is ConnectionState.Connected) { "Not connected" }

        if (version.supportsProperties) {
            capabilities.requireSubscribable(subscriptions, properties)
        } else {
            requireV311Subscribable(subscriptions, properties)
        }

        return flows.subscribe(subscriptions, properties)
    }

    /**
     * Unsubscribe from one or more topic filters per §3.10.
     *
     * @param topicFilters List of topic filters to unsubscribe from.
     * @param properties Optional MQTT 5.0 properties for the UNSUBSCRIBE packet.
     * @return The UNSUBACK packet from the broker.
     */
    suspend fun unsubscribe(
        topicFilters: List<String>,
        properties: MqttProperties = MqttProperties.EMPTY,
    ): UnsubAck {
        check(events.state.value is ConnectionState.Connected) { "Not connected" }
        return flows.unsubscribe(topicFilters, properties)
    }

    /**
     * Send an AUTH response to the broker during enhanced authentication (§4.12).
     *
     * Called by the application when it receives an [AuthChallenge] and needs to respond.
     *
     * @param data The authentication response data to send.
     */
    suspend fun sendAuthResponse(data: ByteArray) {
        writer.send(
            Auth(
                reasonCode = ReasonCode.CONTINUE_AUTHENTICATION,
                properties =
                    MqttProperties(
                        authenticationMethod = config.authenticationMethod,
                        authenticationData = data,
                    ),
            ),
        )
    }

    internal companion object {
        /** Extra buffer capacity for incoming message flow. */
        const val INCOMING_BUFFER_CAPACITY = 64

        /** Extra buffer capacity for auth challenge flow. */
        const val AUTH_BUFFER_CAPACITY = 8

        /** Default server Receive Maximum per §3.2.2.3.2. */
        const val DEFAULT_RECEIVE_MAXIMUM = 65_535

        /** Timeout for waiting on acknowledgement packets (30 seconds). */
        const val ACK_TIMEOUT_MS = 30_000L

        /**
         * How long teardown waits for an in-flight write to finish before closing anyway.
         *
         * Long enough that a normal write completes first — that is what keeps the socket close
         * off the byte channel's writer — and short enough that a writer wedged on a dead peer
         * cannot stall a reconnect. See [TransportWriter.shutdown].
         */
        const val WRITER_QUIESCE_TIMEOUT_MS = 2_000L

        /**
         * How long teardown waits for a cancelled background job to finish.
         *
         * Cancellation does not interrupt a `NonCancellable` section, so a job already inside its
         * own teardown finishes that first; without a bound its budget would stack onto ours.
         */
        const val JOB_JOIN_TIMEOUT_MS = 2_000L

        /** Keepalive factor: send PINGREQ at 75% of keep alive interval. */
        const val KEEPALIVE_FACTOR = 750 // keepAliveSeconds * 750 = milliseconds at 75%

        const val MILLIS_PER_SECOND = 1000
    }
}

/**
 * Internal connection exception — wraps [MqttException.ConnectionRejected] for internal use.
 *
 * This is the primary exception type thrown within the connection layer.
 * [MqttClient] catches it and re-throws the appropriate public [MqttException] subtype.
 *
 * @property reasonCode The MQTT 5.0 reason code from the broker.
 * @property serverReference Server reference from CONNACK/DISCONNECT for redirect handling (§4.13).
 * @property failure Which side of the handshake produced the failure, or `null` outside the
 *   CONNECT/CONNACK handshake. Reason codes alone cannot carry this: a broker may legitimately
 *   refuse a CONNECT with `PROTOCOL_ERROR`, and a transport failure has no broker reason code at
 *   all, so both arrive as reason codes the connect path would otherwise classify identically.
 */
internal open class MqttConnectionException(
    val reasonCode: ReasonCode,
    message: String,
    cause: Throwable? = null,
    val serverReference: String? = null,
    val failure: ConnectFailure? = null,
) : Exception(message, cause) {
    /**
     * `true` when the failure was a broker closing the connection between CONNECT being
     * written and CONNACK arriving — see [ConnectionClosedBeforeConnAckException].
     */
    open val closedBeforeConnAck: Boolean get() = false
}

/**
 * The transport failed *after* the CONNECT packet was written but *before* a CONNACK
 * arrived — typically a broker that silently closes the connection instead of answering
 * an unsupported CONNECT (e.g. older brokers/gateways dropping MQTT 5.0 CONNECTs).
 *
 * [MqttClient] and the probe path use this phase distinction to fall back to MQTT 3.1.1
 * when version negotiation is enabled. Failures before CONNECT was written (TCP connect,
 * TLS handshake, DNS) deliberately stay plain [MqttConnectionException]s so real network
 * errors are never masked by a pointless retry. A CONNACK timeout is also excluded: the
 * broker kept the connection open, so retrying with 3.1.1 would just double the wait.
 *
 * Still a [ConnectFailure.TRANSPORT] failure: the broker never answered, so once the 3.1.1
 * fallback has been exhausted this surfaces to the caller as [MqttException.ConnectionFailed].
 */
internal class ConnectionClosedBeforeConnAckException(
    message: String,
    cause: Throwable? = null,
) : MqttConnectionException(
        ReasonCode.UNSPECIFIED_ERROR,
        message,
        cause,
        failure = ConnectFailure.TRANSPORT,
    ) {
    override val closedBeforeConnAck: Boolean get() = true
}

/**
 * Which side of the CONNECT/CONNACK handshake produced a [MqttConnectionException].
 *
 * The distinction drives retry policy: only [BROKER_REFUSAL] means the broker saw the CONNECT
 * and said no, so a retry with the same configuration will fail the same way.
 */
internal enum class ConnectFailure {
    /** The broker answered with a CONNACK carrying a non-SUCCESS reason code (§3.2.2.2). */
    BROKER_REFUSAL,

    /** The broker answered, but violated the spec (malformed CONNACK, wrong packet type). */
    PROTOCOL_VIOLATION,

    /** Transport or I/O failed before any CONNACK arrived — DNS, TCP, TLS, EOF, or timeout. */
    TRANSPORT,
}

/**
 * Represents a server redirect instruction received via CONNACK or DISCONNECT (§4.13).
 *
 * @property reasonCode Either [ReasonCode.USE_ANOTHER_SERVER] (temporary) or [ReasonCode.SERVER_MOVED] (permanent).
 * @property serverReference The server reference string (host:port or URI).
 * @property permanent `true` for SERVER_MOVED (0x9D), `false` for USE_ANOTHER_SERVER (0x9C).
 */
internal data class ServerRedirect(
    val reasonCode: ReasonCode,
    val serverReference: String,
    val permanent: Boolean,
)
