/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.core.database.ImportSessionStatus
import org.tsuyomi.core.files.StorageRoots
import org.tsuyomi.core.publication.OriginalCatalogState
import org.tsuyomi.core.publication.PublicationOriginalStore
import org.tsuyomi.shared.backup.TransferLocalPublicationMetadata
import org.tsuyomi.shared.librarydomain.LocalPublicationFormat
import org.tsuyomi.core.database.RoomTransferRepository
import org.tsuyomi.core.database.TsuyomiDatabase
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.core.database.RoomLibraryRepository
import org.tsuyomi.core.preferences.PortableReaderPreferencesRepository
import org.tsuyomi.feature.backup.TransferFailureKind
import org.tsuyomi.feature.backup.TransferUiState
import org.tsuyomi.shared.backup.ImportKind
import org.tsuyomi.shared.backup.ImportPlan
import org.tsuyomi.shared.backup.ImportPlanCodec
import org.tsuyomi.shared.backup.PortableReaderPreferences
import org.tsuyomi.shared.backup.TransferBook
import org.tsuyomi.shared.backup.TransferCodec
import org.tsuyomi.shared.backup.TransferSnapshot
import org.tsuyomi.shared.model.BookIdentity

@RunWith(AndroidJUnit4::class)
class TransferCoordinatorInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    @Test
    fun prepared_archive_resumes_with_retained_input_after_owner_recreation_and_original_promotion() = runBlocking {
        for (promotedBeforeRecovery in listOf(false, true)) {
            val fixture = fixture("archive-journal-$promotedBeforeRecovery")
            val root = File(context.noBackupFilesDir, "archive-journal-${UUID.randomUUID()}")
            val sourceStore = PublicationOriginalStore(StorageRoots(File(root, "source"), File(root, "source-cache")))
            val destinationStore = PublicationOriginalStore(StorageRoots(File(root, "destination"), File(root, "destination-cache")))
            val identity = BookIdentity.Local(UUID.randomUUID().toString())
            val originalBytes = "durable validated archive original".toByteArray()
            val sha = TransferCodec.digest(originalBytes)
            val descriptor = org.tsuyomi.core.publication.PublicationArchiveOriginal(identity.publicationId, LocalPublicationFormat.EPUB, sha, originalBytes.size.toLong())
            val metadata = TransferLocalPublicationMetadata(LocalPublicationFormat.EPUB, sha, originalBytes.size.toLong())
            val incoming = TransferBook(identity, "Archive recovered", updatedAt = Instant.EPOCH, localPublication = metadata)
            val payload = TransferCodec.encode(TransferSnapshot(Instant.EPOCH, listOf(incoming), emptyList(), PortableReaderPreferences(flow = "paged")))
            try {
                sourceStore.stage(originalBytes.inputStream()).use { assertTrue(sourceStore.commit(it, identity.publicationId, LocalPublicationFormat.EPUB).confirmCatalogCommit()) }
                val sourceArchive = org.tsuyomi.core.publication.PublicationOriginalArchive(sourceStore)
                val archiveBytes = java.io.ByteArrayOutputStream().apply { sourceArchive.export(payload, listOf(descriptor), this) }.toByteArray()
                val destinationArchive = org.tsuyomi.core.publication.PublicationOriginalArchive(destinationStore)
                val inspection = destinationArchive.inspect(archiveBytes.inputStream())
                val first = TransferImportSessionOwner(context, fixture.repository, fixture.preferenceRepository::applyImport,
                    TransferPresentationState(), originals = { destinationStore }, preferences = fixture.preferenceRepository)
                try {
                    inspection.openTransferPayload().use { first.readForReview(it) }
                    assertTrue(first.prepareConfirmation(inspection) { publish -> publish() })
                } finally { inspection.close() }
                val pending = checkNotNull(fixture.repository.pending())
                val retainedArchive = File(File(pending.normalizedPlanPath).parentFile, pending.id + ".zip")
                assertTrue(retainedArchive.isFile)
                if (promotedBeforeRecovery) {
                    destinationStore.stage(originalBytes.inputStream()).use { destinationStore.commit(it, identity.publicationId, LocalPublicationFormat.EPUB) }
                }
                val protectedOriginals = checkNotNull(first.pendingPreparedPublicationIds())
                assertEquals(setOf(identity.publicationId), protectedOriginals)
                destinationStore.recover(emptyMap(), protectedOriginals)

                val recoveredPresentation = TransferPresentationState()
                val recovered = TransferImportSessionOwner(context, fixture.repository, fixture.preferenceRepository::applyImport,
                    recoveredPresentation, originals = { destinationStore }, preferences = fixture.preferenceRepository,
                    restoreArchive = { file, plan, apply ->
                        val restoredInspection = file.inputStream().use { destinationArchive.inspect(it) }
                        try {
                            val catalog = plan.books.associate { book ->
                                val local = book.identity as BookIdentity.Local
                                val original = checkNotNull(book.localPublication)
                                local.publicationId to OriginalCatalogState(original.format, original.originalSha256, original.originalSizeBytes, false)
                            }
                            val result = destinationArchive.restore(restoredInspection, catalog) { _, originals ->
                                apply(originals.filter { it.status == org.tsuyomi.core.publication.PublicationArchiveOriginalStatus.RESTORED ||
                                    it.status == org.tsuyomi.core.publication.PublicationArchiveOriginalStatus.ALREADY_PRESENT }
                                    .mapTo(linkedSetOf()) { BookIdentity.Local(it.original.publicationId) })
                            }
                            assertTrue(result.metadataApplied)
                        } finally { restoredInspection.close() }
                    })
                recovered.recoverPendingImport()
                assertTrue(recoveredPresentation.state is TransferUiState.Completed)
                assertTrue(recoveredPresentation.recoveryReady)
                assertNull(fixture.repository.pending())
                val book = checkNotNull(RoomLibraryRepository(fixture.database).book(identity))
                assertTrue(checkNotNull(book.localPublication).originalAvailable)
                assertTrue(destinationStore.verifyOriginalForTransferRecovery(identity.publicationId,
                    OriginalCatalogState(LocalPublicationFormat.EPUB, sha, originalBytes.size.toLong(), true)))
                assertTrue(destinationStore.original(identity.publicationId) != null)
                assertFalse(File(pending.normalizedPlanPath).exists())
                assertFalse(retainedArchive.exists())
            } finally { fixture.close(); root.deleteRecursively() }
        }
    }

    @Test
    fun legacy_digest_recovery_preserves_settings_until_disclosed_explicit_retry() = runBlocking {
        val fixture = fixture("legacy-receipt")
        try {
            fixture.repository.prepare(fixture.sessionId, fixture.plan, fixture.digest, fixture.planFile.absolutePath, "{}", Instant.EPOCH)
            fixture.repository.applyRoomPlan(fixture.sessionId, fixture.digest, fixture.plan)
            fixture.preferenceRepository.update(PortableReaderPreferences(flow = "dual"))
            fixture.dataStore.edit { it[stringPreferencesKey("last_applied_import_digest")] = fixture.digest }
            fixture.coordinator.recoverPendingImport()
            val failure = fixture.coordinator.state as TransferUiState.RecoveryFailure
            assertFalse(failure.canAbort)
            assertEquals(context.getString(R.string.transfer_recovery_legacy_preferences), failure.safeMessage)
            assertEquals("dual", fixture.preferenceRepository.preferences.first().flow)
            assertEquals(ImportSessionStatus.ROOM_APPLIED, fixture.repository.pending()?.status)
            fixture.coordinator.abortRecovery()
            assertEquals("dual", fixture.preferenceRepository.preferences.first().flow)
            assertEquals(1, fixture.repository.exportSnapshot(Instant.EPOCH, null).library.size)
            fixture.coordinator.retryRecovery()
            assertTrue(fixture.coordinator.state is TransferUiState.Completed)
            assertEquals("paged", fixture.preferenceRepository.preferences.first().flow)
            fixture.preferenceRepository.update(PortableReaderPreferences(flow = "scroll"))
            fixture.preferenceRepository.applyImport(fixture.plan.readerPreferences, false, fixture.sessionId, fixture.digest)
            assertEquals("scroll", fixture.preferenceRepository.preferences.first().flow)
        } finally { fixture.close() }
    }

    @Test
    fun startup_recovery_job_survives_the_route_that_requested_it() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val fixture = fixture("application-owner", beforePreferenceImport = { entered.complete(Unit); release.await() })
        val applicationJob = SupervisorJob()
        val applicationScope = CoroutineScope(applicationJob + Dispatchers.Default)
        try {
            fixture.repository.prepare(fixture.sessionId, fixture.plan, fixture.digest, fixture.planFile.absolutePath, "{}", Instant.EPOCH)
            val ownedJob = CompletableDeferred<Job>()
            val route = launch {
                ownedJob.complete(checkNotNull(fixture.coordinator.startRecovery(applicationScope)))
                awaitCancellation()
            }
            val recovery = ownedJob.await()
            withTimeout(5_000) { entered.await() }
            assertTrue(fixture.coordinator.isolationReady)
            assertFalse(fixture.coordinator.recoveryReady)
            route.cancelAndJoin()
            assertTrue(recovery.isActive)
            release.complete(Unit)
            withTimeout(5_000) { recovery.join() }
            assertTrue(fixture.coordinator.recoveryReady)
            assertTrue(fixture.coordinator.state is TransferUiState.Completed)
        } finally { release.complete(Unit); applicationJob.cancelAndJoin(); fixture.close() }
    }

    @Test
    fun room_applied_replay_keeps_later_settings_but_new_same_digest_import_applies() = runBlocking {
        val fixture = fixture("session-receipt")
        val input = File(context.cacheDir, "same-digest-${fixture.sessionId}.json")
        try {
            fixture.repository.prepare(fixture.sessionId, fixture.plan, fixture.digest, fixture.planFile.absolutePath, "{}", Instant.EPOCH)
            fixture.repository.applyRoomPlan(fixture.sessionId, fixture.digest, fixture.plan)
            fixture.preferenceRepository.applyImport(fixture.plan.readerPreferences, false, fixture.sessionId, fixture.digest)
            fixture.preferenceRepository.update(PortableReaderPreferences(flow = "dual"))
            fixture.coordinator.recoverPendingImport()
            assertTrue(fixture.coordinator.state is TransferUiState.Completed)
            assertEquals("dual", fixture.preferenceRepository.preferences.first().flow)
            input.writeBytes(TransferCodec.encode(TransferSnapshot(Instant.EPOCH, fixture.plan.books, emptyList(), fixture.plan.readerPreferences)))
            fixture.coordinator.readForReview(Uri.fromFile(input), context.contentResolver)
            fixture.coordinator.confirmImport()
            assertTrue(fixture.coordinator.state is TransferUiState.Completed)
            assertTrue(fixture.repository.latest()?.id != fixture.sessionId)
            assertEquals(fixture.digest, fixture.repository.latest()?.planDigest)
            assertEquals("paged", fixture.preferenceRepository.preferences.first().flow)
        } finally { input.delete(); fixture.close() }
    }

    @Test
    fun recovery_cancellation_is_not_readiness_or_success() = runBlocking {
        val fixture = fixture("cancelled-recovery", beforePreferenceImport = { throw CancellationException("injected-cancellation") })
        try {
            fixture.repository.prepare(fixture.sessionId, fixture.plan, fixture.digest, fixture.planFile.absolutePath, "{}", Instant.EPOCH)
            val error = runCatching { fixture.coordinator.recoverPendingImport() }.exceptionOrNull()
            assertTrue(error is CancellationException)
            assertFalse(fixture.coordinator.recoveryReady)
            assertTrue(fixture.coordinator.isolationReady)
            assertEquals(ImportSessionStatus.ROOM_APPLIED, fixture.repository.pending()?.status)
            assertTrue(fixture.coordinator.state is TransferUiState.Recovery)
        } finally { fixture.close() }
    }

    @Test
    fun live_confirmation_serializes_startup_recovery_and_unrelated_edits_remain_usable() = runBlocking {
        val enteredPreferences = CompletableDeferred<Unit>()
        val releasePreferences = CompletableDeferred<Unit>()
        val preferenceCalls = java.util.concurrent.atomic.AtomicInteger()
        val fixture = fixture("serialized-confirmation", beforePreferenceImport = {
            preferenceCalls.incrementAndGet()
            enteredPreferences.complete(Unit)
            releasePreferences.await()
        })
        val input = File(context.cacheDir, "serialized-${fixture.sessionId}.json")
        try {
            input.writeBytes(TransferCodec.encode(TransferSnapshot(Instant.EPOCH, fixture.plan.books, emptyList(), fixture.plan.readerPreferences)))
            fixture.coordinator.readForReview(Uri.fromFile(input), context.contentResolver)
            val confirming = async(Dispatchers.Default) { fixture.coordinator.confirmImport() }
            withTimeout(5_000) { enteredPreferences.await() }
            val recovering = async(Dispatchers.Default) { fixture.coordinator.recoverPendingImport() }
            val library = RoomLibraryRepository(fixture.database)
            val unrelated = BookIdentity.Remote("fixture.source", "unrelated")
            library.addToLibrary(LibraryBook(unrelated, "Readable unrelated book", Instant.EPOCH, Instant.EPOCH))
            library.setRating(unrelated, 5)
            assertEquals("Readable unrelated book", library.book(unrelated)?.title)
            assertEquals(5, library.libraryEntry(unrelated)?.rating)
            library.setRating(fixture.plan.books.single().identity, 3)
            assertTrue(runCatching { fixture.preferenceRepository.update(PortableReaderPreferences(flow = "dual")) }.isFailure)
            releasePreferences.complete(Unit)
            withTimeout(5_000) { confirming.await(); recovering.await() }
            assertEquals(1, preferenceCalls.get())
            assertNull(fixture.repository.pending())
        } finally { releasePreferences.complete(Unit); input.delete(); fixture.close() }
    }


    @Test
    fun cancellingAStalledImportProviderReturnsBeforeEof() = runBlocking {
        val pipe = ParcelFileDescriptor.createPipe()
        val readJob = Job()
        val prefixRead = CompletableDeferred<Unit>()
        try {
            ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { output ->
                output.write('a'.code)
                val reading = async(Dispatchers.IO) {
                    PolledPublicationInput(pipe[0], readJob::ensureActive).use { input ->
                        assertEquals('a'.code, input.read())
                        prefixRead.complete(Unit)
                        input.read()
                    }
                }
                withTimeout(5_000) { prefixRead.await() }
                readJob.cancel()
                val failure = try {
                    withTimeout(5_000) { reading.await() }
                    null
                } catch (error: CancellationException) {
                    error
                }
                assertTrue("Cancellation must finish while the provider remains open",
                    failure is CancellationException && failure !is TimeoutCancellationException)
            }
        } finally {
            readJob.cancel()
            pipe.forEach { it.close() }
        }
    }

    @Test
    fun recoveryCompletesEveryDurableImportStage() = runBlocking {
        for (stage in listOf(ImportSessionStatus.PREPARED, ImportSessionStatus.ROOM_APPLIED, ImportSessionStatus.PREFERENCES_APPLIED)) {
            val fixture = fixture(stage.name.lowercase())
            try {
                fixture.repository.prepare(
                    fixture.sessionId,
                    fixture.plan,
                    fixture.digest,
                    fixture.planFile.absolutePath,
                    "{}",
                    Instant.EPOCH,
                )
                if (stage != ImportSessionStatus.PREPARED) {
                    fixture.repository.applyRoomPlan(fixture.sessionId, fixture.digest, fixture.plan)
                }
                if (stage == ImportSessionStatus.PREFERENCES_APPLIED) {
                    assertTrue(fixture.repository.markPreferencesApplied(fixture.sessionId, fixture.digest))
                }

                fixture.coordinator.recoverPendingImport()

                assertTrue(fixture.coordinator.recoveryReady)
                assertTrue(fixture.coordinator.state is TransferUiState.Completed)
                assertNull(fixture.repository.pending())
                assertFalse(fixture.planFile.exists())
                assertEquals(1, fixture.repository.exportSnapshot(Instant.EPOCH, null).library.size)
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun preparedArchiveRecoveryPreservesOriginalAndRetryRejectsStaleRestoredId() = runBlocking {
        val sessionId = "prepared-archive-${UUID.randomUUID()}"
        val database = Room.inMemoryDatabaseBuilder(context, TsuyomiDatabase::class.java).allowMainThreadQueries().build()
        val repository = RoomTransferRepository(database)
        val publicationId = UUID.randomUUID().toString()
        val identity = BookIdentity.Local(publicationId)
        val originalBytes = "promoted archive original".toByteArray()
        val expected = OriginalCatalogState(
            LocalPublicationFormat.EPUB,
            TransferCodec.digest(originalBytes),
            originalBytes.size.toLong(),
            false,
        )
        val storeRoot = File(context.noBackupFilesDir, "transfer-originals-$sessionId")
        val originals = PublicationOriginalStore(StorageRoots(File(storeRoot, "no-backup"), File(storeRoot, "cache")))
        val plan = ImportPlan(
            kind = ImportKind.TSUYOMI_TRANSFER,
            sourceCreatedAt = Instant.EPOCH,
            books = listOf(
                TransferBook(
                    identity = identity,
                    title = "恢复的本地书",
                    updatedAt = Instant.EPOCH,
                    localPublication = TransferLocalPublicationMetadata(
                        format = expected.format,
                        originalSha256 = expected.sha256,
                        originalSizeBytes = expected.sizeBytes,
                    ),
                ),
            ),
            shelves = emptyList(),
            readerPreferences = null,
        )
        val planBytes = ImportPlanCodec.encode(plan)
        val digest = TransferCodec.digest(planBytes)
        val planFile = File(context.noBackupFilesDir, "import-plans/$sessionId.json").apply {
            parentFile?.mkdirs()
            writeBytes(planBytes)
        }
        val presentation = TransferPresentationState()
        val owner = TransferImportSessionOwner(context, repository, { _, _, _, _ -> }, presentation, originals = { originals })
        try {
            val staged = originals.stage(originalBytes.inputStream())
            try {
                originals.commit(staged, publicationId, expected.format)
            } finally {
                staged.close()
            }
            repository.prepare(
                sessionId,
                plan,
                digest,
                planFile.absolutePath,
                """{"reader":false,"forceManualEInk":false,"restoredPublications":["$publicationId"]}""",
                Instant.EPOCH,
            )
            planFile.writeText("{}")

            owner.recoverPendingImport()

            assertTrue(presentation.state is TransferUiState.RecoveryFailure)
            val transferOwnedIds = checkNotNull(owner.pendingPreparedPublicationIds())
            assertEquals(setOf(publicationId), transferOwnedIds)
            val storeResult = originals.recover(emptyMap(), transferOwnedIds).single()
            assertEquals(org.tsuyomi.core.publication.PublicationJobStatus.PRESERVED, storeResult.status)
            val originalFile = File(storeRoot, "no-backup/publication-originals/books/$publicationId/original.bin")
            assertTrue(originalFile.isFile)
            assertTrue(originals.verifyOriginalForTransferRecovery(publicationId, expected))

            assertTrue(originalFile.delete())
            planFile.writeBytes(planBytes)
            owner.retryRecovery()

            assertTrue(presentation.state is TransferUiState.RecoveryFailure)
            assertEquals(ImportSessionStatus.PREPARED, repository.pending()?.status)
            assertNull(RoomLibraryRepository(database).book(identity))

            originalFile.writeBytes(originalBytes)
            owner.retryRecovery()

            assertTrue(presentation.state is TransferUiState.Completed)
            assertNull(repository.pending())
            val imported = checkNotNull(RoomLibraryRepository(database).book(identity))
            assertTrue(checkNotNull(imported.localPublication).originalAvailable)
        } finally {
            database.close()
            planFile.delete()
            storeRoot.deleteRecursively()
        }
    }

    @Test
    fun recoveryFailureCanRetryAfterPlanIsRepaired() = runBlocking {
        val fixture = fixture("retry")
        try {
            fixture.repository.prepare(fixture.sessionId, fixture.plan, fixture.digest, fixture.planFile.absolutePath, "{}", Instant.EPOCH)
            fixture.planFile.writeText("{}")

            fixture.coordinator.recoverPendingImport()

            assertFalse(fixture.coordinator.recoveryReady)
            assertTrue(fixture.coordinator.isolationReady)
            assertTrue(fixture.coordinator.state is TransferUiState.RecoveryFailure)
            assertTrue((fixture.coordinator.state as TransferUiState.RecoveryFailure).canAbort)
            assertEquals(ImportSessionStatus.PREPARED, fixture.repository.pending()?.status)
            val retainedPlan = fixture.planFile.readBytes()
            val pending = fixture.repository.pending()
            fixture.coordinator.readForReview(Uri.parse("content://org.tsuyomi.android.missing/reselection"), context.contentResolver)
            assertTrue(fixture.coordinator.state is TransferUiState.RecoveryFailure)
            assertEquals(pending, fixture.repository.pending())
            assertTrue(retainedPlan.contentEquals(fixture.planFile.readBytes()))

            fixture.planFile.writeBytes(ImportPlanCodec.encode(fixture.plan))
            fixture.coordinator.retryRecovery()

            assertTrue(fixture.coordinator.state is TransferUiState.Completed)
            assertNull(fixture.repository.pending())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun recoveryFailureCanAbortOnlyPreparedSession() = runBlocking {
        val fixture = fixture("abort")
        try {
            fixture.repository.prepare(fixture.sessionId, fixture.plan, fixture.digest, fixture.planFile.absolutePath, "{}", Instant.EPOCH)
            fixture.planFile.writeText("{}")

            fixture.coordinator.recoverPendingImport()
            fixture.coordinator.abortRecovery()

            assertTrue(fixture.coordinator.recoveryReady)
            assertEquals(ImportSessionStatus.ABORTED, fixture.repository.latest()?.status)
            assertNull(fixture.repository.pending())
            assertFalse(fixture.planFile.exists())
            assertTrue(fixture.coordinator.state is TransferUiState.Idle)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun abort_intent_releases_scope_before_interrupted_journal_cleanup_for_recovery_and_confirmation() = runBlocking {
        for (path in listOf("abort-before", "abort-during", "confirmation-before", "confirmation-during")) {
            val fixture = fixture(path)
            val library = RoomLibraryRepository(fixture.database)
            val identity = fixture.plan.books.single().identity
            library.saveBook(LibraryBook(identity, "Retained before abort", Instant.EPOCH, Instant.EPOCH))
            var interruptedSession: org.tsuyomi.core.database.ImportSession? = null
            var cleanupReached = false
            val owner = TransferImportSessionOwner(context, fixture.repository, fixture.preferenceRepository::applyImport,
                TransferPresentationState(), originals = { (context.applicationContext as TsuyomiApplication).localPublications.originals },
                preferences = fixture.preferenceRepository, journalCleanup = { file ->
                    runBlocking {
                        cleanupReached = true
                        val session = checkNotNull(fixture.repository.pending())
                        interruptedSession = session
                        assertEquals(ImportSessionStatus.ABORTED_CLEANUP_PENDING, session.status)
                        assertFalse(fixture.repository.isBookIsolated(identity))
                        library.saveBook(checkNotNull(library.book(identity)).copy(title = "Editable during cleanup"))
                        fixture.preferenceRepository.update(PortableReaderPreferences(flow = "dual"))
                        assertTrue(file.isFile)
                        val archive = File(file.parentFile, file.name.removeSuffix(".json") + ".zip")
                        assertTrue(archive.isFile)
                        if (path.endsWith("during")) assertTrue(archive.delete())
                        throw CancellationException("interrupted abort cleanup")
                    }
                })
            try {
                val failure = runCatching {
                    if (path.startsWith("abort")) {
                        fixture.repository.prepare(fixture.sessionId, fixture.plan, fixture.digest, fixture.planFile.absolutePath, "{}", Instant.EPOCH)
                        fixture.preferenceRepository.beginImport(fixture.sessionId, fixture.digest, fixture.plan.readerPreferences, false)
                        File(fixture.planFile.parentFile, fixture.sessionId + ".zip").writeText("retained archive")
                        owner.abortRecovery()
                    } else {
                        val payload = TransferCodec.encode(TransferSnapshot(Instant.EPOCH, fixture.plan.books, emptyList(), fixture.plan.readerPreferences))
                        owner.readForReview(payload.inputStream())
                        owner.prepareConfirmation { publish ->
                            publish()
                            val session = checkNotNull(fixture.repository.pending())
                            File(File(session.normalizedPlanPath).parentFile, session.id + ".zip").writeText("retained archive")
                            error("confirmation interrupted after PREPARED")
                        }
                    }
                }.exceptionOrNull()
                assertTrue(failure is CancellationException)
                assertTrue(cleanupReached)
                val session = checkNotNull(interruptedSession)
                assertEquals(ImportSessionStatus.ABORTED_CLEANUP_PENDING, fixture.repository.pending()?.status)
                assertTrue(File(session.normalizedPlanPath).isFile)
                val presentation = TransferPresentationState()
                val recreated = TransferImportSessionOwner(context, fixture.repository, fixture.preferenceRepository::applyImport,
                    presentation, originals = { (context.applicationContext as TsuyomiApplication).localPublications.originals }, preferences = fixture.preferenceRepository)
                recreated.recoverPendingImport()
                assertNull(fixture.repository.pending())
                assertEquals(ImportSessionStatus.ABORTED, fixture.repository.latest()?.status)
                assertTrue(presentation.recoveryReady)
                assertTrue(presentation.isolationReady)
                assertFalse(File(session.normalizedPlanPath).exists())
                assertFalse(File(File(session.normalizedPlanPath).parentFile, session.id + ".zip").exists())
                assertEquals("Editable during cleanup", library.book(identity)?.title)
                assertEquals("dual", fixture.preferenceRepository.preferences.first().flow)
            } finally { fixture.close() }
        }
    }

    @Test
    fun recoveryDoesNotOfferAbortAfterRoomWasApplied() = runBlocking {
        val fixture = fixture("abort-guard")
        try {
            fixture.repository.prepare(fixture.sessionId, fixture.plan, fixture.digest, fixture.planFile.absolutePath, "{}", Instant.EPOCH)
            fixture.repository.applyRoomPlan(fixture.sessionId, fixture.digest, fixture.plan)
            fixture.planFile.writeText("{}")

            fixture.coordinator.recoverPendingImport()
            fixture.coordinator.abortRecovery()

            val failure = fixture.coordinator.state as TransferUiState.RecoveryFailure
            assertFalse(failure.canAbort)
            assertTrue(fixture.coordinator.isolationReady)
            assertNull(fixture.coordinator.pendingPreparedPublicationIds())
            assertEquals(ImportSessionStatus.ROOM_APPLIED, fixture.repository.pending()?.status)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun recoveryBlocksTamperedPlanAndRetainsJournal() = runBlocking {
        val fixture = fixture("tampered")
        try {
            fixture.repository.prepare(fixture.sessionId, fixture.plan, fixture.digest, fixture.planFile.absolutePath, "{}", Instant.EPOCH)
            fixture.planFile.writeText("{}")

            fixture.coordinator.recoverPendingImport()

            assertFalse(fixture.coordinator.recoveryReady)
            assertTrue(fixture.coordinator.isolationReady)
            assertTrue(fixture.coordinator.state is TransferUiState.RecoveryFailure)
            assertEquals(ImportSessionStatus.PREPARED, fixture.repository.pending()?.status)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun cleanupPendingIsDiscoveredAndCanBeRetried() = runBlocking {
        val fixture = fixture("cleanup")
        try {
            fixture.repository.prepare(fixture.sessionId, fixture.plan, fixture.digest, fixture.planFile.absolutePath, "{}", Instant.EPOCH)
            assertTrue(fixture.repository.abort(fixture.sessionId, fixture.digest, cleanupPending = true))
            assertTrue(fixture.planFile.delete())
            assertTrue(fixture.planFile.mkdirs())
            File(fixture.planFile, "blocked").writeText("blocked")

            fixture.coordinator.recoverPendingImport()

            assertFalse(fixture.coordinator.recoveryReady)
            assertTrue(fixture.coordinator.isolationReady)
            assertEquals(ImportSessionStatus.ABORTED_CLEANUP_PENDING, fixture.repository.pending()?.status)
            assertTrue(fixture.coordinator.state is TransferUiState.RecoveryFailure)
            assertTrue((fixture.coordinator.state as TransferUiState.RecoveryFailure).canRetryCleanup)

            assertTrue(File(fixture.planFile, "blocked").delete())
            assertTrue(fixture.planFile.delete())
            fixture.coordinator.retryRecovery()

            assertNull(fixture.repository.pending())
            assertEquals(ImportSessionStatus.ABORTED, fixture.repository.latest()?.status)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun abortedCleanupRecoveryAcceptsAlreadyMissingPlanFile() = runBlocking {
        val fixture = fixture("missing-cleanup")
        try {
            fixture.repository.prepare(fixture.sessionId, fixture.plan, fixture.digest, fixture.planFile.absolutePath, "{}", Instant.EPOCH)
            assertTrue(fixture.repository.abort(fixture.sessionId, fixture.digest, cleanupPending = true))
            assertTrue(fixture.planFile.delete())

            fixture.coordinator.recoverPendingImport()

            assertTrue(fixture.coordinator.recoveryReady)
            assertNull(fixture.repository.pending())
            assertEquals(ImportSessionStatus.ABORTED, fixture.repository.latest()?.status)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun confirmImportFailureAfterRoomCommitExposesRetryableRecovery() = runBlocking {
        var failPreferences = true
        val fixture = fixture("confirm-post-room") { failPreferences }
        val input = File(context.cacheDir, "confirm-${fixture.sessionId}.json")
        try {
            input.writeBytes(
                TransferCodec.encode(
                    TransferSnapshot(Instant.EPOCH, fixture.plan.books, emptyList(), fixture.plan.readerPreferences),
                ),
            )
            fixture.coordinator.readForReview(Uri.fromFile(input), context.contentResolver)

            fixture.coordinator.confirmImport()

            val failure = fixture.coordinator.state as TransferUiState.RecoveryFailure
            assertFalse(failure.canAbort)
            assertEquals(ImportSessionStatus.ROOM_APPLIED, fixture.repository.pending()?.status)

            failPreferences = false
            fixture.coordinator.retryRecovery()
            assertTrue(fixture.coordinator.state is TransferUiState.Completed)
            assertNull(fixture.repository.pending())
        } finally {
            input.delete()
            fixture.close()
        }
    }

    @Test
    fun reviewSurfacesRoomConflictsBeforeAnyImportMutation() = runBlocking {
        val fixture = fixture("review-conflict")
        val input = File(context.cacheDir, "review-${fixture.sessionId}.json")
        try {
            val identity = fixture.plan.books.single().identity
            val existingAt = Instant.parse("2026-08-09T00:00:00Z")
            val library = RoomLibraryRepository(fixture.database)
            library.addToLibrary(LibraryBook(identity, "本地标题", Instant.EPOCH, existingAt))
            input.writeBytes(
                TransferCodec.encode(
                    TransferSnapshot(
                        createdAt = Instant.EPOCH,
                        library = listOf(TransferBook(identity, "导入标题", updatedAt = existingAt.minusSeconds(1))),
                        shelves = emptyList(),
                        readerPreferences = null,
                    ),
                ),
            )

            fixture.coordinator.readForReview(Uri.fromFile(input), context.contentResolver)

            val review = fixture.coordinator.state as TransferUiState.Review
            assertTrue(review.value.conflictCodes.any { it.startsWith("existing-book-metadata-retained · ") })
            assertEquals("本地标题", library.book(identity)?.title)
            assertNull(fixture.repository.pending())
        } finally {
            input.delete()
            fixture.close()
        }
    }

    @Test
    fun confirmationReopensReviewWhenDatabaseConflictsChanged() = runBlocking {
        val fixture = fixture("review-refresh")
        val input = File(context.cacheDir, "review-refresh-${fixture.sessionId}.json")
        try {
            input.writeBytes(
                TransferCodec.encode(
                    TransferSnapshot(Instant.EPOCH, fixture.plan.books, emptyList(), fixture.plan.readerPreferences),
                ),
            )
            fixture.coordinator.readForReview(Uri.fromFile(input), context.contentResolver)
            assertTrue(fixture.coordinator.state is TransferUiState.Review)
            val incoming = fixture.plan.books.single()
            RoomLibraryRepository(fixture.database).addToLibrary(
                LibraryBook(incoming.identity, "确认前本地变更", Instant.EPOCH, Instant.EPOCH.plusSeconds(1)),
            )

            fixture.coordinator.confirmImport()

            val refreshed = fixture.coordinator.state as TransferUiState.Review
            assertTrue(refreshed.value.conflictCodes.any { it.startsWith("existing-book-metadata-retained · ") })
            assertNull(fixture.repository.pending())
            assertEquals("确认前本地变更", RoomLibraryRepository(fixture.database).book(incoming.identity)?.title)
        } finally {
            input.delete()
            fixture.close()
        }
    }

    @Test
    fun malformedReaderPreferencesFinishInFailureInsteadOfWorking() = runBlocking {
        val fixture = fixture("invalid-preferences")
        val input = File(context.cacheDir, "invalid-${fixture.sessionId}.json")
        try {
            input.writeText(
                """{"format":"tsuyomi-transfer","version":1,"createdAt":"2026-08-08T00:00:00Z","library":[],"shelves":[],"preferences":{"reader":{"flow":1}}}""",
            )

            fixture.coordinator.readForReview(Uri.fromFile(input), context.contentResolver)

            assertEquals(TransferFailureKind.IMPORT_READ, (fixture.coordinator.state as TransferUiState.Failure).kind)
            assertNull(fixture.repository.pending())
            input.writeBytes(TransferCodec.encode(TransferSnapshot(Instant.EPOCH, fixture.plan.books, emptyList(), fixture.plan.readerPreferences)))
            fixture.coordinator.readForReview(Uri.fromFile(input), context.contentResolver)
            assertTrue(fixture.coordinator.state is TransferUiState.Review)
            assertNull(fixture.repository.pending())
        } finally {
            input.delete()
            fixture.close()
        }
    }

    @Test
    fun recoveryFailureUsesTheRefreshedDurableStage() = runBlocking {
        val fixture = fixture("recovery-stage") { true }
        try {
            fixture.repository.prepare(
                fixture.sessionId,
                fixture.plan,
                fixture.digest,
                fixture.planFile.absolutePath,
                "{}",
                Instant.EPOCH,
            )

            fixture.coordinator.recoverPendingImport()

            val failure = fixture.coordinator.state as TransferUiState.RecoveryFailure
            assertFalse(failure.canAbort)
            assertEquals(ImportSessionStatus.ROOM_APPLIED, fixture.repository.pending()?.status)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun exportPreflightSurvivesRecreationAndRejectsStaleCallbacks() = runBlocking {
        val fixture = fixture("export")
        try {
            val readerPreferences = requireNotNull(fixture.plan.readerPreferences)
            val first = fixture.coordinator.prepareExport(readerPreferences) ?: error("missing first preflight")
            val second = fixture.coordinator.prepareExport(readerPreferences) ?: error("missing second preflight")
            val firstFile = preflightFile(first)
            val secondFile = preflightFile(second)

            fixture.coordinator.cancelPreparedExport(first.ownerGeneration, first.canonicalDigest)
            val staleOutput = File(context.cacheDir, "stale-${fixture.sessionId}.json")
            fixture.coordinator.writePreparedExport(
                Uri.fromFile(staleOutput),
                context.contentResolver,
                first.ownerGeneration,
                first.canonicalDigest,
            )

            assertFalse(firstFile.exists())
            assertFalse(staleOutput.exists())
            assertTrue(secondFile.exists())

            val recreated = TransferCoordinator(context, fixture.repository, fixture.preferenceRepository)
            val restored = recreated.restorePreparedExport(second.ownerGeneration, second.canonicalDigest)
                ?: error("missing restored preflight")
            assertEquals(second.ownerGeneration, restored.ownerGeneration)
            assertEquals(second.canonicalDigest, restored.canonicalDigest)
            val output = File(context.cacheDir, "export-${fixture.sessionId}.json")
            recreated.writePreparedExport(Uri.fromFile(output), context.contentResolver, second.ownerGeneration, second.canonicalDigest)

            assertEquals(second.canonicalDigest, TransferCodec.digest(output.readBytes()))
            assertFalse(secondFile.exists())
            assertTrue(recreated.state is TransferUiState.Exported)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun restoredExportStateInvalidatesOnlyItsMissingPreflightAndPreparesANewerIdentity() = runBlocking {
        val fixture = fixture("export-restore")
        try {
            val readerPreferences = requireNotNull(fixture.plan.readerPreferences)
            val stale = fixture.coordinator.prepareExport(readerPreferences) ?: error("missing stale preflight")
            val staleFile = preflightFile(stale)
            assertTrue(staleFile.delete())
            val recreated = TransferCoordinator(context, fixture.repository, fixture.preferenceRepository)

            assertNull(recreated.restorePreparedExport(stale.ownerGeneration, stale.canonicalDigest))
            val fresh = recreated.prepareExport(readerPreferences) ?: error("missing fresh preflight")
            val freshFile = preflightFile(fresh)
            assertTrue(fresh.ownerGeneration > stale.ownerGeneration)
            assertTrue(freshFile.isFile)

            val staleOutput = File(context.cacheDir, "stale-restored-${fixture.sessionId}.json")
            recreated.writePreparedExport(
                Uri.fromFile(staleOutput),
                context.contentResolver,
                stale.ownerGeneration,
                stale.canonicalDigest,
            )
            assertFalse(staleOutput.exists())
            assertTrue(freshFile.isFile)
            assertNull(recreated.restorePreparedExport(fresh.ownerGeneration, "0".repeat(64)))
            assertTrue(freshFile.isFile)
            assertEquals(fresh.canonicalDigest, requireNotNull(
                recreated.restorePreparedExport(fresh.ownerGeneration, fresh.canonicalDigest),
            ).canonicalDigest)
            recreated.cancelPreparedExport(fresh.ownerGeneration, fresh.canonicalDigest)
            assertFalse(freshFile.exists())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun exportPreflightCleansAfterWriteFailureAndStartupSweep() = runBlocking {
        val fixture = fixture("export-cleanup")
        try {
            val readerPreferences = requireNotNull(fixture.plan.readerPreferences)
            val prepared = fixture.coordinator.prepareExport(readerPreferences) ?: error("missing preflight")
            val preparedFile = preflightFile(prepared)
            fixture.coordinator.writePreparedExport(
                Uri.parse("content://org.tsuyomi.android.missing/export"),
                context.contentResolver,
                prepared.ownerGeneration,
                prepared.canonicalDigest,
            )

            assertFalse(preparedFile.exists())
            assertEquals(TransferFailureKind.EXPORT, (fixture.coordinator.state as TransferUiState.Failure).kind)

            val orphanBytes = TransferCodec.encodeBounded(fixture.repository.exportSnapshot(Instant.EPOCH, fixture.plan.readerPreferences))
                ?: error("missing orphan bytes")
            val orphanDigest = TransferCodec.digest(orphanBytes)
            val orphan = File(context.cacheDir, "transfer-export-preflight/preflight-999999-$orphanDigest.json")
            orphan.parentFile?.mkdirs()
            orphan.writeBytes(orphanBytes)

            TransferCoordinator(context, fixture.repository, fixture.preferenceRepository).recoverPendingImport()

            assertFalse(orphan.exists())
        } finally {
            fixture.close()
        }
    }

    private fun fixture(label: String, beforePreferenceImport: suspend () -> Unit = {}, failPreferenceImports: () -> Boolean = { false }): Fixture {
        val sessionId = "$label-${UUID.randomUUID()}"
        val database = Room.inMemoryDatabaseBuilder(context, TsuyomiDatabase::class.java).allowMainThreadQueries().build()
        val repository = RoomTransferRepository(database)
        val plan = ImportPlan(
            kind = ImportKind.TSUYOMI_TRANSFER,
            sourceCreatedAt = Instant.EPOCH,
            books = listOf(TransferBook(BookIdentity.Remote("org.tsuyomi.wenku8", sessionId), "恢复测试", updatedAt = Instant.EPOCH)),
            shelves = emptyList(),
            readerPreferences = PortableReaderPreferences(flow = "paged"),
        )
        val bytes = ImportPlanCodec.encode(plan)
        val digest = TransferCodec.digest(bytes)
        val directory = File(context.noBackupFilesDir, "import-plans").apply { mkdirs() }
        val planFile = File(directory, "$sessionId.json").apply { writeBytes(bytes) }
        val preferenceFile = context.preferencesDataStoreFile("transfer-$sessionId")
        val dataStore = PreferenceDataStoreFactory.create { preferenceFile }
        val preferenceRepository = PortableReaderPreferencesRepository(dataStore)
        val coordinator = TransferCoordinator(context, repository, preferenceRepository) { reader, forceEInk, importSessionId, importDigest ->
            beforePreferenceImport()
            if (failPreferenceImports()) error("injected-preference-failure")
            preferenceRepository.applyImport(reader, forceEInk, importSessionId, importDigest)
        }
        return Fixture(sessionId, database, repository, plan, digest, planFile, preferenceFile, preferenceRepository, dataStore, coordinator)
    }

    private fun preflightFile(prepared: PreparedExport): File = File(
        context.cacheDir,
        "transfer-export-preflight/preflight-${prepared.ownerGeneration}-${prepared.canonicalDigest}.json",
    )

    private data class Fixture(
        val sessionId: String,
        val database: TsuyomiDatabase,
        val repository: RoomTransferRepository,
        val plan: ImportPlan,
        val digest: String,
        val planFile: File,
        val preferenceFile: File,
        val preferenceRepository: PortableReaderPreferencesRepository,
        val dataStore: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>,
        val coordinator: TransferCoordinator,
    ) {
        fun close() {
            database.close()
            planFile.delete()
            preferenceFile.delete()
        }
    }
}
