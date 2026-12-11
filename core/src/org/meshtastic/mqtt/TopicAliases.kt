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
import org.meshtastic.mqtt.packet.MqttProperties
import org.meshtastic.mqtt.packet.Publish

/** Bidirectional topic alias tables for one connection (§3.3.2.3.4). */
internal class TopicAliases(
    private val config: MqttConfig,
    private val capabilities: ServerCapabilities,
) {
    private val mutex = Mutex()
    private val outbound = mutableMapOf<String, Int>()
    private val inbound = mutableMapOf<Int, String>()
    private var nextOutbound = 1

    /**
     * Apply outbound topic alias mapping for the given [topic].
     *
     * - First publish to a topic: assigns a new alias, sends both topic name and alias.
     * - Subsequent publishes: sends empty topic name with alias only.
     * - Respects the server's Topic Alias Maximum from CONNACK.
     *
     * @return Pair of (resolved topic name, updated properties).
     */
    suspend fun applyOutbound(
        topic: String,
        properties: MqttProperties,
    ): Pair<String, MqttProperties> =
        mutex.withLock {
            if (!config.useOutboundTopicAliases) return@withLock topic to properties
            if (capabilities.topicAliasMaximum <= 0) return@withLock topic to properties

            val existingAlias = outbound[topic]
            if (existingAlias != null) {
                // Topic already has an alias — send empty topic + alias
                return@withLock "" to properties.copy(topicAlias = existingAlias)
            }

            // Assign a new alias if we haven't exceeded the server's limit
            if (nextOutbound <= capabilities.topicAliasMaximum) {
                val alias = nextOutbound++
                outbound[topic] = alias
                return@withLock topic to properties.copy(topicAlias = alias)
            }

            // No more aliases available — send topic without alias
            topic to properties
        }

    /**
     * Resolve inbound topic alias from a received PUBLISH packet (§3.3.2.3.4).
     *
     * - If the packet has a topic alias with a non-empty topic: store the mapping, return the topic.
     * - If the packet has a topic alias with an empty topic: resolve from stored mapping.
     * - If the packet has no topic alias: return the topic as-is.
     */
    suspend fun resolveInbound(packet: Publish): String {
        val alias = packet.properties.topicAlias
        return if (alias != null) {
            // §3.3.2.3.4: Topic Alias greater than Topic Alias Maximum is a Protocol Error
            if (alias > config.topicAliasMaximum) {
                throw MqttConnectionException(
                    ReasonCode.TOPIC_ALIAS_INVALID,
                    "Inbound topic alias $alias exceeds advertised maximum ${config.topicAliasMaximum} (§3.3.2.3.4)",
                )
            }
            mutex.withLock {
                if (packet.topicName.isNotEmpty()) {
                    inbound[alias] = packet.topicName
                    packet.topicName
                } else {
                    inbound[alias]
                        ?: throw MqttConnectionException(
                            ReasonCode.TOPIC_ALIAS_INVALID,
                            "Unknown inbound topic alias: $alias (§3.3.2.3.4)",
                        )
                }
            }
        } else {
            packet.topicName
        }
    }

    suspend fun reset() {
        mutex.withLock {
            outbound.clear()
            inbound.clear()
            nextOutbound = 1
            capabilities.resetTopicAliasMaximum()
        }
    }
}
