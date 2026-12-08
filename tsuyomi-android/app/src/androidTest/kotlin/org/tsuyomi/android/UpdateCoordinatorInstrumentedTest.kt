/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import java.time.Instant
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeoutOrNull
import org.tsuyomi.core.security.SourceCredentialPartition
import org.tsuyomi.core.security.VerifiedBrowserSession
import org.tsuyomi.core.security.VerifiedBrowserSessionStore
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.core.database.RoomUpdateStore
import org.tsuyomi.core.database.TsuyomiDatabase
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.core.database.RoomLibraryRepository
import org.tsuyomi.core.library.UpdateCoordinator
import org.tsuyomi.shared.librarydomain.UpdateCandidate
import org.tsuyomi.shared.librarydomain.UpdateCandidateCapture
import org.tsuyomi.shared.librarydomain.UpdateProbe
import org.tsuyomi.shared.librarydomain.UpdateProbeResult
import org.tsuyomi.shared.librarydomain.UpdateRunOutcome
import org.tsuyomi.shared.librarydomain.UpdateSessionStates
import org.tsuyomi.shared.librarydomain.UpdateAccess
import org.tsuyomi.shared.librarydomain.UpdateReadAuthority
import org.tsuyomi.shared.librarydomain.UpdateResultScope
import org.tsuyomi.shared.librarydomain.UpdateSourceAdmission
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.SourceUpdateChapter
import org.tsuyomi.shared.sourcecontract.SourceUpdateOutcome
import org.tsuyomi.shared.sourcecontract.SourceUpdateProbeResult
import org.tsuyomi.shared.librarydomain.UpdatePublicationLease
import org.tsuyomi.shared.librarydomain.SourceRemotePolicy
import org.tsuyomi.shared.librarydomain.UpdateStore
import org.tsuyomi.shared.librarydomain.UpdateSessionLease

/** Real Room/coordinator lifecycle tests; signed transport and visible routes have separate owners. */
@RunWith(AndroidJUnit4::class)
class UpdateCoordinatorInstrumentedTest {
    @Test
    fun stale_source_result_terminalizes_once_without_baseline_or_reprobe() = runBlocking {
        val database = database()
        try {
            val store = RoomUpdateStore(database, fixtureUpdateAccess)
            val candidate = candidate("stale")
            addLibraryBooks(database, candidate)
            var checks = 0
            val coordinator = UpdateCoordinator(store, object : UpdateProbe {
                override suspend fun check(candidate: UpdateCandidate, previousAnchor: String?): UpdateProbeResult {
                    checks++
                    return baseline(candidate.identity, previousAnchor) { false }
                }
            }, { UpdateCandidateCapture(listOf(candidate, candidate)) })

            withTimeout(10_000) { coordinator.run() }

            assertEquals(1, checks)
            assertNull(store.previousAnchor(candidate))
            val snapshot = store.snapshots.first()
            assertEquals(UpdateSessionStates.FAILED, snapshot.session?.state)
            assertEquals(1, snapshot.session?.completed)
            assertEquals("stale-source-lease", snapshot.sessionItems.single().reason)
            assertTrue(snapshot.updates.isEmpty())
        } finally {
            database.close()
        }
    }

    @Test
    fun retirement_after_probe_return_is_fenced_at_room_publication_without_reprobe() = runBlocking {
        for (retirement in listOf("package", "credentials", "generation", "grant")) {
            val database = database()
            try {
                val store = RoomUpdateStore(database, fixtureUpdateAccess)
                val candidate = candidate("publication-$retirement")
                addLibraryBooks(database, candidate)
                val old = baseline(candidate.identity, null) as UpdateProbeResult.Checked
                val now = System.currentTimeMillis()
                val seed = requireNotNull(store.startSession("seed-$retirement", "manual", listOf(candidate), now, now + 60_000))
                assertTrue(store.recordProbe(seed, candidate, old.evidence, now, old.publication))
                val enteredPublication = CompletableDeferred<Unit>()
                val allowPublication = CompletableDeferred<Unit>()
                var current = true
                var checks = 0
                var commitAdmissions = 0
                val gated = object : UpdateStore by store {
                    override suspend fun recordProbe(lease: UpdateSessionLease, candidate: UpdateCandidate,
                        result: SourceUpdateProbeResult, now: Long, publication: UpdatePublicationLease): Boolean {
                        enteredPublication.complete(Unit)
                        allowPublication.await()
                        return store.recordProbe(lease, candidate, result, now, publication)
                    }
                }
                val coordinator = UpdateCoordinator(gated, object : UpdateProbe {
                    override suspend fun check(candidate: UpdateCandidate, previousAnchor: String?): UpdateProbeResult {
                        checks++
                        assertEquals(old.evidence.anchor, previousAnchor)
                        val checked = baseline(candidate.identity, previousAnchor) {
                            assertTrue(database.inTransaction())
                            commitAdmissions++
                            current
                        } as UpdateProbeResult.Checked
                        return checked.copy(evidence = checked.evidence.copy(
                            outcome = SourceUpdateOutcome.UPDATED,
                            anchor = "update-check-v2.2." + "b".repeat(64),
                            chapters = checked.evidence.chapters + SourceUpdateChapter("chapter-2", "第二章"),
                            newChapterIds = listOf("chapter-2"),
                        ))
                    }
                }, { UpdateCandidateCapture(listOf(candidate)) })
                val run = async { coordinator.run() }
                withTimeout(10_000) { enteredPublication.await() }
                val repository = RoomLibraryRepository(database)
                when (retirement) {
                    "generation" -> repository.setSourceAvailability(candidate.identity.sourceId, "1.0.0", true, 2L)
                    "grant" -> repository.saveSourceRemotePolicy(SourceRemotePolicy(candidate.identity.sourceId, "fixture-publisher", "retired-grant", "https://source.example"))
                    else -> current = false
                }
                allowPublication.complete(Unit)
                withTimeout(10_000) { run.await() }
                assertEquals(1, checks)
                assertEquals(if (retirement in listOf("package", "credentials")) 1 else 0, commitAdmissions)
                assertEquals(old.evidence.anchor, store.previousAnchor(candidate))
                val snapshot = store.snapshots.first()
                assertTrue(snapshot.updates.isEmpty())
                assertEquals(UpdateSessionStates.FAILED, snapshot.session?.state)
                assertEquals("stale-source-lease", snapshot.sessionItems.single().reason)
            } finally {
                database.close()
            }
        }
    }

    @Test
    fun interrupted_run_resumes_only_pending_items_and_keeps_original_capture() = runBlocking {
        val database = database()
        try {
            val store = RoomUpdateStore(database, fixtureUpdateAccess)
            val first = candidate("first")
            val second = candidate("second")
            addLibraryBooks(database, first, second)
            val enteredSecond = CompletableDeferred<Unit>()
            val calls = mutableListOf<String>()
            var interruptSecond = true
            var captures = 0
            val coordinator = UpdateCoordinator(store, object : UpdateProbe {
                override suspend fun check(candidate: UpdateCandidate, previousAnchor: String?): UpdateProbeResult {
                    calls += candidate.identity.remoteBookId
                    if (candidate.identity == second.identity && interruptSecond) {
                        enteredSecond.complete(Unit)
                        awaitCancellation()
                    }
                    return baseline(candidate.identity, previousAnchor)
                }
            }, {
                captures++
                UpdateCandidateCapture(listOf(first, second))
            })
            val running = async { coordinator.run() }
            withTimeout(10_000) { enteredSecond.await() }
            val originalSession = store.snapshots.first().session!!.id
            running.cancelAndJoin()
            assertEquals(UpdateSessionStates.QUEUED, store.snapshots.first().session?.state)
            assertEquals(1, store.snapshots.first().session?.completed)

            interruptSecond = false
            withTimeout(10_000) { coordinator.run() }

            assertEquals(listOf("first", "second", "second"), calls)
            assertEquals(1, captures)
            val recovered = store.snapshots.first()
            assertEquals(originalSession, recovered.session?.id)
            assertEquals(UpdateSessionStates.COMPLETED, recovered.session?.state)
            assertEquals(2, recovered.session?.completed)
            assertTrue(recovered.sessionItems.all { it.state == "UNCHANGED" })
        } finally {
            database.close()
        }
    }

    @Test
    fun concurrent_manual_and_scheduled_runs_do_not_queue_a_second_scan() = runBlocking {
        val database = database()
        try {
            val store = RoomUpdateStore(database, fixtureUpdateAccess)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val candidate = candidate("deduplicated")
            addLibraryBooks(database, candidate)
            var checks = 0
            val probe = object : UpdateProbe {
                override suspend fun check(candidate: UpdateCandidate, previousAnchor: String?): UpdateProbeResult {
                    checks++
                    entered.complete(Unit)
                    release.await()
                    return baseline(candidate.identity, previousAnchor)
                }
            }
            val first = UpdateCoordinator(store, probe, { UpdateCandidateCapture(listOf(candidate)) })
            val second = UpdateCoordinator(store, probe, { UpdateCandidateCapture(listOf(candidate)) })
            val running = async { first.runDetailed("manual") }
            try {
                withTimeout(10_000) { entered.await() }
                assertEquals(UpdateRunOutcome.COALESCED, first.runDetailed("scheduled"))
                assertEquals(UpdateRunOutcome.COALESCED, second.runDetailed("scheduled"))
            } finally {
                release.complete(Unit)
                withTimeout(10_000) { running.await() }
            }
            assertEquals(1, checks)
            assertEquals(1, store.snapshots.first().session?.completed)
        } finally {
            database.close()
        }
    }

    @Test
    fun long_probe_keeps_durable_lease_until_commit() = runBlocking {
        val database = database()
        try {
            val store = RoomUpdateStore(database, fixtureUpdateAccess)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val candidate = candidate("long-probe")
            addLibraryBooks(database, candidate)
            var checks = 0
            val probe = object : UpdateProbe {
                override suspend fun check(candidate: UpdateCandidate, previousAnchor: String?): UpdateProbeResult {
                    checks++
                    if (checks == 1) {
                        entered.complete(Unit)
                        release.await()
                    }
                    return baseline(candidate.identity, previousAnchor)
                }
            }
            fun coordinator() = UpdateCoordinator(
                store = store,
                probe = probe,
                candidates = { UpdateCandidateCapture(listOf(candidate)) },
                leaseDurationMillis = 120L,
                leaseHeartbeatMillis = 30L,
            )
            val first = coordinator()
            val running = async { first.runDetailed("manual") }
            try {
                withTimeout(10_000) { entered.await() }
                delay(250L)
                assertEquals(UpdateRunOutcome.COALESCED, coordinator().runDetailed("scheduled"))
            } finally {
                release.complete(Unit)
                withTimeout(10_000) { running.await() }
            }
            assertEquals(1, checks)
            assertEquals(UpdateSessionStates.COMPLETED, store.snapshots.first().session?.state)
        } finally {
            database.close()
        }
    }

    @Test
    fun execution_prerequisite_deferral_keeps_pending_and_fatal_failure_is_not_user_cancel() = runBlocking {
        val database = database()
        try {
            val store = RoomUpdateStore(database, fixtureUpdateAccess)
            val candidate = candidate("foreground")
            addLibraryBooks(database, candidate)
            var checks = 0
            val coordinator = UpdateCoordinator(store, object : UpdateProbe {
                override suspend fun check(candidate: UpdateCandidate, previousAnchor: String?): UpdateProbeResult {
                    checks++
                    return baseline(candidate.identity, previousAnchor)
                }
            }, { UpdateCandidateCapture(listOf(candidate)) })

            coordinator.runDetailed(onSessionStarted = { false })
            val deferred = store.snapshots.first()
            assertEquals(UpdateSessionStates.QUEUED, deferred.session?.state)
            assertEquals("PENDING", deferred.sessionItems.single().state)
            assertEquals(0, checks)

            coordinator.runDetailed(onSessionStarted = { lease ->
                coordinator.failPending(lease, "foreground-security-blocked")
                false
            })
            val failed = store.snapshots.first()
            assertEquals(deferred.session?.id, failed.session?.id)
            assertEquals(UpdateSessionStates.FAILED, failed.session?.state)
            assertEquals("foreground-security-blocked", failed.sessionItems.single().reason)
            assertEquals(0, checks)
            assertNull(store.previousAnchor(candidate))
        } finally {
            database.close()
        }
    }

    @Test
    fun real_browser_replacement_and_deletion_are_ordered_after_the_actual_room_commit() = runBlocking {
        for (mutation in listOf("replace", "delete")) {
            val database = database()
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val candidate = candidate("real-credential-$mutation")
            val partition = SourceCredentialPartition(candidate.identity.sourceId, HttpsOrigin("https://source.example"))
            val browser = VerifiedBrowserSessionStore(context)
            val finalAdmission = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var work: kotlinx.coroutines.Deferred<Boolean>? = null
            var writer: kotlinx.coroutines.Deferred<Unit>? = null
            try {
                addLibraryBooks(database, candidate)
                browser.put(partition, VerifiedBrowserSession("session=old", "fixture-agent"))
                val capturedRevision = requireNotNull(browser.getSnapshot(partition)).storageRevision
                val runtime = UpdateSourceRuntime(context, RoomLibraryRepository(database))
                val store = RoomUpdateStore(database, fixtureUpdateAccess)
                val now = System.currentTimeMillis()
                val session = requireNotNull(store.startSession("credential-$mutation", "manual", listOf(candidate), now, now + 60_000))
                var admissions = 0
                val publication = UpdatePublicationLease(candidate.identity, "1.0.0", "a".repeat(64), 1L, "fixture-grant",
                    fixtureUpdateAuthority, runtime::publish) {
                    val current = browser.getSnapshot(partition)?.storageRevision == capturedRevision
                    if (++admissions == 3) { finalAdmission.complete(Unit); release.await() }
                    current
                }
                val evidence = (baseline(candidate.identity, null) as UpdateProbeResult.Checked).evidence
                work = async(Dispatchers.IO) {
                    store.recordProbe(session, candidate, evidence, now, publication)
                }
                withTimeout(5_000) { finalAdmission.await() }
                val mutationEntered = CompletableDeferred<Unit>()
                writer = async(Dispatchers.IO) {
                    mutationEntered.complete(Unit)
                    val otherBrowser = VerifiedBrowserSessionStore(context)
                    if (mutation == "replace") otherBrowser.put(partition, VerifiedBrowserSession("session=new", "fixture-agent"))
                    else otherBrowser.delete(partition)
                    Unit
                }
                mutationEntered.await()
                assertNull(withTimeoutOrNull(150) { requireNotNull(writer).await() })
                release.complete(Unit)
                assertTrue(withTimeout(5_000) { requireNotNull(work).await() })
                withTimeout(5_000) { requireNotNull(writer).await() }
                assertEquals(evidence.anchor, store.previousAnchor(candidate))
                assertEquals(UpdateSessionStates.COMPLETED, store.snapshots.first().session?.state)
                assertTrue(browser.getSnapshot(partition)?.storageRevision != capturedRevision)
            } finally {
                release.complete(Unit)
                work?.cancelAndJoin()
                writer?.cancelAndJoin()
                browser.delete(partition)
                database.close()
            }
        }
    }

    private suspend fun addLibraryBooks(database: TsuyomiDatabase, vararg candidates: UpdateCandidate) {
        val repository = RoomLibraryRepository(database)
        for (candidate in candidates) {
            repository.addToLibrary(LibraryBook(
                identity = candidate.identity,
                title = candidate.title,
                addedAt = Instant.EPOCH,
                metadataUpdatedAt = Instant.EPOCH,
            ))
            repository.setSourceAvailability(candidate.identity.sourceId, "1.0.0", true, 1L)
            repository.saveSourceRemotePolicy(SourceRemotePolicy(candidate.identity.sourceId, "fixture-publisher", "fixture-grant", "https://source.example"))
        }
    }

    private fun database() = Room.inMemoryDatabaseBuilder(
        InstrumentationRegistry.getInstrumentation().targetContext,
        TsuyomiDatabase::class.java,
    ).build()

    private fun candidate(id: String) = UpdateCandidate(BookIdentity.Remote("fixture.update.coordinator", id), id, readAuthority = fixtureUpdateAuthority)

    private fun baseline(identity: BookIdentity.Remote, previousAnchor: String?, admission: suspend () -> Boolean = { true }): UpdateProbeResult =
        UpdateProbeResult.Checked(
            SourceUpdateProbeResult(
                identity = identity,
                sourceVersion = "1.0.0",
                packageSha256 = "a".repeat(64),
                checkedAt = System.currentTimeMillis(),
                outcome = SourceUpdateOutcome.UNCHANGED,
                previousAnchor = previousAnchor,
                anchor = "update-check-v2.1." + "b".repeat(64),
                chapters = listOf(SourceUpdateChapter("chapter-1", "第一章")),
                newChapterIds = emptyList(),
                lastUpdatedDate = null,
                reason = null,
            ),
            UpdatePublicationLease(identity, "1.0.0", "a".repeat(64), 1L, "fixture-grant", fixtureUpdateAuthority, { commit -> commit() }, admission),
        )
}

internal val fixtureUpdateAuthority = UpdateReadAuthority(UpdateResultScope.Public, "fixture-generation")
internal val fixtureUpdateAccess = object : UpdateAccess {
    override val changes = flowOf(0L)
    override suspend fun current(sourceId: String) = UpdateSourceAdmission(fixtureUpdateAuthority)
    override suspend fun <T> publish(action: suspend () -> T): T = action()
}
