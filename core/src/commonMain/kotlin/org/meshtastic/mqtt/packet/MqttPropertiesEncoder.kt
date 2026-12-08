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

/** Encode all non-default properties into wire format (property length VBI + property bytes). */
internal fun MqttProperties.encode(): ByteArray {
    val parts = mutableListOf<ByteArray>()
    addIdentityProperties(parts)
    addSessionProperties(parts)
    addCapabilityProperties(parts)

    val totalSize = parts.sumOf { it.size }
    val body = ByteArray(totalSize)
    var pos = 0
    parts.forEach { part ->
        part.copyInto(body, pos)
        pos += part.size
    }
    return VariableByteInt.encode(body.size) + body
}

private fun MqttProperties.addIdentityProperties(parts: MutableList<ByteArray>) {
    if (payloadFormatIndicator) {
        parts += encodeByteProp(PropertyId.PAYLOAD_FORMAT_INDICATOR, 1)
    }
    messageExpiryInterval?.let {
        parts += encodeFourByteProp(PropertyId.MESSAGE_EXPIRY_INTERVAL, it)
    }
    contentType?.let {
        parts += encodeStringProp(PropertyId.CONTENT_TYPE, it)
    }
    responseTopic?.let {
        parts += encodeStringProp(PropertyId.RESPONSE_TOPIC, it)
    }
    correlationData?.let {
        parts += encodeBinaryProp(PropertyId.CORRELATION_DATA, it)
    }
    subscriptionIdentifier.forEach { value ->
        parts += VariableByteInt.encode(PropertyId.SUBSCRIPTION_IDENTIFIER) + VariableByteInt.encode(value)
    }
    sessionExpiryInterval?.let {
        parts += encodeFourByteProp(PropertyId.SESSION_EXPIRY_INTERVAL, it)
    }
    assignedClientIdentifier?.let {
        parts += encodeStringProp(PropertyId.ASSIGNED_CLIENT_IDENTIFIER, it)
    }
    serverKeepAlive?.let {
        parts += encodeTwoByteProp(PropertyId.SERVER_KEEP_ALIVE, it)
    }
    authenticationMethod?.let {
        parts += encodeStringProp(PropertyId.AUTHENTICATION_METHOD, it)
    }
    authenticationData?.let {
        parts += encodeBinaryProp(PropertyId.AUTHENTICATION_DATA, it)
    }
}

private fun MqttProperties.addSessionProperties(parts: MutableList<ByteArray>) {
    requestProblemInformation?.let {
        parts += encodeBoolProp(PropertyId.REQUEST_PROBLEM_INFORMATION, it)
    }
    willDelayInterval?.let {
        parts += encodeFourByteProp(PropertyId.WILL_DELAY_INTERVAL, it)
    }
    requestResponseInformation?.let {
        parts += encodeBoolProp(PropertyId.REQUEST_RESPONSE_INFORMATION, it)
    }
    responseInformation?.let {
        parts += encodeStringProp(PropertyId.RESPONSE_INFORMATION, it)
    }
    serverReference?.let {
        parts += encodeStringProp(PropertyId.SERVER_REFERENCE, it)
    }
    reasonString?.let {
        parts += encodeStringProp(PropertyId.REASON_STRING, it)
    }
    receiveMaximum?.let {
        parts += encodeTwoByteProp(PropertyId.RECEIVE_MAXIMUM, it)
    }
    topicAliasMaximum?.let {
        parts += encodeTwoByteProp(PropertyId.TOPIC_ALIAS_MAXIMUM, it)
    }
    topicAlias?.let {
        parts += encodeTwoByteProp(PropertyId.TOPIC_ALIAS, it)
    }
}

private fun MqttProperties.addCapabilityProperties(parts: MutableList<ByteArray>) {
    maximumQos?.let {
        parts += encodeByteProp(PropertyId.MAXIMUM_QOS, it)
    }
    retainAvailable?.let {
        parts += encodeBoolProp(PropertyId.RETAIN_AVAILABLE, it)
    }
    userProperties.forEach { (key, value) ->
        parts += VariableByteInt.encode(PropertyId.USER_PROPERTY) + WireFormat.encodeStringPair(key, value)
    }
    maximumPacketSize?.let {
        parts += encodeFourByteProp(PropertyId.MAXIMUM_PACKET_SIZE, it)
    }
    wildcardSubscriptionAvailable?.let {
        parts += encodeBoolProp(PropertyId.WILDCARD_SUBSCRIPTION_AVAILABLE, it)
    }
    subscriptionIdentifiersAvailable?.let {
        parts += encodeBoolProp(PropertyId.SUBSCRIPTION_IDENTIFIERS_AVAILABLE, it)
    }
    sharedSubscriptionAvailable?.let {
        parts += encodeBoolProp(PropertyId.SHARED_SUBSCRIPTION_AVAILABLE, it)
    }
}

private fun encodeByteProp(
    id: Int,
    value: Int,
): ByteArray = VariableByteInt.encode(id) + byteArrayOf(value.toByte())

private fun encodeBoolProp(
    id: Int,
    value: Boolean,
): ByteArray = encodeByteProp(id, if (value) 1 else 0)

private fun encodeTwoByteProp(
    id: Int,
    value: Int,
): ByteArray = VariableByteInt.encode(id) + WireIntegers.encodeTwoByteInt(value)

private fun encodeFourByteProp(
    id: Int,
    value: Long,
): ByteArray = VariableByteInt.encode(id) + WireIntegers.encodeFourByteInt(value)

private fun encodeStringProp(
    id: Int,
    value: String,
): ByteArray = VariableByteInt.encode(id) + WireFormat.encodeUtf8String(value)

private fun encodeBinaryProp(
    id: Int,
    value: ByteArray,
): ByteArray = VariableByteInt.encode(id) + WireFormat.encodeBinaryData(value)
