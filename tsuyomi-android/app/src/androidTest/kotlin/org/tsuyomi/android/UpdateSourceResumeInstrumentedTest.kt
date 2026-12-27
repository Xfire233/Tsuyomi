/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.core.database.RoomUpdateStore
import org.tsuyomi.core.library.UpdateCoordinator
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.UpdateRunOutcome
import org.tsuyomi.shared.librarydomain.UpdateSessionStates
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.source.extensionmanager.ExtensionInstaller
import org.tsuyomi.source.extensionmanager.HxpArchiveVerifier
import org.tsuyomi.source.extensionmanager.PublisherKeyResolver

@RunWith(AndroidJUnit4::class)
internal class UpdateSourceResumeInstrumentedTest : SourceFlowInstrumentedTestFixture() {
    @Test
    fun onlyMissingPublisherCanReverifyOnceAndCancellationEscapes() = runBlocking {
        val pkg = installFixture()
        val app = context.applicationContext as TsuyomiApplication
        val keys = OfficialRepositoryConfiguration.publisherKeys(app.officialRepository, app)
        var available = false
        var revoked = false
        val resolver = object : PublisherKeyResolver by keys {
            override fun isRevokedPublisher(keyId: String, fingerprint: String) =
                revoked || keys.isRevokedPublisher(keyId, fingerprint)
            override fun resolve(keyId: String) = if (available) keys.resolve(keyId) else null
        }
        val installer = ExtensionInstaller(HxpArchiveVerifier(resolver), app.installedExtensions, context.cacheDir)
        var reads = 0
        suspend fun probe(recover: (String) -> Boolean) = readUpdatePackage(recover) {
            reads++
            installer.readVerifiedActive(pkg.manifest.sourceId)
        }

        assertNull(probe { false })
        assertEquals(1, reads)
        reads = 0
        assertNull(probe { true }) // Key disappeared again before revalidation.
        assertEquals(2, reads)
        reads = 0
        val recovered = probe { keyId ->
            available = keyId == pkg.manifest.publisherKeyId
            available
        }
        assertEquals(pkg.packageSha256, recovered?.packageSha256)
        assertEquals(2, reads)

        revoked = true
        assertNull(probe { error("Revocation must not trigger recovery") })
        revoked = false
        available = false
        val cancelled = CancellationException("cancel revalidation")
        reads = 0
        try {
            readUpdatePackage({ true }) {
                if (++reads == 2) throw cancelled
                installer.readVerifiedActive(pkg.manifest.sourceId)
            }
            error("Cancellation became source unavailability")
        } catch (failure: CancellationException) {
            org.junit.Assert.assertSame(cancelled, failure)
        }
    }

    @Test
    fun pinnedOnlyCaptureDoesNotResolveUnrelatedInstalledSourcesAndProbesStillCheckCurrentBytes() = runBlocking {
        val pkg = installFixture()
        val other = installSignedSwitchOverlay(fixtureInstaller, "source-switch-home")
        val sourceId = pkg.manifest.sourceId.value
        val identity = BookIdentity.Remote(sourceId, "pinned")
        assertTrue(library.addToLibrary(LibraryBook(identity, "Pinned", addedAt = Instant.EPOCH, metadataUpdatedAt = Instant.EPOCH)))
        val resolved = mutableListOf<String>()
        val runtime = UpdateSourceRuntime(context, library) { ctx, source ->
            resolved += source.manifest.sourceId.value
            SourceGatewayFactory.searchCredentialAuthority(ctx, source)
        }
        assertEquals(listOf(identity), runtime.candidates().books.map { it.identity })
        assertTrue(other.manifest.sourceId.value !in resolved)
        org.junit.Assert.assertSame(pkg, runtime.currentSource(sourceId)?.packageInfo)
        val search = InstalledSourceSearchSessionProvider(context, library, fixtureInstaller)
        val live = requireNotNull(search.evidence(sourceId))
        assertTrue(search.isCurrent(live))
        val file = java.io.File(context.noBackupFilesDir, "extensions/active/$sourceId.hxp")
        val original = file.readBytes()
        val modified = file.lastModified()
        try {
            file.writeBytes(ByteArray(original.size))
            check(file.setLastModified(modified))
            org.junit.Assert.assertSame(pkg, fixtureInstaller.trustedInstalledPackage(sourceId))
            assertNull(search.evidence(sourceId))
            assertTrue(!search.isCurrent(live))
            assertNull(runtime.currentSource(sourceId))
            assertNull(fixtureInstaller.trustedInstalledPackage(sourceId))
        } finally {
            file.writeBytes(original)
        }
    }

    @Test
    fun resumed_pending_candidate_records_source_unavailable_without_evidence_or_request() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val identity = BookIdentity.Remote(sourceId, "resume-unavailable")
        assertTrue(
            library.addToLibrary(
                LibraryBook(
                    identity = identity,
                    title = "恢复中的远程书",
                    addedAt = Instant.EPOCH,
                    metadataUpdatedAt = Instant.EPOCH,
                ),
            ),
        )

        val captureRuntime = UpdateSourceRuntime(context, library)
        val candidate = captureRuntime.candidates().books.single { it.identity == identity }
        assertTrue(candidate.eligible)
        val availability = requireNotNull(library.sourceAvailability(sourceId))
        assertTrue(availability.available)

        val store = RoomUpdateStore(database, captureRuntime)
        val now = System.currentTimeMillis()
        val sessionLease = requireNotNull(
            store.startSession(
                id = "resume-unavailable",
                trigger = "manual",
                candidates = listOf(candidate),
                now = now,
                leaseExpiresAt = now + 60_000L,
            ),
        )
        assertEquals(listOf(identity), store.pendingCandidates(sessionLease, 8).map { it.identity })
        assertTrue(store.relinquishLease(sessionLease, now))
        assertEquals(UpdateSessionStates.QUEUED, store.snapshots.first().session?.state)

        library.setSourceAvailability(
            sourceId = sourceId,
            version = packageInfo.manifest.version.original,
            available = false,
            generation = availability.generation + 1L,
        )
        val resumedRuntime = UpdateSourceRuntime(context, library)
        Phase2SourceGateway.resetOperationCounts()
        val coordinator = UpdateCoordinator(store, UpdateSourceProbe(context, resumedRuntime), resumedRuntime::candidates)

        assertEquals(UpdateRunOutcome.COMPLETED, withTimeout(10_000L) { coordinator.runDetailed("manual") })

        val snapshot = store.snapshots.first()
        val session = requireNotNull(snapshot.session)
        val item = snapshot.sessionItems.single()
        assertEquals(UpdateSessionStates.PARTIAL, session.state)
        assertEquals(1, session.completed)
        assertEquals(0, session.failed)
        assertEquals("unavailable=1", session.reason)
        assertEquals(identity, item.identity)
        assertEquals("UNAVAILABLE", item.state)
        assertEquals("source-unavailable", item.reason)
        assertNull(item.anchor)
        assertNull(store.previousAnchor(candidate))
        assertTrue(snapshot.updates.isEmpty())
        assertEquals(0, Phase2SourceGateway.sourceRequestCount())
        assertEquals(0, Phase2SourceGateway.liveTransportRequestCount())
        assertEquals(0, Phase2SourceGateway.websiteMutationCount())
    }
}
