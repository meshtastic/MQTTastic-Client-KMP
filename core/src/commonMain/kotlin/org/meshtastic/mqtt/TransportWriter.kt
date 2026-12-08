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

import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.meshtastic.mqtt.packet.Disconnect
import org.meshtastic.mqtt.packet.MqttPacket
import org.meshtastic.mqtt.packet.encode
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The only writer to a connection's transport, and the only path that closes it during connection teardown.
 * A failed connection attempt in `ConnectionOpener` closes its transport directly.
 *
 * The transport's byte channel is single-writer (AGENTS.md, "Single-writer discipline"): every send
 * and the teardown that closes the socket go through [sendMutex] here, together with the read loop
 * and keepalive jobs that [shutdown] has to stop first.
 */
internal class TransportWriter(
    private val transport: MqttTransport,
    private val version: MqttProtocolVersion,
    private val capabilities: ServerCapabilities,
    private val log: MqttLoggerInternal,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private val sendMutex = Mutex()
    private var lastSendMark: TimeMark = timeSource.markNow()

    var readLoopJob: Job? = null
    var keepAliveJob: Job? = null

    /** Send a packet over the transport, guarded by [sendMutex] for wire-level serialization. */
    suspend fun send(packet: MqttPacket) {
        sendMutex.withLock { sendLocked(packet) }
    }

    /** Milliseconds since the last packet was written, read under [sendMutex]. */
    suspend fun millisSinceLastSend(): Long = sendMutex.withLock { lastSendMark.elapsedNow().inWholeMilliseconds }

    /**
     * Write a packet to the transport. The caller must already hold [sendMutex].
     *
     * Only [send] and [shutdown] call this: teardown sends its DISCONNECT inside the same lock
     * acquisition that closes the socket, so nothing can slip onto the wire — or into the underlying
     * byte channel — between the two.
     */
    private suspend fun sendLocked(packet: MqttPacket) {
        val bytes = packet.encode(version)

        // Enforce broker's Maximum Packet Size on outbound packets (§3.2.2.3.6)
        capabilities.maximumPacketSize?.let { maxSize ->
            require(bytes.size <= maxSize) {
                "Outbound ${packet.packetType} (${bytes.size} bytes) exceeds server " +
                    "Maximum Packet Size ($maxSize) (§3.2.2.3.6)"
            }
        }

        log.trace(CONNECTION_LOG_TAG) { "Sending ${packet.packetType} (${bytes.size} bytes)" }
        transport.send(bytes)
        lastSendMark = timeSource.markNow()
    }

    /**
     * Close the transport without ever overlapping an in-flight write.
     *
     * The transport's byte channel is single-writer. Ktor's is not merely undocumented on this
     * point — closing a socket while another coroutine sits inside `writeFully`/`flush` mutates
     * one kotlinx.io segment list from two coroutines and corrupts it, surfacing as
     * `Segment.compact` "Check failed." or a NullPointerException deep inside the TLS record
     * writer (YouTrack KTOR-7729, still open upstream). So teardown has to join the same
     * single-writer discipline as [send] rather than run beside it.
     *
     * Order matters:
     * 1. Take [sendMutex]. No writer is inside `transport.send` once it is held.
     * 2. Cancel the read loop and keepalive *while holding it*, so the keepalive can only ever be
     *    cancelled parked in `delay` — never midway through a write — and join them so a cancelled
     *    writer cannot resume after the socket is gone.
     * 3. Write [disconnect], if any, and close the transport, still under the lock.
     *
     * If a writer is wedged (a dead peer with a full socket buffer blocks `writeFully` until the
     * TCP timeout), waiting for it forever would hang teardown and, with auto-reconnect, the
     * client. So the wait is bounded by [MqttConnection.WRITER_QUIESCE_TIMEOUT_MS]; past that the
     * socket is closed regardless — which is also what unblocks the stuck writer — and the
     * DISCONNECT is skipped, since writing it is exactly the unsafe act being avoided.
     *
     * Every other wait here is bounded for the same reason: the job joins by
     * [MqttConnection.JOB_JOIN_TIMEOUT_MS], and the DISCONNECT write itself, which the same dead
     * peer would otherwise block indefinitely while holding teardown open.
     *
     * The body is [NonCancellable] because the read loop and keepalive both call this and it
     * cancels them: on a plain context every suspension point after step 2 would abort and leak
     * the socket.
     */
    suspend fun shutdown(disconnect: Disconnect? = null) {
        // Captured before entering NonCancellable — inside it, the current Job is the
        // withContext coroutine rather than the read-loop/keepalive job we must not join.
        val callerJob = currentCoroutineContext()[Job]
        withContext(NonCancellable) {
            val quiesced =
                withTimeoutOrNull(MqttConnection.WRITER_QUIESCE_TIMEOUT_MS) {
                    sendMutex.lock()
                    true
                } != null
            if (!quiesced) {
                log.warn(CONNECTION_LOG_TAG) {
                    "Writer still in flight after ${MqttConnection.WRITER_QUIESCE_TIMEOUT_MS}ms — closing transport anyway"
                }
            }
            try {
                stopBackgroundJobs(callerJob)
                if (disconnect != null && quiesced && transport.isConnected) {
                    try {
                        // Bounded: the same dead peer that blocks a publish blocks this write, and
                        // the close that follows is what frees the socket. Abandoning the write
                        // does not reopen the race — this coroutine holds the lock, so the
                        // abandoned write and the close are sequential on one writer.
                        withTimeoutOrNull(MqttConnection.WRITER_QUIESCE_TIMEOUT_MS) { sendLocked(disconnect) }
                    } catch (
                        _: Exception,
                    ) {
                        // Best-effort DISCONNECT — the transport may already be broken
                    }
                }
                transport.close()
            } finally {
                if (quiesced) sendMutex.unlock()
            }
        }
    }

    /**
     * Cancel and join the read loop and keepalive jobs.
     *
     * [callerJob] is the job this teardown is running on, if any; it is cancelled but not joined,
     * because the read loop and the keepalive both reach here through the fatal-error handler and a
     * job cannot join itself.
     */
    private suspend fun stopBackgroundJobs(callerJob: Job?) {
        val jobs = listOfNotNull(keepAliveJob, readLoopJob)
        keepAliveJob = null
        readLoopJob = null
        jobs.forEach { it.cancel() }
        jobs.filter { it !== callerJob }.forEach { job ->
            // Bounded, because cancelling a job does not interrupt a NonCancellable section: a
            // read loop already inside its own teardown runs that to completion first, and an
            // unbounded join would stack its budget onto ours and delay a reconnect. Giving up
            // on the join is safe — [sendMutex] is held for the rest of the teardown, so a job
            // that outlives this wait cannot reach the transport's writer either way.
            if (withTimeoutOrNull(MqttConnection.JOB_JOIN_TIMEOUT_MS) { job.join() } == null) {
                log.warn(CONNECTION_LOG_TAG) {
                    "Background job did not finish within ${MqttConnection.JOB_JOIN_TIMEOUT_MS}ms — closing anyway"
                }
            }
        }
    }
}
