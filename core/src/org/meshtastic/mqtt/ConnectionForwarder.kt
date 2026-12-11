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
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Relays one [MqttConnection]'s state, messages, auth challenges and redirects to the client-level flows. */
internal class ConnectionForwarder(
    private val scope: CoroutineScope,
    private val events: ConnectionEvents,
    private val onDisconnected: suspend () -> Unit,
    private val onRedirect: suspend (ServerRedirect) -> Unit,
) {
    private var messageForwardJob: Job? = null
    private var stateForwardJob: Job? = null
    private var authForwardJob: Job? = null
    private var redirectForwardJob: Job? = null

    fun start(conn: MqttConnection) {
        stop()

        stateForwardJob =
            scope.launch {
                conn.connectionState.collect { state ->
                    events.state.value = state
                    if (state is ConnectionState.Disconnected) {
                        onDisconnected()
                    }
                }
            }

        messageForwardJob =
            scope.launch {
                conn.incomingMessages.collect { message ->
                    events.incomingMessages.emit(message)
                }
            }

        authForwardJob =
            scope.launch {
                conn.authChallenges.collect { challenge ->
                    events.authChallenges.emit(challenge)
                }
            }

        redirectForwardJob =
            scope.launch {
                conn.serverRedirect.collect { redirect ->
                    onRedirect(redirect)
                }
            }
    }

    fun stop() {
        stateForwardJob?.cancel()
        messageForwardJob?.cancel()
        authForwardJob?.cancel()
        redirectForwardJob?.cancel()
        stateForwardJob = null
        messageForwardJob = null
        authForwardJob = null
        redirectForwardJob = null
    }
}
