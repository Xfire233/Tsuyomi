/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tsuyomi.shared.backup.PortableReaderPreferences
import org.tsuyomi.shared.model.BookIdentity

class PortableReaderPreferencesRepositoryTest {
    @Test
    fun forumRepliesSurviveRecreationWithoutCrossingBooksSourcesOrPortableImports() = runBlocking {
        val store = InMemoryReaderPreferencesDataStore()
        val first = BookIdentity.Remote("org.tsuyomi.forum", "thread:1")
        val second = first.copy(remoteBookId = "thread:2")
        val otherSource = first.copy(sourceId = "org.tsuyomi.other")
        val repository = PortableReaderPreferencesRepository(store)
        val imported = PortableReaderPreferences(flow = "paged")
        repository.beginImport("session", "digest", imported, false)
        repository.setForumReplies(first, false)
        repository.applyImport(imported, false, "session", "digest")
        val restored = PortableReaderPreferencesRepository(store)
        assertEquals(false, restored.forumReplies(first))
        assertEquals(null, restored.forumReplies(second))
        assertEquals(null, restored.forumReplies(otherSource))
        restored.setForumReplies(first, true)
        assertEquals(true, repository.forumReplies(first))
        assertEquals("paged", repository.preferences.first().flow)
    }

    @Test
    fun import_receipt_is_atomic_per_session_and_new_same_digest_still_applies() = runBlocking {
        val store = InMemoryReaderPreferencesDataStore()
        val repository = PortableReaderPreferencesRepository(store)
        val imported = PortableReaderPreferences(flow = "paged", fontScale = 1.25)
        repository.beginImport("first", "digest", imported, false)
        repository.applyImport(imported, false, "first", "digest")
        repository.update(PortableReaderPreferences(flow = "dual", fontScale = 1.75))

        val recreated = PortableReaderPreferencesRepository(store)
        recreated.beginImport("first", "digest", imported, false, recovering = true)
        recreated.applyImport(imported, false, "first", "digest")
        assertEquals("dual", recreated.preferences.first().flow)
        assertEquals(1.75, recreated.preferences.first().fontScale)

        recreated.beginImport("second", "digest", imported, false)
        recreated.applyImport(imported, false, "second", "digest")
        assertEquals("paged", recreated.preferences.first().flow)
        assertEquals(1.25, recreated.preferences.first().fontScale)
        assertEquals("second\u0000digest", recreated.lastAppliedImport.first())
    }

    @Test
    fun pending_import_protects_only_its_settings_and_commit_or_abort_releases_them() = runBlocking {
        val store = InMemoryReaderPreferencesDataStore()
        val repository = PortableReaderPreferencesRepository(store)
        repository.update(PortableReaderPreferences(fontScale = 1.5, theme = "paper"))
        repository.beginImport("pending", "digest", PortableReaderPreferences(fontScale = 1.25), false)
        repository.update(PortableReaderPreferences(theme = "nightInk"))
        assertEquals("nightInk", repository.preferences.first().theme)
        assertTrue(runCatching { repository.update(PortableReaderPreferences(fontScale = 2.0)) }.exceptionOrNull() is ImportPreferenceIsolationException)
        assertTrue(runCatching { InterfacePreferencesResetter(store).resetToConstitutionDefaults() }.isFailure)
        DataStoreDisplayPreferencesRepository(store).setDisplayPreference(DisplayPreference.STANDARD)
        repository.abandonImport("different-session", "digest")
        assertTrue(runCatching { repository.update(PortableReaderPreferences(fontScale = 2.0)) }.isFailure)
        repository.abandonImport("pending", "digest")
        repository.update(PortableReaderPreferences(fontScale = 2.0))
        repository.beginImport("committing", "digest", PortableReaderPreferences(fontScale = 1.25), true)
        assertTrue(runCatching { DataStoreDisplayPreferencesRepository(store).setDisplayPreference(DisplayPreference.AUTO) }.isFailure)
        repository.applyImport(PortableReaderPreferences(fontScale = 1.25), true, "committing", "digest")
        repository.update(PortableReaderPreferences(fontScale = 1.75))
        assertEquals(1.75, repository.preferences.first().fontScale)
    }

    @Test
    fun legacy_digest_is_not_a_session_receipt_and_only_disclosed_explicit_retry_reapplies() = runBlocking {
        val store = InMemoryReaderPreferencesDataStore()
        val repository = PortableReaderPreferencesRepository(store)
        repository.update(PortableReaderPreferences(flow = "dual"))
        store.edit { it[stringPreferencesKey("last_applied_import_digest")] = "legacy-digest" }
        val patch = PortableReaderPreferences(flow = "paged")
        repository.beginImport("legacy-session", "legacy-digest", patch, false, recovering = true)
        assertTrue(repository.legacyImportOutcomeUnknown())
        assertTrue(runCatching { repository.applyImport(patch, false, "legacy-session", "legacy-digest") }.isFailure)
        assertEquals("dual", repository.preferences.first().flow)
        assertEquals(null, repository.lastAppliedImport.first())

        repository.beginImport("legacy-session", "legacy-digest", patch, false, recovering = false)
        repository.applyImport(patch, false, "legacy-session", "legacy-digest")
        repository.update(PortableReaderPreferences(flow = "scroll"))
        repository.beginImport("legacy-session", "legacy-digest", patch, false, recovering = true)
        repository.applyImport(patch, false, "legacy-session", "legacy-digest")
        assertEquals("scroll", repository.preferences.first().flow)
        assertEquals(null, store.data.first()[stringPreferencesKey("last_applied_import_digest")])
    }

    @Test
    fun orphaned_prepared_preference_reservation_does_not_strand_settings() = runBlocking {
        val store = InMemoryReaderPreferencesDataStore()
        val repository = PortableReaderPreferencesRepository(store)
        repository.beginImport("never-prepared", "digest", PortableReaderPreferences(flow = "paged"), false)
        PortableReaderPreferencesRepository(store).releaseOrphanedImport(null, null)
        repository.update(PortableReaderPreferences(flow = "dual"))
        assertEquals("dual", repository.preferences.first().flow)
        assertEquals(null, repository.lastAppliedImport.first())
    }

    @Test
    fun full_reader_typography_round_trips_and_requested_flow_overrides_fall_back_to_global_default() = runBlocking {
        val repository = PortableReaderPreferencesRepository(InMemoryReaderPreferencesDataStore())
        val global = PortableReaderPreferences(
            flow = "dual",
            fontFamily = "serif",
            fontWeight = 500,
            letterSpacing = 0.1,
            firstLineIndent = 1.25,
            verticalMargin = 32.0,
            textAlignment = "justify",
            foregroundColor = "#112233",
            backgroundColor = "#AABBCC",
        )
        val identity = BookIdentity.Remote("fixture.source", "flow-override")

        repository.update(global)
        repository.preferences.first().also { persisted ->
            assertEquals("dual", persisted.flow)
            assertEquals("serif", persisted.fontFamily)
            assertEquals(500, persisted.fontWeight)
            assertEquals(0.1, persisted.letterSpacing)
            assertEquals(1.25, persisted.firstLineIndent)
            assertEquals(32.0, persisted.verticalMargin)
            assertEquals("justify", persisted.textAlignment)
            assertEquals("#112233", persisted.foregroundColor)
            assertEquals("#AABBCC", persisted.backgroundColor)
        }
        assertEquals(RequestedReaderFlow("dual", false), repository.requestedFlow(identity, global).first())

        repository.setFlowOverride(identity, "paged")
        assertEquals(RequestedReaderFlow("paged", true), repository.requestedFlow(identity, global).first())
        val latestGlobal = repository.preferences.first()
        assertEquals("paged", latestGlobal.flow)
        assertEquals(
            RequestedReaderFlow("paged", false),
            repository.requestedFlow(BookIdentity.Remote("other.source", "flow-override"), latestGlobal).first(),
        )

        repository.setFlowOverride(identity, null)
        val restored = repository.requestedFlow(identity, repository.preferences.first()).first()
        assertEquals("paged", restored.flow)
        assertFalse(restored.overridden)
        assertTrue(repository.preferences.first().foregroundColor != null)
    }
    @Test
    fun interface_reset_clears_reader_overrides_and_all_reader_presentation_keys() = runBlocking {
        val store = InMemoryReaderPreferencesDataStore()
        val repository = PortableReaderPreferencesRepository(store)
        val identity = BookIdentity.Remote("fixture.source", "reset-flow")
        repository.update(
            PortableReaderPreferences(
                flow = "dual",
                fontFamily = "monospace",
                fontWeight = 500,
                letterSpacing = 0.1,
                firstLineIndent = 2.0,
                verticalMargin = 48.0,
                textAlignment = "center",
                foregroundColor = "#112233",
                backgroundColor = "#AABBCC",
            ),
        )
        repository.setFlowOverride(identity, "paged")

        InterfacePreferencesResetter(store).resetToConstitutionDefaults()

        val reset = repository.preferences.first()
        assertEquals("scroll", reset.flow)
        assertEquals("system", reset.fontFamily)
        assertEquals(400, reset.fontWeight)
        assertEquals(0.0, reset.letterSpacing)
        assertEquals(0.0, reset.firstLineIndent)
        assertEquals(24.0, reset.verticalMargin)
        assertEquals("start", reset.textAlignment)
        assertEquals(null, reset.foregroundColor)
        assertEquals(null, reset.backgroundColor)
        assertEquals(RequestedReaderFlow("scroll", false), repository.requestedFlow(identity, reset).first())
    }

    @Test
    fun legacy_remote_override_survives_local_override_and_repository_recreation() = runBlocking {
        val store = InMemoryReaderPreferencesDataStore()
        val publicationId = "00000000-0000-0000-0000-000000000005"
        val remote = BookIdentity.Remote("fixture.source", publicationId)
        val local = BookIdentity.Local(publicationId)
        val legacy = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString("fixture.source\u0000$publicationId".toByteArray(Charsets.UTF_8)) + "|paged"
        store.edit { it[stringSetPreferencesKey("reader_flow_overrides_v1")] = setOf(legacy) }
        val repository = PortableReaderPreferencesRepository(store)
        val global = PortableReaderPreferences(flow = "scroll")
        assertEquals(RequestedReaderFlow("paged", true), repository.requestedFlow(remote, global).first())
        assertEquals(RequestedReaderFlow("scroll", false), repository.requestedFlow(local, global).first())

        repository.setFlowOverride(local, "dual")
        val recreated = PortableReaderPreferencesRepository(store)
        assertEquals(RequestedReaderFlow("paged", true), recreated.requestedFlow(remote, global).first())
        assertEquals(RequestedReaderFlow("dual", true), recreated.requestedFlow(local, global).first())
        recreated.setFlowOverride(local, null)
        assertEquals(RequestedReaderFlow("paged", true), recreated.requestedFlow(remote, global).first())
        assertEquals(RequestedReaderFlow("dual", false), recreated.requestedFlow(local, global).first())
    }
}

private class InMemoryReaderPreferencesDataStore(initial: Preferences = emptyPreferences()) : DataStore<Preferences> {
    private val values = MutableStateFlow(initial)
    private val mutex = Mutex()
    override val data: Flow<Preferences> = values

    override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = mutex.withLock {
        val updated = transform(values.value)
        values.value = updated
        updated
    }
}
