/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tsuyomi.core.network.DirectActionTokenRegistry
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.SourceChapter
import org.tsuyomi.shared.sourcecontract.SourceId
import org.tsuyomi.source.extensionmanager.*

class SourceSessionLifetimeTest {
    private class Session : SourceFlowSession {
        var closes = 0
        override fun close() { closes++ }
        override suspend fun detail(remoteBookId: String, offlineOnly: Boolean, admission: (suspend () -> Unit)?): Nothing = error("Unexpected HTTP action")
        override suspend fun directory(remoteBookId: String, offlineOnly: Boolean, admission: (suspend () -> Unit)?): Nothing = error("Unexpected HTTP action")
        override suspend fun chapter(chapter: SourceChapter, remoteBookId: String, offlineOnly: Boolean,
            admission: (suspend () -> Unit)?, onSubmitted: (() -> Unit)?): Nothing = error("Unexpected HTTP action")
        override suspend fun listRemoteLibrary(cursor: String?, admission: (suspend () -> Unit)?): Nothing = error("Unexpected HTTP action")
        override suspend fun addRemoteLibrary(remoteBookId: String, directActionToken: String): Nothing = error("Unexpected website write")
        override suspend fun removeRemoteLibrary(remoteBookId: String, directActionToken: String): Nothing = error("Unexpected website write")
        override suspend fun moveRemoteLibrary(remoteBookId: String, targetId: String, directActionToken: String): Nothing = error("Unexpected website write")
        override suspend fun listRemoteTargets(admission: (suspend () -> Unit)?): Nothing = error("Unexpected HTTP action")
    }

    private fun pkg(source: String = "org.tsuyomi.test", hash: Char = 'a'): VerifiedHxpPackage {
        val manifest = HxpManifest(
            SourceId(source), SemanticVersion.parse("1.0.0"), "Session fixture", "Lifecycle only", "https://example.org", null,
            SemanticVersion.parse("1.0.0"), SemanticVersion.parse("2.0.0"), "index.mjs", "a".repeat(64),
            mapOf("index.mjs" to "a".repeat(64)), null,
            HxpCapabilities(HxpNetworkCapability(setOf(HttpsOrigin("https://example.org")), 1, 5_000, 1_048_576),
                HxpCookieCapability(false, emptySet()), HxpWebLoginCapability(false, emptySet()),
                HxpHomeCapability(false), HxpRemoteLibraryCapability(false, emptySet(), emptyMap()), 1_048_576),
            HxpResourceLimits(2_000, 16_777_216), "stable",
        )
        return VerifiedHxpPackage(manifest, hash.toString().repeat(64), null, PublisherTrust.LOCAL_UNSIGNED, byteArrayOf(), byteArrayOf())
    }

    @Test
    fun source_switch_package_replacement_and_credential_reopen_retire_previous_client() = runBlocking {
        val first = pkg()
        listOf(pkg("org.tsuyomi.other", 'b'), pkg(hash = 'b'), first).forEach { replacement ->
            val opened = mutableListOf<Session>()
            val owner = SourceSessionOwner(DirectActionTokenRegistry(), { Session().also(opened::add) }, { true })
            try {
                owner.open(first)
                val initial = opened.single()
                val active = requireNotNull(owner.active())
                if (replacement === first) owner.reopen() else owner.open(replacement)
                assertNull(owner.clientFor(active))
                assertEquals(1, initial.closes)
            } finally { owner.close() }
        }
    }

    @Test
    fun removal_and_owner_close_retire_active_client_exactly_once() = runBlocking {
        listOf(false, true).forEach { remove ->
            val candidate = pkg()
            val session = Session()
            val owner = SourceSessionOwner(DirectActionTokenRegistry(), { session }, { true })
            owner.open(candidate)
            val active = requireNotNull(owner.active())
            if (remove) assertTrue(owner.removeSource(candidate.manifest.sourceId.value)) else owner.close()
            assertNull(owner.clientFor(active))
            assertEquals(1, session.closes)
            owner.close()
            assertEquals(1, session.closes)
        }
    }

    @Test
    fun supersession_closes_prepared_and_foreground_clients_without_reusing_stale_preparation() = runBlocking {
        val opened = mutableListOf<Session>()
        val owner = SourceSessionOwner(DirectActionTokenRegistry(), { Session().also(opened::add) }, { true })
        try {
            owner.open(pkg())
            val foreground = opened.single()
            val prepared = requireNotNull(owner.prepare(pkg("org.tsuyomi.other", 'b')))
            val staged = prepared.client as Session
            assertEquals(0, staged.closes)
            assertEquals(0, foreground.closes)
            owner.open(pkg("org.tsuyomi.newer", 'c'))
            assertEquals(1, staged.closes)
            assertFalse(owner.commitPrepared(prepared))
            assertEquals(1, staged.closes)
            assertEquals(1, foreground.closes)
        } finally { owner.close() }
    }

    @Test
    fun prepared_commit_closes_foreground_and_owner_close_also_closes_unconsumed_preparations() = runBlocking {
        val opened = mutableListOf<Session>()
        val owner = SourceSessionOwner(DirectActionTokenRegistry(), { Session().also(opened::add) }, { true })
        owner.open(pkg())
        val foreground = opened.single()
        val prepared = requireNotNull(owner.prepare(pkg("org.tsuyomi.other", 'b')))
        val staged = prepared.client as Session
        assertTrue(owner.commitPrepared(prepared))
        assertEquals(1, foreground.closes)
        assertEquals(0, staged.closes)
        val unconsumed = requireNotNull(owner.prepare(pkg("org.tsuyomi.third", 'c'))).client as Session
        owner.close()
        assertEquals(1, staged.closes)
        assertEquals(1, unconsumed.closes)
    }

    @Test
    fun borrowed_preparation_never_owns_the_parked_or_reactivated_client() = runBlocking {
        val opened = mutableListOf<Session>()
        val first = pkg()
        val other = pkg("org.tsuyomi.other", 'b')
        SourceSessionOwner(DirectActionTokenRegistry(), { Session().also(opened::add) }, { true }).use { owner ->
            owner.open(first)
            val original = requireNotNull(owner.active())
            val client = opened.single()
            assertTrue(owner.commitPrepared(requireNotNull(owner.prepare(other)), ParkedSourceHome()))
            assertNull(owner.clientFor(original))
            val cancelled = requireNotNull(owner.prepare(first) { true })
            owner.discardPrepared(cancelled)
            val chosen = requireNotNull(owner.prepare(first) { true })
            val stale = requireNotNull(owner.prepare(first) { true })
            assertTrue(owner.commitPrepared(chosen))
            assertFalse(owner.commitPrepared(stale))
            owner.discardPrepared(stale)
            val current = requireNotNull(owner.active())
            assertNull(owner.clientFor(original))
            assertEquals(original.readGeneration, current.readGeneration)
            assertTrue(owner.clientFor(current) === client)
            assertEquals(0, client.closes)
            assertTrue(owner.commitPrepared(requireNotNull(owner.prepare(other)), ParkedSourceHome()))
            val evicted = requireNotNull(owner.prepare(first) { true })
            owner.trimParkedHomes()
            assertFalse(owner.commitPrepared(evicted))
            owner.discardPrepared(evicted)
            assertEquals(1, client.closes)
            assertEquals(other, owner.active()?.packageInfo)
        }
        assertEquals(listOf(1, 1, 1), opened.map { it.closes })
    }

    @Test
    fun replacing_a_parked_installation_with_identical_bytes_retires_only_the_old_client() = runBlocking {
        val first = pkg()
        val replacement = pkg()
        val other = pkg("org.tsuyomi.other", 'b')
        var installed = first
        val opened = mutableListOf<Session>()
        SourceSessionOwner(DirectActionTokenRegistry(), { Session().also(opened::add) }, { it === installed || it === other }).use { owner ->
            owner.open(first)
            val original = opened.single()
            assertTrue(owner.commitPrepared(requireNotNull(owner.prepare(other)), ParkedSourceHome()))
            val borrowed = requireNotNull(owner.prepare(first) { true })
            installed = replacement
            owner.discardUntrusted()
            assertFalse(owner.commitPrepared(borrowed))
            assertEquals(1, original.closes)
            assertEquals(0, opened.last().closes)
            val fresh = requireNotNull(owner.prepare(replacement) { true })
            assertTrue(fresh.client !== original)
            assertTrue(owner.commitPrepared(fresh))
            assertTrue(owner.active()?.packageInfo === replacement)
        }
        assertEquals(listOf(1, 1, 1), opened.map { it.closes })
    }

    @Test
    fun owner_close_while_preparing_closes_late_client() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val late = Session()
        val owner = SourceSessionOwner(DirectActionTokenRegistry(), {
            started.complete(Unit)
            release.await()
            late
        }, { true })
        val pending = async(start = CoroutineStart.UNDISPATCHED) { owner.prepare(pkg()) }
        started.await()
        owner.close()
        release.complete(Unit)
        assertNull(pending.await())
        assertEquals(1, late.closes)
    }
}
