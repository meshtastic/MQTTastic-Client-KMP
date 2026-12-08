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
package org.meshtastic.mqtt.sample

import org.meshtastic.mqtt.QoS

fun MqttSampleViewModel.updateBrokerUri(value: String) = updateState { it.copy(brokerUri = value) }

fun MqttSampleViewModel.updateClientId(value: String) = updateState { it.copy(clientId = value) }

fun MqttSampleViewModel.updateUsername(value: String) = updateState { it.copy(username = value) }

fun MqttSampleViewModel.updatePassword(value: String) = updateState { it.copy(password = value) }

fun MqttSampleViewModel.updateSubscribeTopic(value: String) = updateState { it.copy(subscribeTopic = value) }

fun MqttSampleViewModel.updateSubscribeQos(value: QoS) = updateState { it.copy(subscribeQos = value) }

fun MqttSampleViewModel.updatePublishTopic(value: String) = updateState { it.copy(publishTopic = value) }

fun MqttSampleViewModel.updatePublishMessage(value: String) = updateState { it.copy(publishMessage = value) }

fun MqttSampleViewModel.updatePublishQos(value: QoS) = updateState { it.copy(publishQos = value) }

fun MqttSampleViewModel.updatePublishRetain(value: Boolean) = updateState { it.copy(publishRetain = value) }
