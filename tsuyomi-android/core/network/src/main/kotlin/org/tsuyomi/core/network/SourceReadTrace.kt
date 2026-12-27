/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.network

import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/** Host-only scalar diagnostics. Disabled until the debuggable application installs a sink. */
object SourceReadTrace {
    enum class Operation { ACCOUNT, FAVORITES, HISTORY, HOME, DETAIL, DIRECTORY, CHAPTER, CHAPTER_PREFETCH }
    enum class Stage {
        ACTION, AUTHORITY_CAPTURE, AUTHORITY_ADMISSION, ACCOUNT_PREREQUISITE, ACCOUNT_PUBLICATION,
        REQUEST_POLICY, LANE_WAIT, LANE_ADMISSION, REQUEST_COOKIE_CUSTODY, PHYSICAL_REQUEST,
        NATIVE_VALIDATION, DNS, ADDRESS_ADMISSION, TCP_CREATE, TCP_CONNECT, TLS_CREATE,
        TLS_HANDSHAKE, HOSTNAME_VERIFICATION, NATIVE_ACCEPTANCE, REQUEST_WRITE, REQUEST_FLUSH,
        STATUS_READ, HEADERS_READ, BODY_READ, RESPONSE_COMPLETE, RESPONSE_COOKIE_CUSTODY,
        DECODE, PUBLIC_RESPONSE_VIEW, PARSER, RESPONSE_CLASSIFICATION, PROJECTION_VALIDATION, PAGE_COMPLETE,
        LIST_VALIDATION, LIST_COMPLETE, PUBLICATION_ADMISSION, MIRROR_PUBLICATION, SNAPSHOT_PUBLICATION,
        PREFETCH_SETTLE, PREFETCH_PREPARED, PREFETCH_HANDOFF, CHAPTER_MEMORY_HIT,
        CANCELLATION, CLEANUP,
    }
    enum class Outcome { BEGIN, PASS, PROGRESS, FAIL, CANCEL, END }
    enum class Reason {
        NONE, INVALID_REQUEST, DISALLOWED_ORIGIN, HEADER_DISALLOWED,
        BODY_LIMIT, RESPONSE_LIMIT, OFFLINE, TIMEOUT, CANCELLED, REDIRECT_LIMIT,
        REDIRECT_DISALLOWED, OFFLINE_MISS, DECODE, TRANSPORT, BAD_RECORD_MAC,
        TLS_HANDSHAKE, TLS_PROTOCOL, TLS_PEER, HOSTNAME_REJECTED, IO,
        WATCHDOG, PARENT_JOB, AUTHORITY_RETIRED, COOKIE_CUSTODY_RETIRED, DNS_DEADLINE, SOURCE_FAILURE,
        LOGIN_REQUIRED, SESSION_EXPIRED, VERIFICATION_REQUIRED, MALFORMED, UNSUPPORTED,
        INCOMPLETE, CAPPED, ACCESS_DENIED, METHOD_REJECTED, SERVER_UNAVAILABLE, MAINTENANCE,
        INVALID_INPUT, UPGRADE_REQUIRED, RATE_LIMITED, EMPTY_CONTENT, CURSOR_EXPIRED,
    }
    enum class Protocol { HTTP_1_1, HTTP_2 }
    data class Event(
        val operationId: Long, val readId: Long, val requestId: Long, val operation: Operation,
        val stage: Stage, val outcome: Outcome, val reason: Reason, val elapsedUs: Long,
        val firstStage: Stage?, val firstReason: Reason, val firstRequestId: Long,
        val status: Int, val bytes: Int, val reads: Int, val count: Int,
        val owned: Boolean?, val open: Boolean?,
        val droppedEvents: Int = 0,
        val host: String? = null,
        val protocol: Protocol? = null,
        val reusedConnection: Boolean? = null,
        val exceptionClass: String? = null,
        val frames: List<String> = emptyList(),
    )
    @Volatile private var sink: ((Event) -> Unit)? = null
    private val ids = AtomicLong()

    /** Only the application bootstrap may enable this; lower modules never choose debug policy. */
    @Synchronized fun installDebugSink(debugSink: (Event) -> Unit) {
        if (sink != null) return
        // One process-owned daemon; producers only offer bounded scalars and never invoke Logcat.
        try {
            val queue = ArrayBlockingQueue<Event>(256)
            val dropped = AtomicLong()
            val producer: (Event) -> Unit = { event -> if (!queue.offer(event)) dropped.incrementAndGet(); Unit }
            val consumer = Thread({
                while (true) {
                    var omitted = 0L
                    try {
                        val event = queue.take()
                        omitted = dropped.getAndSet(0)
                        debugSink(if (omitted == 0L) event else event.copy(droppedEvents = omitted.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()))
                    } catch (_: Throwable) {
                        dropped.addAndGet(omitted + 1) // Count lost sink deliveries as well as queue pressure.
                    }
                }
            }, "TsuyomiReadTrace")
            consumer.isDaemon = true
            consumer.start()
            sink = producer
        } catch (_: Throwable) { /* Failed diagnostics setup leaves source execution uninstrumented. */ }
    }

    private class Context(val handle: Handle) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Context>
    }
    private class OperationState(val id: Long, val sink: (Event) -> Unit) {
        val started = System.nanoTime()
        var firstStage: Stage? = null
        var firstReason = Reason.NONE
        var firstRequestId = 0L
    }
    class Handle private constructor(private val state: OperationState, private val readId: Long,
        private val operation: Operation, private val requestId: Long = 0) {
        private var stage = Stage.ACTION
        private var status = 0
        private var bytes = 0
        private var reads = 0
        private var progressEvents = 0
        private var nextProgress = 64 * 1024
        private var failed = false
        private var active = true
        private var host: String? = null
        private var protocol: Protocol? = null
        private var reusedConnection: Boolean? = null
        private var exceptionClass: String? = null
        private var frames: List<String> = emptyList()
        @Synchronized fun target(value: String) {
            host = value.takeIf { it.length <= 253 && it.all { c -> c.isLetterOrDigit() && c.code < 128 || c in ".-:" } }
        }
        @Synchronized fun connection(value: Protocol, reused: Boolean) {
            protocol = value; reusedConnection = reused
        }
        @Synchronized fun failure(error: Throwable) {
            if (failed || !active) return
            exceptionClass = error.javaClass.name.take(160)
            frames = error.stackTrace.asSequence().filter { it.className.startsWith("org.tsuyomi.") }
                .take(5).map { "${it.className.take(160)}.${it.methodName.take(80)}:${it.lineNumber}" }.toList()
            failure(reason(error))
        }
        @Synchronized fun begin(stage: Stage) { this.stage = stage; emit(stage, Outcome.BEGIN) }
        @Synchronized fun pass(stage: Stage, count: Int = 0) { this.stage = stage; emit(stage, Outcome.PASS, count = count) }
        @Synchronized fun physical(): Handle {
            val physical = Handle(state, readId, operation, ids.incrementAndGet())
            physical.begin(Stage.PHYSICAL_REQUEST)
            return physical
        }
        @Synchronized fun status(value: Int) { status = value.coerceIn(0, 599) }
        @Synchronized fun read(count: Int) {
            reads = (reads.toLong() + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            bytes = (bytes.toLong() + count.coerceAtLeast(0)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            if (bytes >= nextProgress && progressEvents < 8) {
                progressEvents++; nextProgress = (bytes.toLong() + 64 * 1024).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                emit(Stage.BODY_READ, Outcome.PROGRESS)
            }
        }
        @Synchronized fun failure(reason: Reason) {
            if (failed || !active) return
            failed = true
            synchronized(state) {
                if (state.firstStage == null) {
                    state.firstStage = stage; state.firstReason = reason; state.firstRequestId = requestId
                }
            }
            emit(stage, when (reason) {
                Reason.CANCELLED, Reason.PARENT_JOB, Reason.WATCHDOG,
                Reason.AUTHORITY_RETIRED, Reason.COOKIE_CUSTODY_RETIRED -> Outcome.CANCEL
                else -> Outcome.FAIL
            }, reason)
        }
        @Synchronized fun cancellation(reason: Reason, owned: Boolean? = null, open: Boolean? = null) {
            // Initiation is not itself evidence of failure; the actual cancelling job/catch is.
            if (!active) return
            emit(Stage.CANCELLATION, Outcome.BEGIN, reason, owned = owned, open = open)
        }
        @Synchronized fun cancelled(reason: Reason, owned: Boolean? = null) {
            if (!active) return
            failure(reason)
            emit(Stage.CANCELLATION, Outcome.PASS, reason, owned = owned)
        }
        @Synchronized fun cleanup(owned: Boolean, open: Boolean?) {
            emit(Stage.CLEANUP, Outcome.END, owned = owned, open = open)
        }
        @Synchronized fun end() { emit(stage, if (failed) Outcome.FAIL else Outcome.END) }
        @Synchronized fun endAction() { emit(Stage.ACTION, if (failed) Outcome.FAIL else Outcome.END) }
        @Synchronized internal fun retire() { active = false }
        @Synchronized internal fun adopt(physical: Handle) {
            synchronized(physical) {
                status = physical.status
                bytes = physical.bytes; reads = physical.reads; stage = physical.stage
                host = physical.host; protocol = physical.protocol; reusedConnection = physical.reusedConnection
                if (physical.exceptionClass != null) {
                    exceptionClass = physical.exceptionClass; frames = physical.frames
                }
            }
        }
        private fun emit(stage: Stage, outcome: Outcome, reason: Reason = Reason.NONE, count: Int = 0,
            owned: Boolean? = null, open: Boolean? = null) {
            try {
                synchronized(state) {
                    state.sink(Event(state.id, readId, requestId, operation, stage, outcome, reason,
                        ((System.nanoTime() - state.started) / 1000).coerceAtLeast(0),
                        state.firstStage, state.firstReason, state.firstRequestId, status, bytes, reads,
                        count.coerceAtLeast(0), owned, open, host = host, protocol = protocol,
                        reusedConnection = reusedConnection, exceptionClass = exceptionClass, frames = frames))
                }
            } catch (_: Throwable) { /* Diagnostics cannot alter source results or cancellation. */ }
        }
        companion object {
            internal fun root(id: Long, operation: Operation, sink: (Event) -> Unit): Handle =
                Handle(OperationState(id, sink), 0, operation)
            internal fun child(parent: Handle, operation: Operation): Handle = Handle(parent.state, ids.incrementAndGet(), operation)
        }
    }
    suspend fun current(): Handle? = if (sink == null) null else currentCoroutineContext()[Context]?.handle

    /** Always fresh: unrelated automatic route reads cannot borrow a previous action's context. */
    suspend fun <T> operation(operation: Operation, block: suspend () -> T): T {
        val enabled = sink ?: return block()
        val handle = Handle.root(ids.incrementAndGet(), operation, enabled)
        return try {
            withContext(Context(handle)) {
                handle.begin(Stage.ACTION)
                block()
            }
        } catch (error: Throwable) {
            handle.failure(error); throw error
        } finally { handle.endAction() }
    }
    suspend fun <T> read(operation: Operation, block: suspend () -> T): T {
        if (sink == null) return block()
        val parent = current() ?: return operation(operation) { read(operation, block) }
        val handle = Handle.child(parent, operation)
        return try { withContext(Context(handle)) { block() } }
        catch (error: Throwable) { handle.failure(error); throw error }
        finally { handle.end() }
    }
    /** A distinct immutable request identity fences late watchdog events from the next redirect. */
    suspend fun <T> handoff(block: suspend () -> T): T {
        val parent = current() ?: return block()
        val physical = parent.physical()
        return withContext(Context(physical)) {
            try { block() }
            catch (error: Throwable) { physical.failure(error); throw error }
            finally { physical.retire(); parent.adopt(physical) }
        }
    }
    fun sourceReason(code: String): Reason = when (code) {
        "login-required" -> Reason.LOGIN_REQUIRED
        "session-expired" -> Reason.SESSION_EXPIRED
        "verification-required" -> Reason.VERIFICATION_REQUIRED
        "malformed" -> Reason.MALFORMED
        "unsupported" -> Reason.UNSUPPORTED
        "incomplete" -> Reason.INCOMPLETE
        "capped" -> Reason.CAPPED
        "access-denied" -> Reason.ACCESS_DENIED
        "method-rejected" -> Reason.METHOD_REJECTED
        "server-unavailable" -> Reason.SERVER_UNAVAILABLE
        "maintenance" -> Reason.MAINTENANCE
        "cancelled" -> Reason.CANCELLED
        "invalid-input" -> Reason.INVALID_INPUT
        "upgrade-required" -> Reason.UPGRADE_REQUIRED
        "rate-limited" -> Reason.RATE_LIMITED
        "empty-content" -> Reason.EMPTY_CONTENT
        "cursor-expired" -> Reason.CURSOR_EXPIRED
        else -> Reason.SOURCE_FAILURE
    }
    fun reason(error: Throwable): Reason = try {
        when (error) {
            is HostRequestDeadlineExceeded -> Reason.WATCHDOG
            is CancellationException -> when (error.message) {
                "Native cookie authority retired" -> Reason.COOKIE_CUSTODY_RETIRED
                "Source owner retired", "Source authority retired", "Source unavailable", "Favorites readback retired",
                "Favorites pull retired" -> Reason.AUTHORITY_RETIRED
                else -> Reason.PARENT_JOB
            }
            is SocketTimeoutException -> Reason.TIMEOUT
            is HostNetworkException -> when (error.error) {
                HostNetworkError.INVALID_REQUEST -> Reason.INVALID_REQUEST
                HostNetworkError.DISALLOWED_ORIGIN -> Reason.DISALLOWED_ORIGIN
                HostNetworkError.HEADER_DISALLOWED -> Reason.HEADER_DISALLOWED
                HostNetworkError.BODY_LIMIT -> Reason.BODY_LIMIT
                HostNetworkError.RESPONSE_LIMIT -> Reason.RESPONSE_LIMIT
                HostNetworkError.OFFLINE -> Reason.OFFLINE
                HostNetworkError.TIMEOUT -> Reason.TIMEOUT
                HostNetworkError.CANCELLED -> Reason.CANCELLED
                HostNetworkError.REDIRECT_LIMIT -> Reason.REDIRECT_LIMIT
                HostNetworkError.REDIRECT_DISALLOWED -> Reason.REDIRECT_DISALLOWED
                HostNetworkError.OFFLINE_MISS -> Reason.OFFLINE_MISS
                HostNetworkError.DECODE -> Reason.DECODE
                HostNetworkError.TRANSPORT -> Reason.TRANSPORT
            }
            is javax.net.ssl.SSLPeerUnverifiedException -> Reason.TLS_PEER
            is javax.net.ssl.SSLException -> {
                // Inspect in RAM only. Neither this text nor the throwable is retained or emitted.
                if (error.message?.contains("bad record mac", ignoreCase = true) == true ||
                    error.message?.contains("BAD_RECORD_MAC", ignoreCase = true) == true) Reason.BAD_RECORD_MAC
                else if (error is javax.net.ssl.SSLHandshakeException) Reason.TLS_HANDSHAKE else Reason.TLS_PROTOCOL
            }
            is IOException -> Reason.IO
            else -> Reason.SOURCE_FAILURE
        }
    } catch (_: Throwable) { Reason.SOURCE_FAILURE }
}
