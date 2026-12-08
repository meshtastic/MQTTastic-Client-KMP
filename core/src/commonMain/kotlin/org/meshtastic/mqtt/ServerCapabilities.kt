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

import org.meshtastic.mqtt.packet.MqttProperties
import org.meshtastic.mqtt.packet.Subscription

internal const val CONNECTION_LOG_TAG = "MqttConnection"

/**
 * What the broker told this connection it supports, from CONNACK properties (§3.2.2.3), plus the
 * checks that refuse a request the broker has said it cannot honor.
 */
internal class ServerCapabilities(
    private val log: MqttLoggerInternal,
) {
    var receiveMaximum: Int = MqttConnection.DEFAULT_RECEIVE_MAXIMUM
        private set
    var assignedClientId: String? = null
        private set
    var topicAliasMaximum: Int = 0
        private set
    var effectiveKeepAliveSeconds: Int = 0
        private set
    var maximumPacketSize: Long? = null
        private set
    private var sharedSubscriptionAvailable: Boolean = true
    private var maximumQos: QoS = QoS.EXACTLY_ONCE
    private var retainAvailable: Boolean = true
    private var wildcardSubscriptionAvailable: Boolean = true
    private var subscriptionIdentifiersAvailable: Boolean = true

    /** Store the values a 5.0 CONNACK carries; absent properties leave the defaults in place. */
    fun applyConnAck(
        properties: MqttProperties,
        configuredKeepAliveSeconds: Int,
    ) {
        properties.receiveMaximum?.let { receiveMaximum = it }
        properties.assignedClientIdentifier?.let { assignedClientId = it }
        properties.topicAliasMaximum?.let { topicAliasMaximum = it }
        properties.sharedSubscriptionAvailable?.let { sharedSubscriptionAvailable = it }
        properties.maximumQos?.let { maximumQos = qosFromMaximumQosProperty(it) }
        properties.retainAvailable?.let { retainAvailable = it }
        properties.wildcardSubscriptionAvailable?.let { wildcardSubscriptionAvailable = it }
        properties.subscriptionIdentifiersAvailable?.let { subscriptionIdentifiersAvailable = it }
        properties.maximumPacketSize?.let { maximumPacketSize = it }

        // Honor Server Keep Alive override (§3.2.2.3.14)
        effectiveKeepAliveSeconds = properties.serverKeepAlive ?: configuredKeepAliveSeconds
    }

    /** MQTT 3.1.1 CONNACK carries no properties: the configured keep alive stands. */
    fun applyV311(configuredKeepAliveSeconds: Int) {
        effectiveKeepAliveSeconds = configuredKeepAliveSeconds
    }

    /**
     * Restore the defaults that a reconnect re-learns from CONNACK. Receive Maximum, shared
     * subscription availability and the assigned client ID are left as they were.
     */
    fun resetNegotiated() {
        maximumQos = QoS.EXACTLY_ONCE
        retainAvailable = true
        wildcardSubscriptionAvailable = true
        subscriptionIdentifiersAvailable = true
        maximumPacketSize = null
    }

    /** Zero the topic alias limit alongside the alias tables it governs. */
    fun resetTopicAliasMaximum() {
        topicAliasMaximum = 0
    }

    fun requirePublishable(message: MqttMessage) {
        // Enforce server Maximum QoS (§3.2.2.3.4)
        require(message.qos <= maximumQos) {
            "Server maximum QoS is $maximumQos, cannot publish with ${message.qos} (§3.2.2.3.4)"
        }

        // Enforce server Retain Available (§3.2.2.3.7)
        if (message.retain) {
            require(retainAvailable) {
                "Server does not support retained messages (§3.2.2.3.7)"
            }
        }
    }

    fun requireSubscribable(
        subscriptions: List<Subscription>,
        properties: MqttProperties,
    ) {
        // Enforce shared subscription availability (§4.8.2)
        if (!sharedSubscriptionAvailable) {
            subscriptions.forEach { sub ->
                require(!TopicValidator.isSharedSubscription(sub.topicFilter)) {
                    "Server does not support shared subscriptions (§4.8.2): '${sub.topicFilter}'"
                }
            }
        }

        // Enforce wildcard subscription availability (§3.2.2.3.12)
        if (!wildcardSubscriptionAvailable) {
            subscriptions.forEach { sub ->
                require(!TopicValidator.containsWildcards(sub.topicFilter)) {
                    "Server does not support wildcard subscriptions (§3.2.2.3.12): '${sub.topicFilter}'"
                }
            }
        }

        // Enforce subscription identifier availability (§3.2.2.3.14)
        if (!subscriptionIdentifiersAvailable) {
            require(properties.subscriptionIdentifier.isEmpty()) {
                "Server does not support subscription identifiers (§3.2.2.3.14)"
            }
        }
    }

    private fun qosFromMaximumQosProperty(value: Int): QoS =
        when (value) {
            QoS.AT_MOST_ONCE.value -> {
                QoS.AT_MOST_ONCE
            }

            QoS.AT_LEAST_ONCE.value -> {
                QoS.AT_LEAST_ONCE
            }

            else -> {
                log.warn(CONNECTION_LOG_TAG) { "Invalid Maximum QoS value $value in CONNACK, treating as protocol error" }
                throw MqttConnectionException(
                    ReasonCode.PROTOCOL_ERROR,
                    "Invalid Maximum QoS value $value in CONNACK (§3.2.2.3.4)",
                    failure = ConnectFailure.PROTOCOL_VIOLATION,
                )
            }
        }
}
