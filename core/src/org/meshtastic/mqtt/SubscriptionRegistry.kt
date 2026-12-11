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

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.meshtastic.mqtt.packet.SubAck
import org.meshtastic.mqtt.packet.Subscription

internal const val CLIENT_LOG_TAG = "MqttClient"

/** Every code §3.9.3 allows in a SUBACK, and nothing else. */
private val SUBACK_REASON_CODES =
    setOf(
        ReasonCode.SUCCESS,
        ReasonCode.GRANTED_QOS_1,
        ReasonCode.GRANTED_QOS_2,
        ReasonCode.UNSPECIFIED_ERROR,
        ReasonCode.IMPLEMENTATION_SPECIFIC_ERROR,
        ReasonCode.NOT_AUTHORIZED,
        ReasonCode.TOPIC_FILTER_INVALID,
        ReasonCode.PACKET_IDENTIFIER_IN_USE,
        ReasonCode.QUOTA_EXCEEDED,
        ReasonCode.SHARED_SUBSCRIPTIONS_NOT_SUPPORTED,
        ReasonCode.SUBSCRIPTION_IDENTIFIERS_NOT_SUPPORTED,
        ReasonCode.WILDCARD_SUBSCRIPTIONS_NOT_SUPPORTED,
    )

/** The subscriptions the broker has granted this client, replayed after a reconnect. */
internal class SubscriptionRegistry(
    private val log: MqttLoggerInternal,
) {
    private val mutex = Mutex()
    private val active = mutableMapOf<String, Subscription>()

    /**
     * Record the filters the broker granted, and refuse the call if it rejected any.
     *
     * A SUBACK carries one reason code per filter, in the order they were sent (§3.9.3), so a
     * count that does not match makes every pairing a guess - that is a protocol violation and
     * nothing is recorded. The granted filters are recorded before the refusal is raised, so a
     * caller that catches [MqttException.SubscriptionRefused] keeps the subscriptions it did
     * get and [snapshot] replays exactly those.
     */
    suspend fun record(
        subscriptions: List<Subscription>,
        subAck: SubAck,
    ) {
        val paired = requireWellFormed(subscriptions, subAck)
        val granted = paired.filter { (_, code) -> isSuccessfulSubAck(code) }
        mutex.withLock {
            granted.forEach { (sub, _) -> active[sub.topicFilter] = sub }
        }
        val refused = paired.filterNot { (_, code) -> isSuccessfulSubAck(code) }
        if (refused.isNotEmpty()) {
            val byFilter = refused.associate { (sub, code) -> sub.topicFilter to code }
            log.warn(CLIENT_LOG_TAG) { "Broker refused ${byFilter.keys}: ${byFilter.values}" }
            throw MqttException.SubscriptionRefused(
                reasonCode = refused.first().second,
                message =
                    "The broker refused " +
                        byFilter.entries.joinToString { (filter, code) -> "'$filter' ($code)" },
                refused = byFilter,
                granted = granted.map { (sub, _) -> sub.topicFilter },
            )
        }
    }

    private fun requireWellFormed(
        subscriptions: List<Subscription>,
        subAck: SubAck,
    ): List<Pair<Subscription, ReasonCode>> {
        if (subAck.reasonCodes.size != subscriptions.size) {
            throw MqttException.ProtocolError(
                reasonCode = ReasonCode.PROTOCOL_ERROR,
                message =
                    "SUBACK carried ${subAck.reasonCodes.size} reason codes for " +
                        "${subscriptions.size} topic filters",
            )
        }
        val paired = subscriptions.zip(subAck.reasonCodes)
        // §3.9.3 fixes the codes a SUBACK may carry, and the decoder accepts any byte the
        // enum knows. A code from another packet's table - NO_MATCHING_SUBSCRIBERS is a
        // PUBACK code - makes the whole packet malformed, so it is refused before any of it
        // is applied: half a SUBACK would leave this client holding subscriptions the broker
        // never spoke about.
        val unexpected = paired.filterNot { (_, code) -> code in SUBACK_REASON_CODES }
        if (unexpected.isNotEmpty()) {
            throw MqttException.ProtocolError(
                reasonCode = ReasonCode.PROTOCOL_ERROR,
                message =
                    "SUBACK carried reason codes no SUBACK may carry: " +
                        unexpected.joinToString { (sub, code) -> "'${sub.topicFilter}' ($code)" },
            )
        }
        return paired
    }

    suspend fun forget(topicFilters: Array<out String>) {
        mutex.withLock {
            topicFilters.forEach { active.remove(it) }
        }
    }

    suspend fun snapshot(): List<Subscription> = mutex.withLock { active.values.toList() }

    /** Drop the subscriptions whose resubscribe reason code in [subAck] was a refusal. */
    suspend fun dropRefused(
        subs: List<Subscription>,
        subAck: SubAck,
    ) {
        // Remove subscriptions that failed on reconnect
        mutex.withLock {
            subs.zip(subAck.reasonCodes).forEach { (sub, code) ->
                if (!isSuccessfulSubAck(code)) {
                    active.remove(sub.topicFilter)
                    log.warn(CLIENT_LOG_TAG) {
                        "Subscription '${sub.topicFilter}' failed on resubscribe: $code"
                    }
                }
            }
        }
    }

    private fun isSuccessfulSubAck(code: ReasonCode): Boolean =
        code == ReasonCode.SUCCESS ||
            code == ReasonCode.GRANTED_QOS_1 ||
            code == ReasonCode.GRANTED_QOS_2
}
