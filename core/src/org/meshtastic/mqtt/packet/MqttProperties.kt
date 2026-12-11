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
package org.meshtastic.mqtt.packet

/**
 * MQTT 5.0 property identifiers per §2.2.2.2.
 */
internal object PropertyId {
    const val PAYLOAD_FORMAT_INDICATOR: Int = 0x01
    const val MESSAGE_EXPIRY_INTERVAL: Int = 0x02
    const val CONTENT_TYPE: Int = 0x03
    const val RESPONSE_TOPIC: Int = 0x08
    const val CORRELATION_DATA: Int = 0x09
    const val SUBSCRIPTION_IDENTIFIER: Int = 0x0B
    const val SESSION_EXPIRY_INTERVAL: Int = 0x11
    const val ASSIGNED_CLIENT_IDENTIFIER: Int = 0x12
    const val SERVER_KEEP_ALIVE: Int = 0x13
    const val AUTHENTICATION_METHOD: Int = 0x15
    const val AUTHENTICATION_DATA: Int = 0x16
    const val REQUEST_PROBLEM_INFORMATION: Int = 0x17
    const val WILL_DELAY_INTERVAL: Int = 0x18
    const val REQUEST_RESPONSE_INFORMATION: Int = 0x19
    const val RESPONSE_INFORMATION: Int = 0x1A
    const val SERVER_REFERENCE: Int = 0x1C
    const val REASON_STRING: Int = 0x1F
    const val RECEIVE_MAXIMUM: Int = 0x21
    const val TOPIC_ALIAS_MAXIMUM: Int = 0x22
    const val TOPIC_ALIAS: Int = 0x23
    const val MAXIMUM_QOS: Int = 0x24
    const val RETAIN_AVAILABLE: Int = 0x25
    const val USER_PROPERTY: Int = 0x26
    const val MAXIMUM_PACKET_SIZE: Int = 0x27
    const val WILDCARD_SUBSCRIPTION_AVAILABLE: Int = 0x28
    const val SUBSCRIPTION_IDENTIFIERS_AVAILABLE: Int = 0x29
    const val SHARED_SUBSCRIPTION_AVAILABLE: Int = 0x2A
}

/**
 * Unified MQTT 5.0 property model used across all packet types (§2.2.2).
 *
 * All properties are nullable (null = not present on the wire). Multi-occurrence
 * properties use lists that default to empty.
 */
internal data class MqttProperties(
    val payloadFormatIndicator: Boolean = false,
    val messageExpiryInterval: Long? = null,
    val contentType: String? = null,
    val responseTopic: String? = null,
    val correlationData: ByteArray? = null,
    val subscriptionIdentifier: List<Int> = emptyList(),
    val sessionExpiryInterval: Long? = null,
    val assignedClientIdentifier: String? = null,
    val serverKeepAlive: Int? = null,
    val authenticationMethod: String? = null,
    val authenticationData: ByteArray? = null,
    val requestProblemInformation: Boolean? = null,
    val willDelayInterval: Long? = null,
    val requestResponseInformation: Boolean? = null,
    val responseInformation: String? = null,
    val serverReference: String? = null,
    val reasonString: String? = null,
    val receiveMaximum: Int? = null,
    val topicAliasMaximum: Int? = null,
    val topicAlias: Int? = null,
    val maximumQos: Int? = null,
    val retainAvailable: Boolean? = null,
    val userProperties: List<Pair<String, String>> = emptyList(),
    val maximumPacketSize: Long? = null,
    val wildcardSubscriptionAvailable: Boolean? = null,
    val subscriptionIdentifiersAvailable: Boolean? = null,
    val sharedSubscriptionAvailable: Boolean? = null,
) {
    init {
        receiveMaximum?.let {
            require(it in 1..UINT16_MAX) { "receiveMaximum must be 1..65535, got: $it" }
        }
        topicAliasMaximum?.let {
            require(it in 0..UINT16_MAX) { "topicAliasMaximum must be 0..65535, got: $it" }
        }
        topicAlias?.let {
            require(it in 1..UINT16_MAX) { "topicAlias must be 1..65535, got: $it" }
        }
        maximumQos?.let {
            require(it == 0 || it == 1) { "maximumQos must be 0 or 1, got: $it" }
        }
        maximumPacketSize?.let {
            require(it in 1..UINT32_MAX) { "maximumPacketSize must be 1..4294967295, got: $it" }
        }
        sessionExpiryInterval?.let {
            require(it in 0..UINT32_MAX) { "sessionExpiryInterval must be 0..4294967295, got: $it" }
        }
        messageExpiryInterval?.let {
            require(it in 0..UINT32_MAX) { "messageExpiryInterval must be 0..4294967295, got: $it" }
        }
        willDelayInterval?.let {
            require(it in 0..UINT32_MAX) { "willDelayInterval must be 0..4294967295, got: $it" }
        }
        subscriptionIdentifier.forEach {
            require(it in 1..VariableByteInt.MAX_VALUE) {
                "subscriptionIdentifier must be 1..268435455, got: $it"
            }
        }
    }

    // ByteArray fields require manual equals/hashCode for data class correctness.
    override fun equals(other: Any?): Boolean =
        this === other ||
            (
                other is MqttProperties &&
                    sameText(other) &&
                    sameBinaryAndLists(other) &&
                    sameNumbers(other) &&
                    sameFlags(other)
            )

    private fun sameText(other: MqttProperties): Boolean =
        contentType == other.contentType &&
            responseTopic == other.responseTopic &&
            assignedClientIdentifier == other.assignedClientIdentifier &&
            authenticationMethod == other.authenticationMethod &&
            responseInformation == other.responseInformation &&
            serverReference == other.serverReference &&
            reasonString == other.reasonString

    private fun sameBinaryAndLists(other: MqttProperties): Boolean =
        correlationData.contentEqualsNullable(other.correlationData) &&
            authenticationData.contentEqualsNullable(other.authenticationData) &&
            subscriptionIdentifier == other.subscriptionIdentifier &&
            userProperties == other.userProperties

    private fun sameNumbers(other: MqttProperties): Boolean =
        messageExpiryInterval == other.messageExpiryInterval &&
            sessionExpiryInterval == other.sessionExpiryInterval &&
            serverKeepAlive == other.serverKeepAlive &&
            willDelayInterval == other.willDelayInterval &&
            receiveMaximum == other.receiveMaximum &&
            topicAliasMaximum == other.topicAliasMaximum &&
            topicAlias == other.topicAlias &&
            maximumQos == other.maximumQos &&
            maximumPacketSize == other.maximumPacketSize

    private fun sameFlags(other: MqttProperties): Boolean =
        payloadFormatIndicator == other.payloadFormatIndicator &&
            requestProblemInformation == other.requestProblemInformation &&
            requestResponseInformation == other.requestResponseInformation &&
            retainAvailable == other.retainAvailable &&
            wildcardSubscriptionAvailable == other.wildcardSubscriptionAvailable &&
            subscriptionIdentifiersAvailable == other.subscriptionIdentifiersAvailable &&
            sharedSubscriptionAvailable == other.sharedSubscriptionAvailable

    override fun hashCode(): Int {
        var result = payloadFormatIndicator.hashCode()
        result = 31 * result + messageExpiryInterval.hashCode()
        result = 31 * result + contentType.hashCode()
        result = 31 * result + responseTopic.hashCode()
        result = 31 * result + (correlationData?.contentHashCode() ?: 0)
        result = 31 * result + subscriptionIdentifier.hashCode()
        result = 31 * result + sessionExpiryInterval.hashCode()
        result = 31 * result + assignedClientIdentifier.hashCode()
        result = 31 * result + serverKeepAlive.hashCode()
        result = 31 * result + authenticationMethod.hashCode()
        result = 31 * result + (authenticationData?.contentHashCode() ?: 0)
        result = 31 * result + requestProblemInformation.hashCode()
        result = 31 * result + willDelayInterval.hashCode()
        result = 31 * result + requestResponseInformation.hashCode()
        result = 31 * result + responseInformation.hashCode()
        result = 31 * result + serverReference.hashCode()
        result = 31 * result + reasonString.hashCode()
        result = 31 * result + receiveMaximum.hashCode()
        result = 31 * result + topicAliasMaximum.hashCode()
        result = 31 * result + topicAlias.hashCode()
        result = 31 * result + maximumQos.hashCode()
        result = 31 * result + retainAvailable.hashCode()
        result = 31 * result + userProperties.hashCode()
        result = 31 * result + maximumPacketSize.hashCode()
        result = 31 * result + wildcardSubscriptionAvailable.hashCode()
        result = 31 * result + subscriptionIdentifiersAvailable.hashCode()
        result = 31 * result + sharedSubscriptionAvailable.hashCode()
        return result
    }

    companion object {
        val EMPTY: MqttProperties = MqttProperties()
    }
}

private fun ByteArray?.contentEqualsNullable(other: ByteArray?): Boolean =
    when {
        this === other -> true
        this == null || other == null -> false
        else -> this.contentEquals(other)
    }
