/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.network

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Marks a host-owned batch's source requests, without changing its authority or dispatcher. */
suspend fun <T> withBackgroundSourceRequests(block: suspend () -> T): T = withContext(BackgroundRequests.Batch) { block() }

/** One speculative acquisition, including any already queued source ticket. Never grants admission. */
class AdjacentSourceRequests {
    private val requests = BackgroundRequests()

    suspend fun <T> run(block: suspend () -> T): T = withContext(requests) { block() }

    fun promote() { requests.background = false }
}

/** Read at each transport decision: an in-flight foreground claim promotes this same ticket. */
suspend fun isUnclaimedAdjacentRead(): Boolean {
    val requests = currentCoroutineContext()[BackgroundRequests] ?: return false
    return requests !== BackgroundRequests.Batch && requests.background
}

private class BackgroundRequests : AbstractCoroutineContextElement(Key) {
    @Volatile var background = true
    companion object Key : CoroutineContext.Key<BackgroundRequests> {
        val Batch = BackgroundRequests()
    }
}

/** One process-wide request/transaction slot per source, shared across gateway instances. */
internal object SourceRequestLanes {
    private const val MAX_FOREGROUND_OVERTAKES = 4
    private class Ticket(private val requests: BackgroundRequests?) {
        val background: Boolean get() = requests?.background == true
        val turn = CompletableDeferred<Unit>()
    }
    private class Lane {
        val waiting = ArrayDeque<Ticket>()
        var reserved: Ticket? = null
        var overtakes = 0

        fun takeNext(): Ticket? {
            val first = waiting.firstOrNull() ?: return null
            if (!first.background) {
                overtakes = 0
                return waiting.removeFirst()
            }
            if (overtakes < MAX_FOREGROUND_OVERTAKES) {
                val foreground = waiting.indexOfFirst { !it.background }
                if (foreground >= 0) {
                    overtakes++
                    return waiting.removeAt(foreground)
                }
            }
            overtakes = 0
            return waiting.removeFirst()
        }
    }

    // No queue or ticket is allocated until there is a waiter. Idle sources have no entry.
    private val uncontended = Lane()
    private val running = HashMap<String, Lane>()

    suspend inline fun <T> run(sourceId: String, block: () -> T): T {
        val context = currentCoroutineContext()
        val turn = enqueue(sourceId, context)
        try {
            turn?.await()
            context.ensureActive()
            return block()
        } finally {
            leave(sourceId, turn)
        }
    }

    private fun enqueue(sourceId: String, context: CoroutineContext): CompletableDeferred<Unit>? = synchronized(running) {
        val current = running.putIfAbsent(sourceId, uncontended) ?: return null
        val lane = if (current === uncontended) Lane().also { running[sourceId] = it } else current
        Ticket(context[BackgroundRequests]).also { lane.waiting.addLast(it) }.turn
    }

    private fun leave(sourceId: String, turn: CompletableDeferred<Unit>?) {
        val next = synchronized(running) {
            val lane = running.getValue(sourceId)
            if (turn != null && lane.reserved?.turn !== turn) {
                // Cancellation before handoff: remove only this waiter, not the active owner.
                val index = lane.waiting.indexOfFirst { it.turn === turn }
                if (index >= 0) lane.waiting.removeAt(index)
                return
            }
            lane.takeNext().also {
                if (it == null) running.remove(sourceId) else lane.reserved = it
            }
        }
        // Resume outside the monitor, including when the dispatcher runs the waiter inline.
        next?.turn?.complete(Unit)
    }
}
