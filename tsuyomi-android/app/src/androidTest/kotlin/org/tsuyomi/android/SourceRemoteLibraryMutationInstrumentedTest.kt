/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.net.Uri
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.tsuyomi.feature.browse.BrowseUiState
import org.erdtman.jcs.JsonCanonicalizer
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.tsuyomi.feature.book.SourceBookState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.shared.librarydomain.RemoteReconciliationState
import org.tsuyomi.shared.sourcecontract.RemoteLibraryAddOutcome
import org.tsuyomi.shared.sourcecontract.RemoteLibraryAddResult
import org.tsuyomi.shared.sourcecontract.RemoteLibraryMoveOutcome
import org.tsuyomi.shared.sourcecontract.RemoteLibraryMoveResult
import org.tsuyomi.shared.sourcecontract.RemoteLibraryRemoveOutcome
import org.tsuyomi.shared.sourcecontract.RemoteLibraryRemoveResult
import org.tsuyomi.shared.sourcecontract.RemoteLibraryTargetsResult
import org.tsuyomi.shared.sourcecontract.RemoteTarget
import org.tsuyomi.source.extensionmanager.RemoteOperation

@RunWith(AndroidJUnit4::class)
internal class SourceRemoteLibraryMutationInstrumentedTest : SourceFlowInstrumentedTestFixture() {
    @Test
    fun queuedLegacyActionsCannotAdoptNewSourceEpochBehindAcceptedMutation() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        putCredential(sourceId)
        val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
        assertTrue(library.setAddWritebackEnabled(sourceId, policy.capabilitySetFingerprint, true))
        assertTrue(library.setRemoveWritebackEnabled(sourceId, policy.capabilitySetFingerprint, true))
        assertTrue(library.setMoveWritebackEnabled(sourceId, policy.capabilitySetFingerprint, true))
        for (action in listOf("add", "remove", "move", "targeted-add", "refresh")) {
            val holder = summary(sourceId, "holder-$action", "Already accepted holder")
            val queuedBook = summary(sourceId, "queued-$action", "Retired queued intent")
            val accepted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val capturedEpoch = CompletableDeferred<Unit>()
            val initialPolicySeen = AtomicBoolean()
            var writes = 0
            var reads = 0
            val flow = controller {
                FakeSession(
                    addRemote = { id, token ->
                        directActionTokens.accept(sourceId, id, token)
                        writes++
                        if (id == holder.identity.remoteBookId) {
                            accepted.complete(Unit)
                            release.await()
                        }
                        RemoteLibraryAddResult(org.tsuyomi.shared.model.BookIdentity.Remote(sourceId, id), RemoteLibraryAddOutcome.APPLIED)
                    },
                    removeRemote = { id, token ->
                        directActionTokens.accept(sourceId, id, token)
                        writes++
                        RemoteLibraryRemoveResult(queuedBook.identity, RemoteLibraryRemoveOutcome.APPLIED)
                    },
                    moveRemote = { id, target, token ->
                        directActionTokens.accept(sourceId, id, token)
                        writes++
                        RemoteLibraryMoveResult(queuedBook.identity, target, RemoteLibraryMoveOutcome.APPLIED)
                    },
                    listRemote = { reads++; org.tsuyomi.shared.sourcecontract.RemoteLibraryPage(emptyList(), null, true) },
                )
            }
            try {
                flow.open(packageInfo)
                val inFlight = async { flow.remoteLibrary.addBookToWebsite(holder) }
                withTimeout(5_000) { accepted.await() }
                queryObserver = { sql ->
                    if (sql.startsWith("SELECT", ignoreCase = true)) {
                        if (sql.contains("FROM source_remote_policy", ignoreCase = true)) initialPolicySeen.set(true)
                        if (sql.contains("FROM source_availability", ignoreCase = true) && initialPolicySeen.get()) {
                            // Capture has returned the immutable policy; its authority recheck is
                            // now running before mutex admission. No sleeps or transport callback.
                            capturedEpoch.complete(Unit)
                        }
                    }
                }
                val queued = async {
                    when (action) {
                        "add" -> flow.remoteLibrary.addBookToWebsite(queuedBook)
                        "remove" -> flow.removeBookFromWebsite(queuedBook)
                        "move" -> flow.moveBookOnWebsite(queuedBook, "favorites", "特别收藏")
                        "targeted-add" -> flow.addBookToWebsiteTarget(queuedBook, "favorites", "特别收藏", "default")
                        "refresh" -> flow.refreshRemoteLibrarySnapshot(packageInfo)
                        else -> error("Unsupported queued action")
                    }
                }
                withTimeout(5_000) { capturedEpoch.await() }
                assertFalse(queued.isCompleted)
                library.setSourceEnabled(sourceId, false)
                library.setSourceEnabled(sourceId, true)
                flow.sourceOptionsChanged(sourceId, sourceEnabledChanged = true, favoritesPullChanged = false)
                release.complete(Unit)
                assertEquals(RemoteAddUiResult.Confirmed, withTimeout(5_000) { inFlight.await() })
                val expected = when (action) {
                    "add" -> RemoteAddUiResult.Failure("source-changed")
                    "targeted-add" -> RemoteTargetedAddResult.Failure("source-changed")
                    "refresh" -> RemoteLibrarySnapshotRefreshResult.Failure("source-changed")
                    else -> RemoteMutationUiResult.Failure("source-changed")
                }
                assertEquals(expected, withTimeout(5_000) { queued.await() })
                assertEquals(1, writes)
                assertEquals(0, reads)
                assertEquals(RemoteReconciliationState.CONFIRMED, library.bookReconciliation(sourceId, holder.identity.remoteBookId)?.state)
                assertEquals(null, library.bookReconciliation(sourceId, queuedBook.identity.remoteBookId))
            } finally {
                queryObserver = null
                release.complete(Unit)
                flow.close()
            }
        }
    }

    @Test
    fun sourceAndPermissionChangesInsideAcceptanceCallbackPreventPhysicalWrites() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        putCredential(sourceId)
        val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
        for (operation in listOf(RemoteOperation.ADD, RemoteOperation.REMOVE, RemoteOperation.MOVE)) {
            for (change in listOf("disable", "off-on", "write-permission")) {
                assertTrue(library.setAddWritebackEnabled(sourceId, policy.capabilitySetFingerprint, true))
                assertTrue(library.setRemoveWritebackEnabled(sourceId, policy.capabilitySetFingerprint, true))
                assertTrue(library.setMoveWritebackEnabled(sourceId, policy.capabilitySetFingerprint, true))
                val book = summary(sourceId, "atomic-${operation.name}-$change", "Atomic physical admission")
                val callbackSuspended = CompletableDeferred<Unit>()
                val release = CountDownLatch(1)
                val armed = AtomicBoolean()
                val continuationExecutor = Executors.newSingleThreadExecutor()
                val dispatcher = continuationExecutor.asCoroutineDispatcher()
                var writes = 0
                suspend fun accept(id: String, token: String) {
                    armed.set(true)
                    directActionTokens.accept(sourceId, id, token)
                    writes++
                }
                val flow = controller {
                    FakeSession(
                        addRemote = { id, token ->
                            accept(id, token)
                            RemoteLibraryAddResult(book.identity, RemoteLibraryAddOutcome.APPLIED)
                        },
                        removeRemote = { id, token ->
                            accept(id, token)
                            RemoteLibraryRemoveResult(book.identity, RemoteLibraryRemoveOutcome.APPLIED)
                        },
                        moveRemote = { id, target, token ->
                            accept(id, token)
                            RemoteLibraryMoveResult(book.identity, target, RemoteLibraryMoveOutcome.APPLIED)
                        },
                    )
                }
                try {
                    flow.open(packageInfo)
                    flow.selectBook(book)
                    queryObserver = { sql ->
                        if (sql.startsWith("SELECT", ignoreCase = true) &&
                            sql.contains("FROM source_remote_policy", ignoreCase = true) &&
                            armed.compareAndSet(true, false)
                        ) {
                            // Block only the caller's continuation after its authority lookup, not
                            // Room's query thread/connection. The user change commits before the
                            // acceptance transaction; no production callback or query count seam.
                            continuationExecutor.submit {
                                callbackSuspended.complete(Unit)
                                release.await(10, TimeUnit.SECONDS)
                            }
                        }
                    }
                    val mutation = async(dispatcher) {
                        when (operation) {
                            RemoteOperation.ADD -> flow.addSelectedBookToWebsite()
                            RemoteOperation.REMOVE -> flow.removeBookFromWebsite(book)
                            RemoteOperation.MOVE -> flow.moveBookOnWebsite(book, "favorites", "特别收藏")
                            else -> error("Unsupported operation")
                        }
                    }
                    withTimeout(5_000) { callbackSuspended.await() }
                    assertFalse(mutation.isCompleted)
                    if (change == "write-permission") {
                        when (operation) {
                            RemoteOperation.ADD -> library.setAddWritebackEnabled(sourceId, policy.capabilitySetFingerprint, false)
                            RemoteOperation.REMOVE -> library.setRemoveWritebackEnabled(sourceId, policy.capabilitySetFingerprint, false)
                            RemoteOperation.MOVE -> library.setMoveWritebackEnabled(sourceId, policy.capabilitySetFingerprint, false)
                            else -> error("Unsupported operation")
                        }
                    } else {
                        library.setSourceEnabled(sourceId, false)
                        if (change == "off-on") library.setSourceEnabled(sourceId, true)
                        flow.sourceOptionsChanged(sourceId, sourceEnabledChanged = true, favoritesPullChanged = false)
                    }
                    release.countDown()
                    val expected = if (operation == RemoteOperation.ADD) RemoteAddUiResult.Cancelled else RemoteMutationUiResult.Cancelled
                    assertEquals(expected, withTimeout(5_000) { mutation.await() })
                    assertEquals(0, writes)
                    assertEquals(RemoteReconciliationState.CANCELLED, library.bookReconciliation(sourceId, book.identity.remoteBookId)?.state)
                } finally {
                    armed.set(false)
                    release.countDown()
                    queryObserver = null
                    library.setSourceEnabled(sourceId, true)
                    dispatcher.close()
                    flow.close()
                }
            }
        }
    }

    @Test
    fun sourceDisablementBeforeRemoveOrMoveAcceptancePreventsPhysicalWrites() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        putCredential(sourceId)
        val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
        assertTrue(library.setRemoveWritebackEnabled(sourceId, policy.capabilitySetFingerprint, true))
        assertTrue(library.setMoveWritebackEnabled(sourceId, policy.capabilitySetFingerprint, true))
        for (operation in listOf(RemoteOperation.REMOVE, RemoteOperation.MOVE)) {
            val book = summary(sourceId, "preaccept-${operation.name}", "Retired mutation")
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var writes = 0
            suspend fun accept(remoteBookId: String, token: String) {
                entered.complete(Unit)
                release.await()
                directActionTokens.accept(sourceId, remoteBookId, token)
                writes++
            }
            val flow = controller {
                FakeSession(
                    removeRemote = { id, token ->
                        accept(id, token)
                        RemoteLibraryRemoveResult(book.identity, RemoteLibraryRemoveOutcome.APPLIED)
                    },
                    moveRemote = { id, target, token ->
                        accept(id, token)
                        RemoteLibraryMoveResult(book.identity, target, RemoteLibraryMoveOutcome.APPLIED)
                    },
                )
            }
            try {
                flow.open(packageInfo)
                val mutation = async {
                    if (operation == RemoteOperation.REMOVE) flow.removeBookFromWebsite(book)
                    else flow.moveBookOnWebsite(book, "favorites", "特别收藏")
                }
                withTimeout(5_000) { entered.await() }
                library.setSourceEnabled(sourceId, false)
                flow.sourceOptionsChanged(sourceId, sourceEnabledChanged = true, favoritesPullChanged = false)
                release.complete(Unit)
                assertEquals(RemoteMutationUiResult.Cancelled, mutation.await())
                assertEquals(0, writes)
                assertEquals(RemoteReconciliationState.CANCELLED, library.bookReconciliation(sourceId, book.identity.remoteBookId)?.state)
                assertEquals(RemoteMutationUiResult.Failure("source-disabled"), flow.removeBookFromWebsite(book))
                assertEquals(RemoteMutationUiResult.Failure("source-disabled"), flow.moveBookOnWebsite(book, "favorites", "特别收藏"))
                assertEquals(0, writes)
            } finally {
                release.complete(Unit)
                library.setSourceEnabled(sourceId, true)
                flow.close()
            }
        }
    }

    @Test
    fun acceptedRemoveAndMoveSettleTruthfullyAfterSourceAndPullOptOut() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        putCredential(sourceId)
        val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
        assertTrue(library.setRemoveWritebackEnabled(sourceId, policy.capabilitySetFingerprint, true))
        assertTrue(library.setMoveWritebackEnabled(sourceId, policy.capabilitySetFingerprint, true))
        for (operation in listOf(RemoteOperation.REMOVE, RemoteOperation.MOVE)) {
            val book = summary(sourceId, "accepted-${operation.name}", "Accepted mutation")
            val accepted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var writes = 0
            var pulls = 0
            suspend fun accept(remoteBookId: String, token: String) {
                directActionTokens.accept(sourceId, remoteBookId, token)
                writes++
                accepted.complete(Unit)
                release.await()
            }
            val flow = controller {
                FakeSession(
                    removeRemote = { id, token ->
                        accept(id, token)
                        RemoteLibraryRemoveResult(book.identity, RemoteLibraryRemoveOutcome.APPLIED)
                    },
                    moveRemote = { id, target, token ->
                        accept(id, token)
                        RemoteLibraryMoveResult(book.identity, target, RemoteLibraryMoveOutcome.APPLIED)
                    },
                    listRemote = { pulls++; error("Accepted outcome cannot initiate a full pull") },
                )
            }
            try {
                flow.open(packageInfo)
                flow.copyRemoteLibraryToLocal(packageInfo, listOf(book))
                val local = requireNotNull(library.book(book.identity))
                library.ensureRemoteMirrorBinding(sourceId, packageInfo.manifest.displayName, SOURCE_FLOW_TEST_TIME)
                library.upsertRemoteMirrorBook(local, "default", SOURCE_FLOW_TEST_TIME)
                val mutation = async {
                    if (operation == RemoteOperation.REMOVE) flow.removeBookFromWebsite(book)
                    else flow.moveBookOnWebsite(book, "favorites", "特别收藏")
                }
                withTimeout(5_000) { accepted.await() }
                library.setSourceEnabled(sourceId, false)
                library.setFavoritesPullEnabled(sourceId, false)
                flow.sourceOptionsChanged(sourceId, sourceEnabledChanged = true, favoritesPullChanged = true)
                release.complete(Unit)
                assertEquals(RemoteMutationUiResult.Confirmed, mutation.await())
                assertEquals(RemoteReconciliationState.CONFIRMED, library.bookReconciliation(sourceId, book.identity.remoteBookId)?.state)
                val projected = requireNotNull(flow.remoteMirrorSnapshot(packageInfo)).books.firstOrNull { it.book.identity == book.identity }
                if (operation == RemoteOperation.REMOVE) assertEquals(null, projected)
                else assertEquals("favorites", requireNotNull(projected).targetId)
                assertTrue(library.libraryEntry(book.identity)?.localMembership == true)
                assertEquals(RemoteLibrarySnapshotRefreshResult.Failure("source-disabled"), flow.refreshRemoteLibrarySnapshot(packageInfo))
                assertEquals(1, writes)
                assertEquals(0, pulls)
            } finally {
                release.complete(Unit)
                library.setSourceEnabled(sourceId, true)
                library.setFavoritesPullEnabled(sourceId, true)
                flow.close()
            }
        }
    }

    @Test
    fun pullOptOutDoesNotGrantOrBlockIndependentWritesAndWriteTargetReads() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val book = summary(sourceId, "pull-independent", "Independent website writes")
        putCredential(sourceId)
        var adds = 0
        var removes = 0
        var moves = 0
        var targets = 0
        var pulls = 0
        val flow = controller {
            FakeSession(
                addRemote = { id, token ->
                    directActionTokens.accept(sourceId, id, token)
                    adds++
                    org.tsuyomi.shared.sourcecontract.RemoteLibraryAddResult(book.identity, org.tsuyomi.shared.sourcecontract.RemoteLibraryAddOutcome.APPLIED)
                },
                removeRemote = { id, token ->
                    directActionTokens.accept(sourceId, id, token)
                    removes++
                    RemoteLibraryRemoveResult(book.identity, RemoteLibraryRemoveOutcome.APPLIED)
                },
                moveRemote = { id, target, token ->
                    directActionTokens.accept(sourceId, id, token)
                    moves++
                    RemoteLibraryMoveResult(book.identity, target, RemoteLibraryMoveOutcome.APPLIED)
                },
                targetsResult = {
                    targets++
                    RemoteLibraryTargetsResult(sourceId, listOf(RemoteTarget("default", "默认", null, "default")))
                },
                listRemote = { pulls++; error("Explicit pull remains disabled") },
            )
        }
        try {
            flow.open(packageInfo)
            flow.selectBook(book)
            library.setFavoritesPullEnabled(sourceId, false)
            flow.sourceOptionsChanged(sourceId, sourceEnabledChanged = false, favoritesPullChanged = true)
            val initial = requireNotNull(library.sourceRemotePolicy(sourceId))
            assertFalse(initial.addWritebackEnabled || initial.removeWritebackEnabled || initial.moveWritebackEnabled)
            assertTrue(flow.listRemoteTargets() is RemoteTargetReadResult.Success)
            assertEquals(RemoteAddUiResult.Failure("remote-add-not-authorized"), flow.addSelectedBookToWebsite())
            assertEquals(RemoteMutationUiResult.Failure("remote-remove-not-authorized"), flow.removeBookFromWebsite(book))
            assertEquals(RemoteMutationUiResult.Failure("remote-move-not-authorized"), flow.moveBookOnWebsite(book, "favorites", "特别收藏"))
            assertTrue(library.setAddWritebackEnabled(sourceId, initial.capabilitySetFingerprint, true))
            assertEquals(RemoteAddUiResult.Confirmed, flow.addSelectedBookToWebsite())
            assertFalse(requireNotNull(library.sourceRemotePolicy(sourceId)).removeWritebackEnabled)
            assertFalse(requireNotNull(library.sourceRemotePolicy(sourceId)).moveWritebackEnabled)
            assertTrue(library.setMoveWritebackEnabled(sourceId, initial.capabilitySetFingerprint, true))
            assertEquals(RemoteMutationUiResult.Confirmed, flow.moveBookOnWebsite(book, "favorites", "特别收藏"))
            assertTrue(library.setRemoveWritebackEnabled(sourceId, initial.capabilitySetFingerprint, true))
            assertEquals(RemoteMutationUiResult.Confirmed, flow.removeBookFromWebsite(book))
            assertEquals(RemoteLibrarySnapshotRefreshResult.Failure("favorites-pull-disabled"), flow.refreshRemoteLibrarySnapshot(packageInfo))
            assertEquals(listOf(1, 1, 1, 1, 0), listOf(adds, removes, moves, targets, pulls))
            assertTrue(library.libraryEntry(book.identity)?.localMembership == true)
        } finally { flow.close() }
    }

    @Test
    fun legacySessionCannotRetryOrAcknowledgeCapturedNativeMutation() = runBlocking {
        val packageInfo = installFixture()
        val book = summary(packageInfo.manifest.sourceId.value, "native-retired", "Captured native operation")
        val calls = AtomicInteger()
        val flow = controller {
            FakeSession(removeRemote = { _, _ ->
                calls.incrementAndGet()
                RemoteLibraryRemoveResult(book.identity, RemoteLibraryRemoveOutcome.APPLIED)
            })
        }
        try {
            flow.open(packageInfo)
            val id = library.beginRemoteMutation(org.tsuyomi.core.database.RemoteMutationRequest(
                book = org.tsuyomi.shared.librarydomain.LibraryBook(book.identity, book.title, java.time.Instant.EPOCH, java.time.Instant.EPOCH),
                operation = "REMOVE", packageDigest = "captured-native-package", packageVersion = "1", capabilitySetFingerprint = "captured-native-grant",
                registryGeneration = 4, startedAt = java.time.Instant.EPOCH, pinLocalBook = false,
                credentialAuthority = "a".repeat(64), credentialStorageRevision = "captured-native-revision", writeIdentityMode = "credential-bound", capturedOwnerGeneration = 4,
            ))
            assertTrue(library.transitionRemoteMutation(id, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, java.time.Instant.EPOCH))
            assertTrue(library.transitionRemoteMutation(id, RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.UNRESOLVED, java.time.Instant.EPOCH))
            flow.prepareBook(book)
            assertTrue(flow.remoteLibrary.selectedBookReconciliationReadOnly)
            assertEquals(RemoteMutationUiResult.Unresolved, flow.retryRemoteMutation(book, options = null))
            assertFalse(flow.acknowledgeUnresolved(book.identity))
            assertEquals(0, calls.get())
            assertEquals(RemoteReconciliationState.UNRESOLVED, library.bookReconciliation(book.identity.sourceId, book.identity.remoteBookId)?.state)
        } finally { flow.close() }
    }

    @Test
    fun legacyWritebackAuthorizationCannotEnableSameSourceModernReplacement() = runBlocking {
        val readReached = CompletableDeferred<Unit>()
        val releaseRead = CountDownLatch(1)
        val armed = AtomicBoolean()
        val legacy = installUnsignedLegacyFixture()
        val sourceId = legacy.manifest.sourceId.value
        val installer = SourceInstallController(context, library)
        val archive = replacementArchive(legacy, modern = true)
        val flow = controller { FakeSession() }
        val continuationExecutor = Executors.newSingleThreadExecutor()
        val continuationDispatcher = continuationExecutor.asCoroutineDispatcher()
        try {
            flow.open(legacy)
            queryObserver = { sql ->
                if (sql.startsWith("SELECT", ignoreCase = true) &&
                    sql.contains("FROM source_remote_policy", ignoreCase = true) &&
                    armed.compareAndSet(true, false)
                ) readReached.complete(Unit)
            }
            armed.set(true)
            // Hold only the authorization continuation, never Room's query thread or connection.
            val continuationGate = continuationExecutor.submit<Boolean> { releaseRead.await(10, TimeUnit.SECONDS) }
            val staleAuthorization = async(continuationDispatcher, start = CoroutineStart.UNDISPATCHED) {
                flow.authorizeWriteback(sourceId, "remove", true)
            }
            withTimeout(5_000) { readReached.await() }
            assertFalse("The admitted policy lookup must still be suspended before replacement", staleAuthorization.isCompleted)
            installer.prepare(Uri.fromFile(archive), context.contentResolver)
            val approval = requirePackageApproval(installer, "Modern replacement must reach real package admission")
            installer.approve(allowDowngrade = false, allowUnsignedRisk = true, allowUnsignedIdentityTransition = true,
                expectedPackageSha256 = approval.packageSha256)
            assertTrue("Modern replacement must be activated", installer.state is BrowseUiState.Installed)
            val modern = requireNotNull(installer.activePackage)
            assertEquals(legacy.manifest.sourceId, modern.manifest.sourceId)
            assertEquals(legacy.publisherIdentity, modern.publisherIdentity)
            assertNotNull(modern.sourcePolicy?.home)
            assertFalse(modern.manifest.capabilities.remoteLibrary.read)
            assertTrue(modern.manifest.capabilities.remoteLibrary.writeOperations.isEmpty())
            flow.open(modern)
            releaseRead.countDown()
            assertTrue("Replacement must precede authorization continuation", continuationGate.get(5, TimeUnit.SECONDS))
            assertFalse("An admitted legacy action cannot authorize its replacement", withTimeout(5_000) { staleAuthorization.await() })
            val replacementPolicy = requireNotNull(library.sourceRemotePolicy(sourceId))
            assertEquals(modern.effectiveGrantFingerprint, replacementPolicy.capabilitySetFingerprint)
            assertFalse(replacementPolicy.addWritebackEnabled)
            assertFalse(replacementPolicy.removeWritebackEnabled)
            assertFalse(replacementPolicy.moveWritebackEnabled)
            assertFalse(flow.authorizeWriteback(sourceId, "add", true))
            assertFalse(flow.authorizeWriteback(sourceId, "remove", true))
        } finally {
            armed.set(false)
            releaseRead.countDown()
            queryObserver = null
            continuationDispatcher.close()
            flow.close()
            archive.delete()
        }
    }

    private suspend fun installUnsignedLegacyFixture(): VerifiedHxpPackage {
        val signed = installFixture()
        val archive = replacementArchive(signed, modern = false)
        try {
            // Complete the required publisher transition before capturing authorization; replacement itself stays atomic.
            assertTrue(fixtureInstaller.uninstall(signed.manifest.sourceId.value, fixtureInstaller.managementRevision))
            fixtureInstaller.prepare(Uri.fromFile(archive), context.contentResolver)
            val approval = requirePackageApproval(fixtureInstaller, "Unsigned legacy baseline must reach package admission")
            assertTrue(approval.requiresUnsignedIdentityTransition)
            fixtureInstaller.approve(allowDowngrade = false, allowUnsignedRisk = true, allowUnsignedIdentityTransition = true,
                expectedPackageSha256 = approval.packageSha256)
            assertTrue("Unsigned legacy baseline must be activated", fixtureInstaller.state is BrowseUiState.Installed)
            return requireNotNull(fixtureInstaller.activePackage).also { legacy ->
                assertEquals(null, legacy.sourcePolicy)
                assertTrue(legacy.manifest.capabilities.remoteLibrary.writeOperations.contains("remove"))
            }
        } finally {
            archive.delete()
        }
    }

    private fun requirePackageApproval(installer: SourceInstallController, message: String): BrowseUiState.Approval {
        val state = installer.state
        val failure = (state as? BrowseUiState.Failure)?.reason?.name ?: "NONE"
        assertTrue("$message (state=${state.javaClass.simpleName}, failure=$failure)", state is BrowseUiState.Approval)
        return state as BrowseUiState.Approval
    }

    private fun replacementArchive(legacy: VerifiedHxpPackage, modern: Boolean): File {
        val manifest = ZipInputStream(context.assets.open("wenku8-fixture.hxp")).use { zip ->
            var value: JSONObject? = null
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == "manifest.json") value = JSONObject(zip.readBytes().toString(Charsets.UTF_8))
            }
            requireNotNull(value)
        }
        val contents = linkedMapOf(legacy.manifest.entry to legacy.readVerifiedEntryModule())
        if (modern) {
            val policy = JSONObject().put("schemaVersion", 1).put("sourceId", legacy.manifest.sourceId.value)
            policy.put("home", JSONObject().put("version", 2))
            listOf("account", "history", "favorites", "forum").forEach { policy.put(it, JSONObject.NULL) }
            contents["assets/source-policy-v1.json"] = policy.toString().toByteArray(Charsets.UTF_8)
            manifest.getJSONObject("capabilities")
                .put("home", JSONObject().put("enabled", true))
                .put("remoteLibrary", JSONObject().put("read", false).put("writeOperations", org.json.JSONArray()))
        }
        manifest.put("manifestVersion", 2).put("version", if (modern) "9.0.0" else "8.0.0")
            .put("signing", JSONObject().put("algorithm", "none"))
        manifest.getJSONObject("hostApi").put("minInclusive", "1.4.0")
        fun digest(bytes: ByteArray): String = java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val files = JSONObject().apply { contents.forEach { (path, bytes) -> put(path, digest(bytes)) } }
        manifest.put("integrity", JSONObject().put("algorithm", "sha256").put("files", files)
            .put("contentDigest", digest(JsonCanonicalizer(files.toString()).encodedUTF8)))
        contents["manifest.json"] = manifest.toString().toByteArray(Charsets.UTF_8)
        return File(context.cacheDir, if (modern) "modern-writeback-replacement-test.hxp" else "legacy-unsigned-writeback-test.hxp").also { archive ->
            ZipOutputStream(archive.outputStream()).use { zip ->
                contents.forEach { (path, bytes) ->
                    zip.putNextEntry(ZipEntry(path).apply { time = 0 })
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
        }
    }

    @Test
    fun cancellationDuringPostBeginRemoveAvailabilityLookupCancelsAndUnblocksExplicitRemove() = runBlocking {
        assertPostBeginMutationCancellation(RemoteOperation.REMOVE, "source_availability")
    }

    @Test
    fun cancellationDuringPostBeginRemovePolicyLookupCancelsAndUnblocksExplicitRemove() = runBlocking {
        assertPostBeginMutationCancellation(RemoteOperation.REMOVE, "source_remote_policy")
    }

    @Test
    fun cancellationDuringPostBeginMoveAvailabilityLookupCancelsAndUnblocksExplicitMove() = runBlocking {
        assertPostBeginMutationCancellation(RemoteOperation.MOVE, "source_availability")
    }

    @Test
    fun cancellationDuringPostBeginMovePolicyLookupCancelsAndUnblocksExplicitMove() = runBlocking {
        assertPostBeginMutationCancellation(RemoteOperation.MOVE, "source_remote_policy")
    }

    private suspend fun assertPostBeginMutationCancellation(operation: RemoteOperation, table: String) =
        kotlinx.coroutines.coroutineScope {
            val packageInfo = installFixture()
            val sourceId = packageInfo.manifest.sourceId.value
            val book = summary(sourceId, "post-begin-mutation", "取消后显式操作")
            putCredential(sourceId)
            val calls = AtomicInteger()
            val flow = controller {
                FakeSession(
                    removeRemote = { remoteBookId, token ->
                        calls.incrementAndGet()
                        directActionTokens.accept(sourceId, remoteBookId, token)
                        RemoteLibraryRemoveResult(book.identity, RemoteLibraryRemoveOutcome.APPLIED)
                    },
                    moveRemote = { remoteBookId, targetId, token ->
                        calls.incrementAndGet()
                        directActionTokens.accept(sourceId, remoteBookId, token)
                        RemoteLibraryMoveResult(book.identity, targetId, RemoteLibraryMoveOutcome.APPLIED)
                    },
                )
            }
            suspend fun mutate(at: java.time.Instant): RemoteMutationUiResult = when (operation) {
                RemoteOperation.REMOVE -> flow.removeSelectedBookFromWebsite(at)
                RemoteOperation.MOVE -> flow.moveSelectedBookOnWebsite("favorites", "特别收藏", at)
                else -> error("Unsupported regression operation")
            }
            try {
                val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
                assertTrue(library.setRemoveWritebackEnabled(sourceId, policy.capabilitySetFingerprint, true))
                assertTrue(library.setMoveWritebackEnabled(sourceId, policy.capabilitySetFingerprint, true))
                flow.open(packageInfo)
                flow.selectBook(book)
                val mutation = async(start = CoroutineStart.LAZY) { mutate(SOURCE_FLOW_TEST_TIME) }
                val cancelledAtLookup = cancelAtPostBeginLookup(table, mutation)
                mutation.start()
                withTimeout(5_000) { mutation.join() }

                assertTrue("The post-begin lookup must be reached", cancelledAtLookup.get())
                assertTrue(mutation.isCancelled)
                assertEquals(0, calls.get())
                val record = requireNotNull(library.bookReconciliation(sourceId, book.identity.remoteBookId))
                assertEquals(operation.name.lowercase(), record.operation)
                assertEquals(RemoteReconciliationState.CANCELLED, record.state)
                assertEquals("CANCELLED", reconciliationState(record.id))
                assertTrue(library.unresolvedReconciliationsForSource(sourceId).isEmpty())
                assertEquals(RemoteMutationUiResult.Confirmed, mutate(SOURCE_FLOW_TEST_TIME.plusSeconds(1)))
                assertEquals(1, calls.get())
                assertEquals(
                    RemoteReconciliationState.CONFIRMED,
                    library.bookReconciliation(sourceId, book.identity.remoteBookId)?.state,
                )
            } finally {
                flow.close()
            }
        }


    @Test
    fun removeBookFromWebsiteConfirmsReconciliationAndRetainsLocalData() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val book = summary(sourceId, "4001", "删除测试")
        putCredential(sourceId)
        val session = FakeSession(
            removeRemote = { remoteBookId, token ->
                directActionTokens.accept(sourceId, remoteBookId, token)
                RemoteLibraryRemoveResult(book.identity, RemoteLibraryRemoveOutcome.APPLIED)
            },
        )
        val controller = controller { session }
        try {
            val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
            assertTrue(library.setRemoveWritebackEnabled(sourceId, policy.capabilitySetFingerprint, true))
            controller.open(packageInfo)
            controller.selectBook(book)
            // Add book to local library first
            controller.addSelectedBook((controller.detailState as? SourceBookState.Content)?.value, SOURCE_FLOW_TEST_TIME)
            assertTrue(library.libraryEntries().any { it.book.identity == book.identity })

            // Remove from remote website
            val result = controller.removeSelectedBookFromWebsite(SOURCE_FLOW_TEST_TIME)
            assertEquals(RemoteMutationUiResult.Confirmed, result)

            // Verify local entry still exists (D15: remote remove never deletes local data)
            val entry = requireNotNull(library.libraryEntries().firstOrNull { it.book.identity == book.identity })
            assertEquals(RemoteReconciliationState.CONFIRMED, entry.reconciliation)
            val record = requireNotNull(library.bookReconciliation(sourceId, book.identity.remoteBookId))
            assertEquals("remove", record.operation)
            assertEquals(RemoteReconciliationState.CONFIRMED, record.state)
        } finally {
            controller.close()
        }
    }

    @Test
    fun moveBookOnWebsiteConfirmsReconciliationWithTargetBinding() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val book = summary(sourceId, "4002", "移动测试")
        putCredential(sourceId)
        val session = FakeSession(
            moveRemote = { remoteBookId, targetId, token ->
                directActionTokens.accept(sourceId, remoteBookId, token)
                assertEquals("favorites", targetId)
                RemoteLibraryMoveResult(book.identity, targetId, RemoteLibraryMoveOutcome.APPLIED)
            },
        )
        val controller = controller { session }
        try {
            val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
            assertTrue(library.setMoveWritebackEnabled(sourceId, policy.capabilitySetFingerprint, true))
            controller.open(packageInfo)
            controller.selectBook(book)
            controller.addSelectedBook((controller.detailState as? SourceBookState.Content)?.value, SOURCE_FLOW_TEST_TIME)

            val result = controller.moveSelectedBookOnWebsite("favorites", "特别收藏", SOURCE_FLOW_TEST_TIME)
            assertEquals(RemoteMutationUiResult.Confirmed, result)

            val record = requireNotNull(library.bookReconciliation(sourceId, book.identity.remoteBookId))
            assertEquals("move", record.operation)
            assertEquals("favorites", record.targetId)
            assertEquals("特别收藏", record.targetName)
            assertEquals(RemoteReconciliationState.CONFIRMED, record.state)
        } finally {
            controller.close()
        }
    }

    @Test
    fun jitAuthorizationEnablesWritebackOnDemand() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val book = summary(sourceId, "4003", "JIT授权测试")
        putCredential(sourceId)
        val session = FakeSession(
            removeRemote = { remoteBookId, token ->
                directActionTokens.accept(sourceId, remoteBookId, token)
                RemoteLibraryRemoveResult(book.identity, RemoteLibraryRemoveOutcome.APPLIED)
            },
        )
        val controller = controller { session }
        try {
            controller.open(packageInfo)
            controller.selectBook(book)

            // Initially removeWritebackEnabled is false -> mutation fails with not-authorized
            val unauthorizedResult = controller.removeSelectedBookFromWebsite(SOURCE_FLOW_TEST_TIME)
            assertEquals(RemoteMutationUiResult.Failure("remote-remove-not-authorized"), unauthorizedResult)

            // JIT grant: user authorizes remove writeback
            assertTrue(controller.authorizeWriteback(sourceId, "remove", true))

            // Mutation now succeeds
            val authorizedResult = controller.removeSelectedBookFromWebsite(SOURCE_FLOW_TEST_TIME)
            assertEquals(RemoteMutationUiResult.Confirmed, authorizedResult)
        } finally {
            controller.close()
        }
    }

    @Test
    fun unresolvedStateBlocksMutationsAndAcknowledgeUnlocks() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val book = summary(sourceId, "4004", "锁定测试")
        putCredential(sourceId)
        val accepted = CompletableDeferred<Unit>()
        val releaseResponse = CompletableDeferred<Unit>()
        var removeCalls = 0
        val session = FakeSession(
            removeRemote = { remoteBookId, token ->
                removeCalls++
                if (removeCalls > 1) error("retry failed before token acceptance")
                directActionTokens.accept(sourceId, remoteBookId, token)
                accepted.complete(Unit)
                releaseResponse.await()
                RemoteLibraryRemoveResult(book.identity, RemoteLibraryRemoveOutcome.APPLIED)
            },
        )
        val controller = controller { session }
        try {
            val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
            assertTrue(library.setRemoveWritebackEnabled(sourceId, policy.capabilitySetFingerprint, true))
            assertTrue(library.setMoveWritebackEnabled(sourceId, policy.capabilitySetFingerprint, true))
            controller.open(packageInfo)
            controller.selectBook(book)

            // Trigger a remote-only remove and force lease change to produce UNRESOLVED state
            val removeJob = async { controller.removeSelectedBookFromWebsite(SOURCE_FLOW_TEST_TIME) }
            withTimeout(5_000) { accepted.await() }
            val availability = requireNotNull(library.sourceAvailability(sourceId))
            library.setSourceAvailability(sourceId, availability.verifiedVersion, false, availability.generation + 1)
            releaseResponse.complete(Unit)

            assertEquals(RemoteMutationUiResult.Unresolved, removeJob.await())
            assertEquals(RemoteReconciliationState.UNRESOLVED, controller.remoteLibrary.selectedBookReconciliation)
            assertEquals("remove", controller.remoteLibrary.selectedBookReconciliationOperation)

            // Restore source availability for subsequent operations
            library.setSourceAvailability(sourceId, availability.verifiedVersion, true, availability.generation + 2)
            controller.open(packageInfo)
            controller.selectBook(book)

            val beforeMoveRetry = requireNotNull(library.bookReconciliation(sourceId, book.identity.remoteBookId))
            val moveOnlyResult = controller.retryRemoteMutation(
                book,
                SOURCE_FLOW_TEST_TIME.plusSeconds(1),
                expectedOperation = RemoteOperation.MOVE,
                options = null,
            )
            assertEquals("MOVE-only retry must not dispatch the replacement REMOVE", 1, removeCalls)
            assertEquals(beforeMoveRetry, library.bookReconciliation(sourceId, book.identity.remoteBookId))
            assertEquals(RemoteMutationUiResult.Failure("reconciliation-operation-changed"), moveOnlyResult)

            assertEquals(
                RemoteMutationUiResult.Unresolved,
                controller.retryRemoteMutation(book, SOURCE_FLOW_TEST_TIME.plusSeconds(1), options = null),
            )
            assertEquals(RemoteReconciliationState.UNRESOLVED, controller.remoteLibrary.selectedBookReconciliation)
            assertEquals(2, removeCalls)

            // A remote-only unresolved record must block every later mutation (D17)
            val blockedResult = controller.moveSelectedBookOnWebsite("favorites", "特别收藏", SOURCE_FLOW_TEST_TIME)
            assertEquals(RemoteMutationUiResult.Failure("remote-mutation-blocked-unresolved"), blockedResult)

            // Acknowledge unresolved -> unlocks the book
            assertTrue(controller.acknowledgeUnresolved(book.identity))
            assertEquals(RemoteReconciliationState.CANCELLED, controller.remoteLibrary.selectedBookReconciliation)
            assertTrue(library.unresolvedReconciliationsForSource(sourceId).isEmpty())

            // Now mutations are unblocked
            val unblockedSession = FakeSession(
                moveRemote = { remoteBookId, targetId, token ->
                    directActionTokens.accept(sourceId, remoteBookId, token)
                    RemoteLibraryMoveResult(book.identity, targetId, RemoteLibraryMoveOutcome.APPLIED)
                },
            )
            val secondController = controller { unblockedSession }
            try {
                secondController.open(packageInfo)
                secondController.selectBook(book)
                val movedResult = secondController.moveSelectedBookOnWebsite("favorites", "特别收藏", SOURCE_FLOW_TEST_TIME)
                assertEquals(RemoteMutationUiResult.Confirmed, movedResult)
            } finally {
                secondController.close()
            }
        } finally {
            releaseResponse.complete(Unit)
            controller.close()
        }
    }

    @Test
    fun addAndMoveAuthorizationReceiptsRemainOperationSpecificAcrossControllers() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        putCredential(sourceId)
        val first = controller { FakeSession() }
        try {
            first.open(packageInfo)
            assertFalse(first.writebackAuthorized(sourceId, "add"))
            assertFalse(first.writebackAuthorized(sourceId, "move"))
            assertTrue(first.authorizeWriteback(sourceId, "add", true))
            assertTrue(first.writebackAuthorized(sourceId, "add"))
            assertFalse(first.writebackAuthorized(sourceId, "move"))
            assertTrue(first.authorizeWriteback(sourceId, "move", true))
        } finally {
            first.close()
        }

        val restored = controller { FakeSession() }
        try {
            restored.open(packageInfo)
            assertTrue(restored.writebackAuthorized(sourceId, "add"))
            assertTrue(restored.writebackAuthorized(sourceId, "move"))
            assertTrue(restored.authorizeWriteback(sourceId, "add", false))
            assertFalse(restored.writebackAuthorized(sourceId, "add"))
            assertTrue(restored.writebackAuthorized(sourceId, "move"))
        } finally {
            restored.close()
        }
    }

    @Test
    fun listRemoteTargetsReturnsTypedHierarchy() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val targetsList = listOf(
            RemoteTarget("default", "默认书架", null, "folder"),
            RemoteTarget("favorites", "特别收藏", null, "folder"),
            RemoteTarget("finished", "已读完", null, "folder"),
        )
        val session = FakeSession(
            targetsResult = { RemoteLibraryTargetsResult(sourceId, targetsList) },
        )
        val controller = controller { session }
        try {
            controller.open(packageInfo)
            val result = controller.listRemoteTargets()
            assertTrue(result is RemoteTargetReadResult.Success)
            val targets = (result as RemoteTargetReadResult.Success).targets
            assertEquals(3, targets.size)
            assertEquals("default", targets[0].targetId)
            assertEquals("特别收藏", targets[1].displayName)
        } finally {
            controller.close()
        }
    }
}
