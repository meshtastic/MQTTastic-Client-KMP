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
package org.meshtastic.mqtt.transport.tcp

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.isClosed
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.network.tls.TLSConfigBuilder
import io.ktor.network.tls.tls
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readByte
import io.ktor.utils.io.readFully
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.meshtastic.mqtt.MqttEndpoint
import org.meshtastic.mqtt.MqttException
import org.meshtastic.mqtt.MqttTransport
import org.meshtastic.mqtt.MqttTransportFactory
import org.meshtastic.mqtt.ReasonCode
import org.meshtastic.mqtt.packet.VariableByteInt

/**
 * TCP transport for MQTT over raw sockets with optional TLS.
 *
 * TCP is stream-oriented, so [receive] must reconstruct MQTT packet boundaries by
 * parsing the fixed header and Variable Byte Integer remaining length from the byte
 * stream, then reading exactly that many payload bytes.
 *
 * @param configureTls optional hook applied to ktor's [TLSConfigBuilder] during the TLS
 *   handshake, after the SNI server name is set and before platform trust is configured.
 *   Use it to trust a private or self-signed CA for this connection only. Ignored for
 *   non-TLS endpoints.
 */
public class TcpTransport(
    internal val configureTls: (TLSConfigBuilder.() -> Unit)? = null,
) : MqttTransport {
    public constructor() : this(null)

    private var socket: Socket? = null
    private var selectorManager: SelectorManager? = null
    private var readChannel: ByteReadChannel? = null
    private var writeChannel: ByteWriteChannel? = null
    private val sendMutex = Mutex()

    // Parent job for ktor's detached TLS record-pump coroutines (see [connect]).
    private var tlsJob: Job? = null

    override val isConnected: Boolean
        get() = socket?.isClosed == false

    override suspend fun connect(endpoint: MqttEndpoint) {
        require(endpoint is MqttEndpoint.Tcp) {
            "TcpTransport only supports MqttEndpoint.Tcp. " +
                "For WebSocket endpoints, use MqttEndpoint.WebSocket — " +
                "the transport is selected automatically."
        }

        // Close any existing connection to prevent resource leaks on reconnect
        close()

        // Run the entire connect path on Dispatchers.IO. Ktor's TcpSocketBuilder.connect
        // resolves the hostname via a blocking java.net.InetSocketAddress constructor,
        // which throws NetworkOnMainThreadException under Android's StrictMode if called
        // on the Main dispatcher. Hopping to IO also keeps the TLS handshake off Main.
        withContext(Dispatchers.IO) {
            val selector = SelectorManager(Dispatchers.IO)
            var established = false
            try {
                val rawSocket = aSocket(selector).tcp().connect(endpoint.host, endpoint.port)

                socket = if (endpoint.tls) secure(rawSocket, endpoint) else rawSocket

                selectorManager = selector
                readChannel = socket!!.openReadChannel()
                writeChannel = socket!!.openWriteChannel(autoFlush = false)
                established = true
            } finally {
                // Any failure (TCP connect, TLS handshake, channel setup) — release everything to prevent leaks
                if (!established) {
                    try {
                        socket?.close()
                    } catch (
                        _: Exception,
                    ) {
                        // best-effort
                    }
                    try {
                        tlsJob?.cancel()
                    } catch (
                        _: Exception,
                    ) {
                        // best-effort
                    }
                    socket = null
                    selector.close()
                }
            }
        }
    }

    private suspend fun secure(
        rawSocket: Socket,
        endpoint: MqttEndpoint.Tcp,
    ): Socket {
        var secured = false
        try {
            // Ktor launches the TLS record-pump (input/output) coroutines on the
            // context passed here. A bare dispatcher leaves them with no parent Job
            // and no exception handler, so a write that fails around the handshake —
            // e.g. a broken pipe when the peer resets the socket during reconnect
            // churn — reaches the thread's default handler and crashes the whole app.
            // A SupervisorJob + CoroutineExceptionHandler contains that failure; it
            // still closes the channels, which the read loop turns into a reconnect.
            val tlsContext =
                SupervisorJob() +
                    Dispatchers.IO +
                    CoroutineName("mqtt-tls") +
                    // benign socket teardown
                    CoroutineExceptionHandler { _, _ -> }
            tlsJob = tlsContext[Job]
            return rawSocket.tls(tlsContext) { applyMqttTls(endpoint.host, configureTls) }.also { secured = true }
        } finally {
            // TLS handshake failed — close the raw socket before the failure propagates
            if (!secured) {
                try {
                    rawSocket.close()
                } catch (
                    _: Exception,
                ) {
                    // best-effort
                }
            }
        }
    }

    override suspend fun send(bytes: ByteArray) {
        sendMutex.withLock {
            val channel = writeChannel ?: error("Not connected")
            channel.writeFully(bytes)
            channel.flush()
        }
    }

    /**
     * Reads one complete MQTT packet from the TCP stream.
     *
     * 1. Read the fixed header byte (packet type + flags), and stop if no MQTT packet starts with it.
     * 2. Read the Variable Byte Integer remaining length (1–4 bytes).
     * 3. Read exactly `remainingLength` payload bytes.
     * 4. Return the reassembled packet as a single [ByteArray].
     *
     * @throws MqttException.ProtocolError if the stream is not MQTT.
     */
    override suspend fun receive(): ByteArray {
        val channel = readChannel ?: error("Not connected")

        // Step 1: Fixed header byte (§2.1.1)
        val firstByte = channel.readByte()
        requireFixedHeader(firstByte)

        // Step 2: Variable Byte Integer remaining length (§1.5.5)
        val vbiBytes = ByteArray(VBI_MAX_BYTES)
        var vbiLen = 0
        do {
            val b = channel.readByte()
            vbiBytes[vbiLen++] = b
        } while (b.toInt() and VBI_CONTINUATION_BIT != 0 && vbiLen < VBI_MAX_BYTES)

        require(vbiLen < VBI_MAX_BYTES || vbiBytes[VBI_MAX_BYTES - 1].toInt() and VBI_CONTINUATION_BIT == 0) {
            "Malformed VBI: exceeds $VBI_MAX_BYTES bytes"
        }

        val vbiResult = VariableByteInt.decode(vbiBytes, 0)
        val remainingLength = vbiResult.value

        // Safety cap: reject packets larger than the VBI maximum to prevent OOM
        // from a malicious/broken broker. Application-level enforcement of
        // config.maximumPacketSize happens in MqttConnection's read loop.
        require(remainingLength <= MAX_PACKET_REMAINING_LENGTH) {
            "Packet remaining length $remainingLength exceeds safety cap $MAX_PACKET_REMAINING_LENGTH"
        }

        // Step 3: Read exactly remainingLength bytes
        val payload = ByteArray(remainingLength)
        if (remainingLength > 0) {
            channel.readFully(payload)
        }

        // Step 4: Assemble complete MQTT packet
        val packet = ByteArray(1 + vbiLen + remainingLength)
        packet[0] = firstByte
        vbiBytes.copyInto(packet, destinationOffset = 1, startIndex = 0, endIndex = vbiLen)
        payload.copyInto(packet, destinationOffset = 1 + vbiLen)

        return packet
    }

    /**
     * Close the socket, waiting first for any in-flight [send] to finish.
     *
     * `socket.close()` cancels the same [io.ktor.utils.io.ByteChannel] a concurrent
     * `writeFully`/`flush` is writing into — and for TLS, hands it to ktor's `cio-tls-closer`
     * coroutine, which flushes a close_notify record through it. That channel is single-writer:
     * two coroutines mutating its kotlinx.io segment list corrupt it, surfacing as
     * `Segment.compact` "Check failed." or a NullPointerException inside `writeRecord`
     * (YouTrack KTOR-7729, open upstream — callers must serialize). Holding [sendMutex] across
     * the close makes teardown part of the same single-writer discipline as [send].
     *
     * [MqttConnection][org.meshtastic.mqtt.MqttTransport] already quiesces its own writer before
     * calling this, so the lock is normally uncontended; the guard matters for direct SPI users
     * and for a `close()` racing a `send()` from another caller.
     *
     * The wait is bounded: a peer that has stopped reading can block `writeFully` until the TCP
     * timeout, and closing the socket is what unblocks it, so after
     * [CLOSE_QUIESCE_TIMEOUT_MS] the close proceeds regardless.
     */
    override suspend fun close() {
        val quiesced =
            withTimeoutOrNull(CLOSE_QUIESCE_TIMEOUT_MS) {
                sendMutex.lock()
                true
            } != null
        try {
            closeResources()
        } finally {
            if (quiesced) sendMutex.unlock()
        }
    }

    private fun closeResources() {
        try {
            socket?.close()
        } finally {
            try {
                tlsJob?.cancel()
            } catch (
                _: Exception,
            ) {
                // best-effort
            }
            socket = null
            readChannel = null
            writeChannel = null
            selectorManager?.close()
            selectorManager = null
        }
    }

    private companion object {
        /**
         * Hard safety cap for remaining length allocation.
         *
         * Defaults to 16 MB to prevent OOM from a malicious/broken broker.
         * Application-level enforcement of config.maximumPacketSize happens
         * in MqttConnection's read loop. This is a transport-level safety net.
         */
        const val MAX_PACKET_REMAINING_LENGTH = 16 * 1024 * 1024 // 16 MB
    }
}

/**
 * How long [TcpTransport.close] waits for an in-flight send before closing the socket anyway.
 *
 * File-private rather than a companion constant: a `const val` in the companion of a public class
 * is emitted as a public static field on JVM, which would widen the published API surface.
 */
private const val CLOSE_QUIESCE_TIMEOUT_MS = 2_000L

// Variable Byte Integer framing (MQTT 5.0 §1.5.5): at most 4 bytes, bit 7 of each byte is the continuation flag.
private const val VBI_MAX_BYTES = 4
private const val VBI_CONTINUATION_BIT = 0x80

// Fixed header (MQTT 5.0 §2.1): packet type in the high 4 bits, flags in the low 4.
private const val TYPE_SHIFT = 4
private const val FLAGS_MASK = 0x0F
private const val BYTE_MASK = 0xFF
private const val HEX_RADIX = 16
private const val RESERVED_TYPE = 0
private const val PUBLISH_TYPE = 3

// Both QoS bits set is reserved (§3.3.1.2).
private const val PUBLISH_QOS_MASK = 0b0110
private const val ACK_REQUIRED_FLAGS = 0b0010

// PUBREL, SUBSCRIBE and UNSUBSCRIBE are the types whose reserved flags are 0b0010 rather than 0 (§2.1.3).
private val ACK_REQUIRED_TYPES = setOf(6, 8, 10)

/** Without a legal fixed header the bytes after it are not a remaining length, so nothing past it can be framed. */
private fun requireFixedHeader(byte: Byte) {
    val header = byte.toInt() and BYTE_MASK
    val flags = header and FLAGS_MASK
    val legal =
        when (header shr TYPE_SHIFT) {
            RESERVED_TYPE -> false
            PUBLISH_TYPE -> flags and PUBLISH_QOS_MASK != PUBLISH_QOS_MASK
            in ACK_REQUIRED_TYPES -> flags == ACK_REQUIRED_FLAGS
            else -> flags == 0
        }
    if (!legal) {
        throw MqttException.ProtocolError(
            ReasonCode.MALFORMED_PACKET,
            "The server sent something other than MQTT: no packet starts with 0x${header.toString(HEX_RADIX)}",
        )
    }
}

/**
 * Returns the TLS SNI server name to advertise for [host], or `null` for IP literals.
 *
 * Sending SNI for an IP literal is at best useless and at worst breaks the TLS
 * handshake (RFC 6066 §3 forbids IP literals in SNI). This governs *only* SNI — the
 * platform trust manager is still configured with the raw host (see
 * `configurePlatformTrust`), so Android's domain-aware `NetworkSecurityTrustManager`
 * is satisfied even when SNI is suppressed.
 */
internal fun sniServerName(host: String): String? = host.takeUnless { isIpLiteral(it) }

/**
 * Returns `true` if [host] looks like an IP address literal (IPv4 or IPv6)
 * rather than a DNS hostname.
 */
internal fun isIpLiteral(host: String): Boolean =
    // IPv6: contains colons (e.g. "::1", "2001:db8::1")
    ':' in host ||
        // IPv4: all characters are digits or dots (e.g. "192.168.1.1")
        (host.isNotEmpty() && host.all { it.isDigit() || it == '.' })

/**
 * [MqttTransportFactory] that builds a [TcpTransport] for [MqttEndpoint.Tcp] endpoints.
 *
 * Add `org.meshtastic:mqtt-client-transport-tcp` and pass an instance to
 * [org.meshtastic.mqtt.MqttConfig.Builder.transportFactory].
 *
 * To trust a broker whose certificate chain is not in the platform CA store — a private or
 * self-signed CA — supply [configureTls]. The scope is this MQTT connection only, unlike
 * Android's app-wide `network_security_config.xml` trust anchors:
 *
 * ```kotlin
 * transportFactory = TcpTransportFactory { trustManager = myTrustManager } +
 *     WebSocketTransportFactory { trustManager = myTrustManager }
 * ```
 *
 * @param configureTls optional hook applied to ktor's [TLSConfigBuilder] for every transport
 *   this factory creates. It runs after the SNI server name is set and before platform trust
 *   is configured, so on Android a trust manager installed here is reached through the
 *   hostname-aware `checkServerTrusted` overload rather than bypassing it. Note that installing
 *   a trust manager replaces the platform's trust decision — network-security-config anchors,
 *   pinning, and Certificate Transparency policy then hold only insofar as that manager enforces
 *   them. The wrapping is Android-only and is not subject-name matching; see [applyMqttTls] for
 *   the full picture before relying on it.
 */
public class TcpTransportFactory(
    private val configureTls: (TLSConfigBuilder.() -> Unit)? = null,
) : MqttTransportFactory {
    public constructor() : this(null)

    override fun supports(endpoint: MqttEndpoint): Boolean = endpoint is MqttEndpoint.Tcp

    override fun create(endpoint: MqttEndpoint): MqttTransport = TcpTransport(configureTls)
}
