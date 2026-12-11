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
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow

/** What every collaborator of one connection shares: its coroutine scope, transport, configuration, log and events. */
internal class ConnectionEnv(
    val scope: CoroutineScope,
    val transport: MqttTransport,
    val config: MqttConfig,
    val log: MqttLoggerInternal,
    val events: ConnectionEvents,
)

/** The observable outputs of one connection: its state and the flows its read loop feeds. */
internal class ConnectionEvents {
    val state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected.Idle)

    val incomingMessages =
        MutableSharedFlow<MqttMessage>(
            extraBufferCapacity = MqttConnection.INCOMING_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

    val authChallenges =
        MutableSharedFlow<AuthChallenge>(
            extraBufferCapacity = MqttConnection.AUTH_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

    val serverRedirect =
        MutableSharedFlow<ServerRedirect>(
            extraBufferCapacity = 1,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
}
