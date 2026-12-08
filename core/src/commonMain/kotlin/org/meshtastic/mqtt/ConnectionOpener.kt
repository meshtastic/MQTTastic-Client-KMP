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

/** A connected [MqttConnection], the protocol [version] it ended up using, and whether a fallback got it there. */
internal class OpenedConnection(
    val connection: MqttConnection,
    val version: MqttProtocolVersion,
    val viaFallback: Boolean = false,
)

/** Builds and connects an [MqttConnection], falling back from MQTT 5.0 to 3.1.1 when the broker will not speak 5.0. */
internal class ConnectionOpener(
    private val config: MqttConfig,
    private val scope: CoroutineScope,
    private val log: MqttLoggerInternal,
    private val transportFactory: () -> (MqttEndpoint) -> MqttTransport,
) {
    /**
     * Connect at [version], or at 3.1.1 if the broker refuses 5.0 and [MqttConfig.negotiateVersion] is on.
     *
     * @throws MqttConnectionException if the connect fails and no fallback applies.
     */
    suspend fun open(
        endpoint: MqttEndpoint,
        version: MqttProtocolVersion,
    ): OpenedConnection {
        val effectiveConfig =
            when {
                version == config.protocolVersion -> config

                // A reconnect after a fallback must drop the same 5.0-only offers the fallback did.
                version == MqttProtocolVersion.V3_1_1 -> config.v311Fallback()

                else -> config.copy(protocolVersion = version)
            }

        val transport = transportFactory()(endpoint)
        val conn = MqttConnection(transport, effectiveConfig, scope, log)

        return try {
            conn.connect(endpoint)
            OpenedConnection(conn, version)
        } catch (e: MqttConnectionException) {
            if (shouldFallBack(e, version)) {
                connectWithFallback(e, endpoint, transport)
            } else {
                throw e
            }
        }
    }

    /**
     * Version fallback: the broker rejected V5_0 — either explicitly with an UNSUPPORTED_PROTOCOL_VERSION
     * CONNACK, or silently by closing the connection after the CONNECT was written without ever
     * answering (many older brokers and gateways do this).
     */
    private fun shouldFallBack(
        error: MqttConnectionException,
        version: MqttProtocolVersion,
    ): Boolean {
        val v5Refused = error.reasonCode == ReasonCode.UNSUPPORTED_PROTOCOL_VERSION || error.closedBeforeConnAck
        return v5Refused && version == MqttProtocolVersion.V5_0 && config.negotiateVersion
    }

    private suspend fun connectWithFallback(
        original: MqttConnectionException,
        endpoint: MqttEndpoint,
        refusedTransport: MqttTransport,
    ): OpenedConnection {
        log.info(CLIENT_LOG_TAG) {
            if (original.closedBeforeConnAck) {
                "Broker closed the connection without answering the MQTT 5.0 CONNECT — " +
                    "falling back to MQTT 3.1.1"
            } else {
                "Broker rejected MQTT 5.0 — falling back to MQTT 3.1.1"
            }
        }
        // Validate the config is compatible with 3.1.1 before retrying
        val fallbackConfig =
            try {
                config.v311Fallback()
            } catch (validationErr: IllegalArgumentException) {
                log.error(CLIENT_LOG_TAG) {
                    "Cannot fall back to MQTT 3.1.1: ${validationErr.message}"
                }
                throw original // Re-throw original rejection
            }
        try {
            refusedTransport.close()
        } catch (
            _: Exception,
        ) {
            // Best-effort close
        }

        val fallbackTransport = transportFactory()(endpoint)
        val fallbackConn = MqttConnection(fallbackTransport, fallbackConfig, scope, log)
        var connected = false
        try {
            fallbackConn.connect(endpoint)
            connected = true
        } finally {
            if (!connected) {
                try {
                    fallbackTransport.close()
                } catch (
                    _: Exception,
                ) {
                    // Best-effort close
                }
            }
        }
        return OpenedConnection(fallbackConn, MqttProtocolVersion.V3_1_1, viaFallback = true)
    }
}
