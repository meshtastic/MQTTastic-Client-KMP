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

import kotlinx.io.bytestring.ByteString
import org.meshtastic.mqtt.packet.Connect
import org.meshtastic.mqtt.packet.MqttProperties
import org.meshtastic.mqtt.packet.Subscription

/** Build a CONNECT packet from this config per §3.1. */
internal fun MqttConfig.toConnectPacket(version: MqttProtocolVersion): Connect {
    val connectProperties =
        if (version.supportsProperties) {
            MqttProperties(
                sessionExpiryInterval = sessionExpiryInterval,
                receiveMaximum = if (receiveMaximum != MqttConnection.DEFAULT_RECEIVE_MAXIMUM) receiveMaximum else null,
                maximumPacketSize = maximumPacketSize,
                topicAliasMaximum = if (topicAliasMaximum != 0) topicAliasMaximum else null,
                requestResponseInformation = if (requestResponseInformation) true else null,
                requestProblemInformation = if (!requestProblemInformation) false else null,
                userProperties = userProperties,
                authenticationMethod = authenticationMethod,
                authenticationData = authenticationData?.toByteArray(),
            )
        } else {
            MqttProperties.EMPTY
        }

    val willConfig = will
    return Connect(
        protocolLevel = version.protocolLevel,
        cleanStart = cleanStart,
        keepAliveSeconds = keepAliveSeconds,
        clientId = clientId,
        willTopic = willConfig?.topic,
        willPayload = willConfig?.payload?.toByteArray(),
        willQos = willConfig?.qos ?: QoS.AT_MOST_ONCE,
        willRetain = willConfig?.retain ?: false,
        willProperties =
            if (version.supportsProperties) {
                willConfig?.toWireProperties() ?: MqttProperties.EMPTY
            } else {
                MqttProperties.EMPTY
            },
        username = username,
        password = password?.toByteArray(),
        properties = connectProperties,
    )
}

/** Build MQTT 5.0 will properties from this [WillConfig] per §3.1.3.2. */
internal fun WillConfig.toWireProperties(): MqttProperties =
    MqttProperties(
        willDelayInterval = willDelayInterval,
        messageExpiryInterval = messageExpiryInterval,
        contentType = contentType,
        responseTopic = responseTopic,
        correlationData = correlationData?.toByteArray(),
        payloadFormatIndicator = payloadFormatIndicator,
        userProperties = userProperties,
    )

/** Build wire-level [MqttProperties] from user-facing [PublishProperties]. */
internal fun PublishProperties.toWireProperties(): MqttProperties =
    MqttProperties(
        messageExpiryInterval = messageExpiryInterval,
        topicAlias = topicAlias,
        contentType = contentType,
        responseTopic = responseTopic,
        correlationData = correlationData?.toByteArray(),
        payloadFormatIndicator = payloadFormatIndicator,
        userProperties = userProperties,
        // subscriptionIdentifier intentionally omitted — it is set by the broker
        // on inbound PUBLISH only, not sent by clients on outbound PUBLISH (§3.3.2.3.8)
    )

/** Extract user-facing [PublishProperties] from wire-level [MqttProperties]. */
internal fun MqttProperties.toPublishProperties(): PublishProperties =
    PublishProperties(
        messageExpiryInterval = messageExpiryInterval,
        topicAlias = topicAlias,
        contentType = contentType,
        responseTopic = responseTopic,
        correlationData = correlationData?.let { ByteString(it) },
        payloadFormatIndicator = payloadFormatIndicator,
        userProperties = userProperties,
        subscriptionIdentifiers = subscriptionIdentifier,
    )

/** MQTT 3.1.1 has no subscription options beyond QoS and no SUBSCRIBE properties (§3.8.3.1). */
internal fun requireV311Subscribable(
    subscriptions: List<Subscription>,
    properties: MqttProperties,
) {
    subscriptions.forEach { sub ->
        require(!sub.noLocal) {
            "noLocal subscription option is not supported in MQTT 3.1.1"
        }
        require(!sub.retainAsPublished) {
            "retainAsPublished subscription option is not supported in MQTT 3.1.1"
        }
        require(sub.retainHandling == RetainHandling.SEND_AT_SUBSCRIBE) {
            "retainHandling subscription option is not supported in MQTT 3.1.1"
        }
    }
    require(properties == MqttProperties.EMPTY) {
        "Subscribe properties are not supported in MQTT 3.1.1"
    }
}
