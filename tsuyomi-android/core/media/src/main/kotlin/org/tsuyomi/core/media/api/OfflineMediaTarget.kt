/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.media.api

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.tsuyomi.core.files.QuotaFileStore
import org.tsuyomi.core.files.QuotaFileStore.EntryKey
import org.tsuyomi.core.files.StorageRoot
import org.tsuyomi.core.files.StorageRoots

/** One chapter, including its forum pages. Only newly created files can be reclaimed on failure. */
class OfflineMediaTarget : AbstractCoroutineContextElement(Key) {
    private class Pending(val store: QuotaFileStore, val claim: QuotaFileStore.Claim?) {
        val owners = mutableSetOf<OfflineMediaTarget>()
    }

    companion object Key : CoroutineContext.Key<OfflineMediaTarget> {
        // Repositories can reopen over the same directory. Never hold a stripe during transport.
        private class Stripe {
            val lock = Mutex()
            val pending = mutableMapOf<EntryKey, Pending>()
        }
        private val stripes = Array(32) { Stripe() }
        private fun stripe(key: EntryKey) = stripes[key.hashCode() and (stripes.size - 1)]

        /** Only the durable journal's first open, after resolving interrupted publications. */
        fun recover(roots: StorageRoots, namespace: String, path: String) {
            require(namespace.matches(Regex("offline-cover-[0-9a-f]{24}")) && path.matches(Regex("[0-9a-f]{64}\\.image")))
            QuotaFileStore(roots, StorageRoot.NO_BACKUP, namespace, OFFLINE_MEDIA_DISK_QUOTA).delete(path)
        }

        internal suspend fun removeCorrupt(store: QuotaFileStore, path: String, observed: ByteArray) {
            val key = store.entryKey(path)
            val stripe = stripe(key)
            stripe.lock.withLock {
                if (key !in stripe.pending && observed.contentEquals(store.read(path))) store.delete(path)
            }
        }

        internal suspend fun install(store: QuotaFileStore, path: String, target: OfflineMediaTarget?,
            existing: ByteArray?, verified: Boolean, write: suspend () -> Unit) {
            val key = store.entryKey(path)
            val stripe = stripe(key)
            stripe.lock.withLock {
                if (!verified) {
                    // A late miss needs only presence; a repair must still match the observed bytes.
                    val current = if (existing != null) store.read(path) else null
                    val missing = if (existing == null) store.inspect(path) { true } == null else current == null
                    if (missing) {
                        if (target != null) {
                            val marker = target.journal?.invoke()?.claim(key.namespace, key.name)
                            stripe.pending[key] = Pending(store, marker)
                        }
                        // Register before the cancellable handoff; even a failed write can have moved.
                        attach(stripe, key, target)
                        write()
                        return@withLock
                    }
                    if (existing != null && existing.contentEquals(current)) write()
                }
                attach(stripe, key, target)
            }
        }

        private fun attach(stripe: Stripe, key: EntryKey, target: OfflineMediaTarget?) {
            val entry = stripe.pending[key] ?: return
            if (target == null) stripe.pending.remove(key)?.claim?.release()
            else if (entry.owners.add(target)) target.entries[key] = entry
        }
    }

    private var journal: (() -> QuotaFileStore)? = null
    private val entries = mutableMapOf<EntryKey, Pending>()
    val claims: Collection<QuotaFileStore.Claim> get() = entries.values.mapNotNull { it.claim }
    @Volatile var accepted = false
        private set

    /** Called inside the durable commit, before any cancellable dispatcher handoff. */
    fun accept() { accepted = true }

    suspend fun <T> track(journal: (() -> QuotaFileStore)? = null, action: suspend () -> T): T = try {
        this.journal = journal
        withContext(this) { action() }
    } finally {
        if (entries.isNotEmpty()) withContext(NonCancellable + Dispatchers.IO) {
            for ((key, entry) in entries) {
                val stripe = stripe(key)
                stripe.lock.withLock {
                    if (stripe.pending[key] !== entry) return@withLock
                    entry.owners.remove(this@OfflineMediaTarget)
                    if (accepted || entry.owners.isEmpty()) {
                        stripe.pending.remove(key)
                        if (!accepted) entry.store.delete(key.name)
                        entry.claim?.release()
                    }
                }
            }
        }
    }
}
