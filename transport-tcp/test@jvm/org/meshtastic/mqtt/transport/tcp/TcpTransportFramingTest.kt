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

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.meshtastic.mqtt.MqttClient
import org.meshtastic.mqtt.MqttEndpoint
import org.meshtastic.mqtt.MqttException
import org.meshtastic.mqtt.ReasonCode
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Framing over a real socket: what [TcpTransport] does with bytes that are, and are not, MQTT. */
class TcpTransportFramingTest {
    /** Accepts connections, answers each with [reply], and holds it open so that a wait for more bytes shows. */
    private class ReplyServer(
        private val reply: ByteArray,
    ) : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val accepted = AtomicInteger()
        val endpoint = MqttEndpoint.Tcp(server.inetAddress.hostAddress, server.localPort)

        init {
            thread(isDaemon = true) {
                try {
                    while (true) {
                        val socket = server.accept()
                        accepted.incrementAndGet()
                        socket.getOutputStream().apply {
                            write(reply)
                            flush()
                        }
                    }
                } catch (_: SocketException) {
                    // close() ends the accept loop
                }
            }
        }

        override fun close() = server.close()
    }

    private fun assertRefusedAtOnce(reply: ByteArray) =
        ReplyServer(reply).use { server ->
            runBlocking {
                val client = MqttClient("test-client") { transportFactory = TcpTransportFactory() }
                val error =
                    assertFailsWith<MqttException.ProtocolError> {
                        withTimeout(TIMEOUT_MS) { client.connect(server.endpoint) }
                    }
                assertEquals(ReasonCode.MALFORMED_PACKET, error.reasonCode)
                assertEquals(1, server.accepted.get(), "a second connection means the MQTT 3.1.1 fallback ran")
                client.close()
            }
        }

    @Test
    fun shortHttpReplyFailsConnectWithoutWaitingOrFallingBack() =
        assertRefusedAtOnce("HTTP/1.1 400 Bad Request\r\n\r\n".encodeToByteArray())

    @Test
    fun tlsAlertFailsConnectWithoutWaitingOrFallingBack() =
        // RFC 8446 §6: alert record, fatal, unexpected_message
        assertRefusedAtOnce(byteArrayOf(0x15, 0x03, 0x03, 0x00, 0x02, 0x02, 0x0A))

    @Test
    fun reservedPublishQosFailsConnectWithoutWaitingForALength() =
        // §3.3.1.2: both QoS bits set is a malformed packet
        assertRefusedAtOnce(byteArrayOf(0x36))

    @Test
    fun everyHeaderABrokerMaySendIsFramed() {
        // §2.1.2 and §2.1.3: CONNACK, PUBLISH at its flag extremes, PUBACK, PUBREC, PUBREL, PUBCOMP, SUBACK,
        // UNSUBACK, PINGRESP, DISCONNECT, AUTH
        val headers = listOf(0x20, 0x30, 0x3D, 0x40, 0x50, 0x62, 0x70, 0x90, 0xB0, 0xD0, 0xE0, 0xF0)
        val packets = headers.map { byteArrayOf(it.toByte(), 1, 0) }
        ReplyServer(packets.reduce(ByteArray::plus)).use { server ->
            runBlocking {
                val transport = TcpTransport()
                transport.connect(server.endpoint)
                withTimeout(TIMEOUT_MS) { packets.forEach { assertContentEquals(it, transport.receive()) } }
                transport.close()
            }
        }
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
    }
}
