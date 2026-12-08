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

import kotlinx.coroutines.TimeoutCancellationException

/**
 * Map an arbitrary throwable raised during [MqttConnection.connect] to a
 * [ProbeResult] subclass, using the cause chain and class name to keep classification
 * KMP-friendly (no `java.*` / `android.*` references).
 */
internal fun classifyProbeFailure(
    error: Throwable,
    fallbackTimeoutMs: Long,
): ProbeResult {
    // MqttConnection wraps non-Mqtt failures as MqttConnectionException with the
    // original Throwable attached as cause. Unwrap only once a refusal is ruled out.
    val rootCause by lazy { unwrapCause(error) }
    return when {
        error is MqttException.ConnectionRejected -> {
            ProbeResult.Rejected(
                reasonCode = error.reasonCode,
                message = error.message ?: "Broker rejected the connection",
                serverReference = error.serverReference,
            )
        }

        // CONNACK refusal: report the broker's own reason code so probe consumers can surface it.
        error is MqttConnectionException && error.failure == ConnectFailure.BROKER_REFUSAL -> {
            ProbeResult.Rejected(
                reasonCode = error.reasonCode,
                message = error.message ?: "Broker rejected the connection",
                serverReference = error.serverReference,
            )
        }

        rootCause is TimeoutCancellationException -> {
            ProbeResult.Timeout(durationMs = fallbackTimeoutMs)
        }

        else -> {
            classifyByName(rootCause)
        }
    }
}

private fun classifyByName(rootCause: Throwable): ProbeResult {
    val name = rootCause::class.simpleName.orEmpty()
    val message = rootCause.message.orEmpty()

    return when {
        looksLikeDnsFailure(name, message) -> ProbeResult.DnsFailure(rootCause)
        looksLikeTlsFailure(name, message) -> ProbeResult.TlsFailure(rootCause)
        looksLikeTcpFailure(name, message) -> ProbeResult.TcpFailure(rootCause)
        else -> ProbeResult.Other(rootCause)
    }
}

private fun unwrapCause(error: Throwable): Throwable {
    // Stop at the deepest non-null cause so we classify on the underlying platform
    // exception rather than the MqttConnectionException wrapper.
    var current: Throwable = error
    while (true) {
        val next = current.cause ?: return current
        if (next === current) return current
        current = next
    }
}

private fun looksLikeDnsFailure(
    name: String,
    message: String,
): Boolean =
    "UnknownHost" in name ||
        "Resolve" in name ||
        "DnsResolveException" == name ||
        "nodename nor servname" in message ||
        "Name or service not known" in message

private fun looksLikeTlsFailure(
    name: String,
    message: String,
): Boolean =
    name.startsWith("SSL") ||
        name.startsWith("TLS") ||
        "TlsException" in name ||
        "X509" in name ||
        "Certificate" in name ||
        "handshake_failure" in message

private fun looksLikeTcpFailure(
    name: String,
    message: String,
): Boolean =
    "Connect" in name ||
        "Socket" in name ||
        "NetworkUnreachable" in name ||
        "Connection refused" in message ||
        "Network is unreachable" in message ||
        "Connection reset" in message
