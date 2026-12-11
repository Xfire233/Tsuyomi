/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val FOLDER_FRESHNESS_MILLIS: Long = 30L * 60L * 1000L
internal const val DETAIL_FRESHNESS_MILLIS: Long = 15L * 60L * 1000L

internal enum class FreshnessDecision {
    FRESH_USE_CACHE,
    STALE_FETCH,
    OFFLINE_USE_CACHE,
}

/**
 * Evaluates cache freshness independently of transport execution.
 *
 * When [isOnline] is `false`, always returns [FreshnessDecision.OFFLINE_USE_CACHE] so automatic
 * freshness checks never issue network requests offline; callers handling an explicit
 * [manualRefresh] while offline decide whether to surface an offline error or preserve cached data.
 * Callers remain responsible for auth, owner/package admission, and rate-limit enforcement.
 */
internal fun evaluateFreshness(
    fetchedAtEpochMillis: Long?,
    nowEpochMillis: Long,
    thresholdMillis: Long,
    isOnline: Boolean,
    manualRefresh: Boolean,
    requiresVerificationOrUid: Boolean,
    isCompleteSnapshot: Boolean = true,
): FreshnessDecision {
    if (!isOnline) return FreshnessDecision.OFFLINE_USE_CACHE
    if (manualRefresh) return FreshnessDecision.STALE_FETCH
    if (requiresVerificationOrUid) return FreshnessDecision.STALE_FETCH
    if (!isCompleteSnapshot) return FreshnessDecision.STALE_FETCH
    if (fetchedAtEpochMillis == null || fetchedAtEpochMillis <= 0L) return FreshnessDecision.STALE_FETCH
    if (nowEpochMillis < fetchedAtEpochMillis) return FreshnessDecision.STALE_FETCH
    if (thresholdMillis <= 0L) return FreshnessDecision.STALE_FETCH
    return if (nowEpochMillis - fetchedAtEpochMillis < thresholdMillis) {
        FreshnessDecision.FRESH_USE_CACHE
    } else {
        FreshnessDecision.STALE_FETCH
    }
}

internal fun isNetworkOnline(context: Context): Boolean {
    if (context.checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE) != PackageManager.PERMISSION_GRANTED) {
        return false
    }
    return try {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = connectivity.activeNetwork ?: return false
        connectivity.getNetworkCapabilities(network)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    } catch (_: SecurityException) {
        false
    }
}

internal enum class SourceRequestIntent {
    FOLDER_PULL,
    DETAIL,
    DIRECTORY,
}

internal data class SourceRequestKey(
    val sourceId: String,
    val durableOwner: String,
    val ownerGeneration: String,
    val targetKey: String,
    val intent: SourceRequestIntent,
)

internal class CoalescedOwnerRetiredCancellation(message: String) : CancellationException(message)

internal fun Throwable.isCoalescedOwnerRetired(): Boolean =
    generateSequence(this) { it.cause }.any { it is CoalescedOwnerRetiredCancellation }

/**
 * Coalesces identical in-flight source freshness requests across concurrent observers while keeping
 * per-caller cancellation isolated until the last observer cancels, and never sharing completed,
 * failed, or cancelled results with subsequent callers.
 */
internal class SourceRequestCoalescer(
    private val scope: CoroutineScope,
) {
    private sealed interface CoalescedOutcome {
        data class Value(val value: Any?) : CoalescedOutcome
        data class Failure(val error: Throwable) : CoalescedOutcome
    }

    private class InFlightRequest(
        val deferred: Deferred<CoalescedOutcome>,
        var observers: Int = 0,
        var retired: Boolean = false,
    )

    private val lock = Any()
    private val inFlight = mutableMapOf<SourceRequestKey, InFlightRequest>()

    suspend fun <T> coalesce(key: SourceRequestKey, block: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        val entry = synchronized(lock) {
            val existing = inFlight[key]?.takeIf {
                !it.retired && !it.deferred.isCompleted && !it.deferred.isCancelled
            }
            if (existing != null) {
                existing.observers += 1
                existing
            } else {
                lateinit var created: InFlightRequest
                val deferred = scope.async(start = CoroutineStart.LAZY) {
                    try {
                        try {
                            CoalescedOutcome.Value(block())
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Throwable) {
                            if (error is VirtualMachineError) throw error
                            CoalescedOutcome.Failure(error)
                        }
                    } finally {
                        synchronized(lock) {
                            created.retired = true
                            if (inFlight[key] === created) inFlight.remove(key)
                        }
                    }
                }
                created = InFlightRequest(deferred = deferred, observers = 1)
                if (!deferred.isCancelled) {
                    inFlight[key] = created
                }
                created
            }
        }
        try {
            entry.deferred.start()
            return when (val outcome = entry.deferred.await()) {
                is CoalescedOutcome.Value -> {
                    @Suppress("UNCHECKED_CAST")
                    outcome.value as T
                }
                is CoalescedOutcome.Failure -> throw outcome.error
            }
        } finally {
            val toCancel = synchronized(lock) {
                entry.observers -= 1
                if (entry.observers <= 0) {
                    entry.retired = true
                    if (inFlight[key] === entry) inFlight.remove(key)
                    if (!entry.deferred.isCompleted && !entry.deferred.isCancelled) entry.deferred else null
                } else {
                    if (entry.deferred.isCompleted || entry.deferred.isCancelled) {
                        entry.retired = true
                        if (inFlight[key] === entry) inFlight.remove(key)
                    }
                    null
                }
            }
            toCancel?.cancel(CancellationException("All coalesced callers cancelled"))
        }
    }

    fun cancelOwner(sourceId: String) {
        val toCancel = synchronized(lock) {
            val iterator = inFlight.entries.iterator()
            buildList {
                while (iterator.hasNext()) {
                    val (key, entry) = iterator.next()
                    if (key.sourceId == sourceId) {
                        entry.retired = true
                        iterator.remove()
                        add(entry.deferred)
                    }
                }
            }
        }
        toCancel.forEach { it.cancel(CoalescedOwnerRetiredCancellation("Source owner retired")) }
    }

    fun cancelAll() {
        val toCancel = synchronized(lock) {
            inFlight.values.map { entry ->
                entry.retired = true
                entry.deferred
            }.also { inFlight.clear() }
        }
        toCancel.forEach { it.cancel(CoalescedOwnerRetiredCancellation("Source request coalescer cleared")) }
    }
}
