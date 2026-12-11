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

/** Decode properties from wire bytes starting at [offset] for [length] bytes. */
internal fun decodeProperties(
    bytes: ByteArray,
    offset: Int,
    length: Int,
): MqttProperties {
    if (length == 0) return MqttProperties.EMPTY

    var pos = offset
    val end = offset + length
    val seenSingletons = mutableSetOf<Int>()
    val accumulator = PropertiesAccumulator(bytes)

    while (pos < end) {
        require(pos < bytes.size) {
            "Property section overflows buffer: pos=$pos, end=$end, " +
                "bodySize=${bytes.size}. Hex: ${bytes.hexDump()}"
        }
        val idResult = VariableByteInt.decode(bytes, pos)
        pos += idResult.bytesConsumed
        val propertyId = idResult.value

        // Bounds-check: the property value must start within the declared section
        require(pos <= end && pos <= bytes.size) {
            "Property 0x${propertyId.toString(radix = 16)} value overflows section: " +
                "pos=$pos, end=$end, bodySize=${bytes.size}. Hex: ${bytes.hexDump()}"
        }

        // Multi-occurrence properties: User Property and Subscription Identifier
        val isMultiOccurrence =
            propertyId == PropertyId.USER_PROPERTY ||
                propertyId == PropertyId.SUBSCRIPTION_IDENTIFIER

        if (!isMultiOccurrence) {
            require(seenSingletons.add(propertyId)) {
                "Duplicate property ID: 0x${propertyId.toString(radix = 16)}"
            }
        }

        pos += accumulator.read(propertyId, pos)
    }

    return accumulator.build()
}

/** Collects the properties of one section as they are read, one per Property Identifier (§2.2.2.2). */
private class PropertiesAccumulator(
    private val bytes: ByteArray,
) {
    private var payloadFormatIndicator = false
    private var messageExpiryInterval: Long? = null
    private var contentType: String? = null
    private var responseTopic: String? = null
    private var correlationData: ByteArray? = null
    private val subscriptionIdentifier = mutableListOf<Int>()
    private var sessionExpiryInterval: Long? = null
    private var assignedClientIdentifier: String? = null
    private var serverKeepAlive: Int? = null
    private var authenticationMethod: String? = null
    private var authenticationData: ByteArray? = null
    private var requestProblemInformation: Boolean? = null
    private var willDelayInterval: Long? = null
    private var requestResponseInformation: Boolean? = null
    private var responseInformation: String? = null
    private var serverReference: String? = null
    private var reasonString: String? = null
    private var receiveMaximum: Int? = null
    private var topicAliasMaximum: Int? = null
    private var topicAlias: Int? = null
    private var maximumQos: Int? = null
    private var retainAvailable: Boolean? = null
    private val userProperties = mutableListOf<Pair<String, String>>()
    private var maximumPacketSize: Long? = null
    private var wildcardSubscriptionAvailable: Boolean? = null
    private var subscriptionIdentifiersAvailable: Boolean? = null
    private var sharedSubscriptionAvailable: Boolean? = null

    /** Decode the value of property [id] at [pos] and return the number of bytes it occupied. */
    fun read(
        id: Int,
        pos: Int,
    ): Int =
        when (id) {
            PropertyId.PAYLOAD_FORMAT_INDICATOR -> boolean(pos) { payloadFormatIndicator = it }
            PropertyId.MESSAGE_EXPIRY_INTERVAL -> fourByte(pos) { messageExpiryInterval = it }
            PropertyId.CONTENT_TYPE -> string(pos) { contentType = it }
            PropertyId.RESPONSE_TOPIC -> string(pos) { responseTopic = it }
            PropertyId.CORRELATION_DATA -> binary(pos) { correlationData = it }
            PropertyId.SUBSCRIPTION_IDENTIFIER -> variableByte(pos) { subscriptionIdentifier.add(it) }
            PropertyId.SESSION_EXPIRY_INTERVAL -> fourByte(pos) { sessionExpiryInterval = it }
            PropertyId.ASSIGNED_CLIENT_IDENTIFIER -> string(pos) { assignedClientIdentifier = it }
            PropertyId.SERVER_KEEP_ALIVE -> twoByte(pos) { serverKeepAlive = it }
            PropertyId.AUTHENTICATION_METHOD -> string(pos) { authenticationMethod = it }
            PropertyId.AUTHENTICATION_DATA -> binary(pos) { authenticationData = it }
            PropertyId.REQUEST_PROBLEM_INFORMATION -> boolean(pos) { requestProblemInformation = it }
            PropertyId.WILL_DELAY_INTERVAL -> fourByte(pos) { willDelayInterval = it }
            PropertyId.REQUEST_RESPONSE_INFORMATION -> boolean(pos) { requestResponseInformation = it }
            PropertyId.RESPONSE_INFORMATION -> string(pos) { responseInformation = it }
            PropertyId.SERVER_REFERENCE -> string(pos) { serverReference = it }
            PropertyId.REASON_STRING -> string(pos) { reasonString = it }
            PropertyId.RECEIVE_MAXIMUM -> twoByte(pos) { receiveMaximum = it }
            PropertyId.TOPIC_ALIAS_MAXIMUM -> twoByte(pos) { topicAliasMaximum = it }
            PropertyId.TOPIC_ALIAS -> twoByte(pos) { topicAlias = it }
            PropertyId.MAXIMUM_QOS -> oneByte(pos) { maximumQos = it }
            PropertyId.RETAIN_AVAILABLE -> boolean(pos) { retainAvailable = it }
            PropertyId.USER_PROPERTY -> stringPair(pos) { key, value -> userProperties.add(key to value) }
            PropertyId.MAXIMUM_PACKET_SIZE -> fourByte(pos) { maximumPacketSize = it }
            PropertyId.WILDCARD_SUBSCRIPTION_AVAILABLE -> boolean(pos) { wildcardSubscriptionAvailable = it }
            PropertyId.SUBSCRIPTION_IDENTIFIERS_AVAILABLE -> boolean(pos) { subscriptionIdentifiersAvailable = it }
            PropertyId.SHARED_SUBSCRIPTION_AVAILABLE -> boolean(pos) { sharedSubscriptionAvailable = it }
            else -> throw IllegalArgumentException("Unknown property ID: 0x${id.toString(radix = 16)}")
        }

    private inline fun boolean(
        pos: Int,
        set: (Boolean) -> Unit,
    ): Int {
        set(decodeBooleanByte(bytes, pos))
        return 1
    }

    private inline fun oneByte(
        pos: Int,
        set: (Int) -> Unit,
    ): Int {
        set(bytes.u8(pos))
        return 1
    }

    private inline fun twoByte(
        pos: Int,
        set: (Int) -> Unit,
    ): Int {
        set(WireIntegers.decodeTwoByteInt(bytes, pos))
        return TWO_BYTE_SIZE
    }

    private inline fun fourByte(
        pos: Int,
        set: (Long) -> Unit,
    ): Int {
        set(WireIntegers.decodeFourByteInt(bytes, pos))
        return FOUR_BYTE_SIZE
    }

    private inline fun variableByte(
        pos: Int,
        set: (Int) -> Unit,
    ): Int {
        val result = VariableByteInt.decode(bytes, pos)
        set(result.value)
        return result.bytesConsumed
    }

    private inline fun string(
        pos: Int,
        set: (String) -> Unit,
    ): Int {
        val (value, consumed) = WireFormat.decodeUtf8String(bytes, pos)
        set(value)
        return consumed
    }

    private inline fun binary(
        pos: Int,
        set: (ByteArray) -> Unit,
    ): Int {
        val (value, consumed) = WireFormat.decodeBinaryData(bytes, pos)
        set(value)
        return consumed
    }

    private inline fun stringPair(
        pos: Int,
        set: (String, String) -> Unit,
    ): Int {
        val (key, value, consumed) = WireFormat.decodeStringPair(bytes, pos)
        set(key, value)
        return consumed
    }

    fun build(): MqttProperties =
        MqttProperties(
            payloadFormatIndicator = payloadFormatIndicator,
            messageExpiryInterval = messageExpiryInterval,
            contentType = contentType,
            responseTopic = responseTopic,
            correlationData = correlationData,
            subscriptionIdentifier = subscriptionIdentifier,
            sessionExpiryInterval = sessionExpiryInterval,
            assignedClientIdentifier = assignedClientIdentifier,
            serverKeepAlive = serverKeepAlive,
            authenticationMethod = authenticationMethod,
            authenticationData = authenticationData,
            requestProblemInformation = requestProblemInformation,
            willDelayInterval = willDelayInterval,
            requestResponseInformation = requestResponseInformation,
            responseInformation = responseInformation,
            serverReference = serverReference,
            reasonString = reasonString,
            receiveMaximum = receiveMaximum,
            topicAliasMaximum = topicAliasMaximum,
            topicAlias = topicAlias,
            maximumQos = maximumQos,
            retainAvailable = retainAvailable,
            userProperties = userProperties,
            maximumPacketSize = maximumPacketSize,
            wildcardSubscriptionAvailable = wildcardSubscriptionAvailable,
            subscriptionIdentifiersAvailable = subscriptionIdentifiersAvailable,
            sharedSubscriptionAvailable = sharedSubscriptionAvailable,
        )
}

private fun decodeBooleanByte(
    bytes: ByteArray,
    offset: Int,
): Boolean {
    require(offset < bytes.size) {
        "Not enough bytes for boolean at offset $offset " +
            "(bodySize=${bytes.size}). Hex: ${bytes.hexDump()}"
    }
    val b = bytes.u8(offset)
    require(b == 0 || b == 1) {
        "Malformed boolean value 0x${b.toString(radix = 16)} at offset $offset (§1.5.1.4). " +
            "Hex: ${bytes.hexDump()}"
    }
    return b == 1
}
