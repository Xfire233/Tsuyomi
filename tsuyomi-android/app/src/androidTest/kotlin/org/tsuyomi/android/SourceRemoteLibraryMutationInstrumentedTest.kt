/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.net.Uri
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.tsuyomi.core.database.RemoteMirrorReplaceRequest
import org.tsuyomi.feature.browse.BrowseSessionChoice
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
import org.tsuyomi.shared.librarydomain.RemoteMirrorBookSnapshot
import org.tsuyomi.shared.librarydomain.RemoteReconciliationState
import org.tsuyomi.shared.sourcecontract.RemoteLibraryAddOutcome
import org.tsuyomi.shared.sourcecontract.RemoteLibraryAddResult
import org.tsuyomi.shared.sourcecontract.RemoteLibraryMoveOutcome
import org.tsuyomi.shared.sourcecontract.RemoteLibraryMoveResult
import org.tsuyomi.shared.sourcecontract.RemoteLibraryPage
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
        
        
        
        for (action in listOf("add", "remove", "move", "targeted-add", "refresh")) {
            val holder = summary(sourceId, "holder-$action", "Already accepted holder")
            val queuedBook = summary(sourceId, "queued-$action", "Retired queued intent")
            val accepted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val capturedEpoch = CompletableDeferred<Future<Boolean>>()
            val releaseCapture = CountDownLatch(1)
            val policyReads = AtomicInteger()
            val continuationExecutor = Executors.newSingleThreadExecutor()
            val continuationDispatcher = continuationExecutor.asCoroutineDispatcher()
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
                    if (sql.startsWith("SELECT", ignoreCase = true) &&
                        sql.contains("FROM source_remote_policy", ignoreCase = true) &&
                        policyReads.incrementAndGet() == 2
                    ) {
                        // Capture already built the lease from read #1; park on leaseStillValid's
                        // policy read (#2) so the off/on toggle settles before remoteAdmissionFailure
                        // inspects sourceEnabled on read #3. No sleeps or transport callback.
                        capturedEpoch.complete(continuationExecutor.parkPolicyLookupCaller(releaseCapture))
                    }
                }
                val queued = async(continuationDispatcher) {
                    when (action) {
                        "add" -> flow.remoteLibrary.addBookToWebsite(queuedBook)
                        "remove" -> flow.removeBookFromWebsite(queuedBook)
                        "move" -> flow.moveBookOnWebsite(queuedBook, "favorites", "特别收藏")
                        "targeted-add" -> flow.addBookToWebsiteTarget(queuedBook, "favorites", "特别收藏", "default")
                        "refresh" -> flow.refreshRemoteLibrarySnapshot(packageInfo)
                        else -> error("Unsupported queued action")
                    }
                }
                val continuationGate = withTimeout(5_000) { capturedEpoch.await() }
                assertFalse(queued.isCompleted)
                library.setSourceEnabled(sourceId, false)
                library.setSourceEnabled(sourceId, true)
                flow.sourceOptionsChanged(sourceId, sourceEnabledChanged = true, favoritesPullChanged = false)
                releaseCapture.countDown()
                assertTrue("Source option change must precede recheck ($action)", continuationGate.get(5, TimeUnit.SECONDS))
                release.complete(Unit)
                assertEquals(RemoteAddUiResult.Unresolved, withTimeout(5_000) { inFlight.await() })
                val expected = when (action) {
                    "add" -> RemoteAddUiResult.Failure("source-changed")
                    "targeted-add" -> RemoteTargetedAddResult.Failure("source-changed")
                    "refresh" -> RemoteLibrarySnapshotRefreshResult.Failure("source-changed")
                    else -> RemoteMutationUiResult.Failure("source-changed")
                }
                assertEquals(expected, withTimeout(5_000) { queued.await() })
                assertEquals(1, writes)
                assertEquals(0, reads)
                assertEquals(RemoteReconciliationState.UNRESOLVED, library.bookReconciliation(sourceId, holder.identity.remoteBookId, SourceGatewayFactory.durableOwner(context, packageInfo))?.state)
                assertEquals(null, library.bookReconciliation(sourceId, queuedBook.identity.remoteBookId, SourceGatewayFactory.durableOwner(context, packageInfo)))
            } finally {
                queryObserver = null
                releaseCapture.countDown()
                release.complete(Unit)
                continuationDispatcher.close()
                flow.close()
            }
        }
    }

    @Test
    fun sourceOptionChangesInsideAcceptanceCallbackPreventPhysicalWrites() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        putCredential(sourceId)
        val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
        for (operation in listOf(RemoteOperation.ADD, RemoteOperation.REMOVE, RemoteOperation.MOVE)) {
            for (change in listOf("disable", "off-on")) {
                val book = summary(sourceId, "atomic-${operation.name}-$change", "Atomic physical admission")
                val callbackSuspended = CompletableDeferred<Future<Boolean>>()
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
                            callbackSuspended.complete(continuationExecutor.parkPolicyLookupCaller(release))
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
                    val continuationGate = withTimeout(5_000) { callbackSuspended.await() }
                    assertFalse(mutation.isCompleted)
                    library.setSourceEnabled(sourceId, false)
                    if (change == "off-on") library.setSourceEnabled(sourceId, true)
                    flow.sourceOptionsChanged(sourceId, sourceEnabledChanged = true, favoritesPullChanged = false)
                    release.countDown()
                    assertTrue("Source option change must precede acceptance ($operation/$change)", continuationGate.get(5, TimeUnit.SECONDS))
                    val expected = if (operation == RemoteOperation.ADD) RemoteAddUiResult.Cancelled else RemoteMutationUiResult.Cancelled
                    assertEquals(expected, withTimeout(5_000) { mutation.await() })
                    assertEquals(0, writes)
                    assertEquals(RemoteReconciliationState.CANCELLED, library.bookReconciliation(sourceId, book.identity.remoteBookId, SourceGatewayFactory.durableOwner(context, packageInfo))?.state)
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
                assertEquals(RemoteReconciliationState.CANCELLED, library.bookReconciliation(sourceId, book.identity.remoteBookId, SourceGatewayFactory.durableOwner(context, packageInfo))?.state)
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
                val local = org.tsuyomi.shared.librarydomain.LibraryBook(book.identity, book.title, SOURCE_FLOW_TEST_TIME, SOURCE_FLOW_TEST_TIME)
                library.addToLibrary(local)
                library.saveRemoteMirrorSnapshot(RemoteMirrorReplaceRequest(
                    sourceId, packageInfo.manifest.displayName, listOf(RemoteMirrorBookSnapshot(local, "default")),
                    emptyList(), SOURCE_FLOW_TEST_TIME, durableOwner = SourceGatewayFactory.durableOwner(context, packageInfo),
                ))
                val mutation = async {
                    if (operation == RemoteOperation.REMOVE) flow.removeBookFromWebsite(book)
                    else flow.moveBookOnWebsite(book, "favorites", "特别收藏")
                }
                withTimeout(5_000) { accepted.await() }
                library.setSourceEnabled(sourceId, false)
                library.setFavoritesPullEnabled(sourceId, false)
                flow.sourceOptionsChanged(sourceId, sourceEnabledChanged = true, favoritesPullChanged = true)
                release.complete(Unit)
                assertEquals(RemoteMutationUiResult.Unresolved, mutation.await())
                assertEquals(RemoteReconciliationState.UNRESOLVED, library.bookReconciliation(sourceId, book.identity.remoteBookId, SourceGatewayFactory.durableOwner(context, packageInfo))?.state)
                val projected = requireNotNull(flow.remoteMirrorSnapshot(packageInfo)).books.firstOrNull { it.book.identity == book.identity }
                assertEquals("default", requireNotNull(projected).targetId)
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
            assertFalse(initial.favoritesPullEnabled)
            assertTrue(flow.listRemoteTargets() is RemoteTargetReadResult.Success)
            assertEquals(RemoteAddUiResult.Unresolved, flow.addSelectedBookToWebsite())
            assertEquals(RemoteMutationUiResult.Failure("remote-mutation-blocked-unresolved"), flow.moveBookOnWebsite(book, "favorites", "特别收藏"))
            assertEquals(RemoteMutationUiResult.Failure("remote-mutation-blocked-unresolved"), flow.removeBookFromWebsite(book))
            assertEquals(RemoteLibrarySnapshotRefreshResult.Failure("favorites-pull-disabled"), flow.refreshRemoteLibrarySnapshot(packageInfo))
            assertEquals(listOf(1, 0, 0, 1, 0), listOf(adds, removes, moves, targets, pulls))
            assertFalse(library.libraryEntry(book.identity)?.localMembership == true)
        } finally { flow.close() }
    }

    @Test
    fun libraryMarkersUseOnlyTheCurrentActor() = runBlocking {
        val installed = installFixture()
        val source = installed.manifest.sourceId.value
        val identity = org.tsuyomi.shared.model.BookIdentity.Remote(source, "scoped-library-marker")
        val book = org.tsuyomi.shared.librarydomain.LibraryBook(identity, "Scoped marker", java.time.Instant.EPOCH, java.time.Instant.EPOCH)
        library.addToLibrary(book)
        suspend fun unresolved(owner: String) {
            val id = library.beginRemoteMutation(org.tsuyomi.core.database.RemoteMutationRequest(book,
                packageDigest = installed.packageSha256, packageVersion = installed.manifest.version.original,
                capabilitySetFingerprint = "grant", registryGeneration = 1, startedAt = java.time.Instant.EPOCH, durableOwner = owner))
            assertTrue(library.transitionRemoteMutation(id, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, java.time.Instant.EPOCH))
            assertTrue(library.transitionRemoteMutation(id, RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.UNRESOLVED, java.time.Instant.EPOCH))
        }
        unresolved("publisher/account-a")
        val second = library.beginRemoteMutation(org.tsuyomi.core.database.RemoteMutationRequest(book,
            packageDigest = installed.packageSha256, packageVersion = installed.manifest.version.original,
            capabilitySetFingerprint = "grant", registryGeneration = 1, startedAt = java.time.Instant.EPOCH, durableOwner = "publisher/account-b"))
        assertTrue(second.isNotBlank())
        val projection = LibraryFlowController(library, (context.applicationContext as TsuyomiApplication).libraryPreferencesRepository)
        var owner: String? = "publisher/account-a"
        projection.configureSourceReconciliationOwners { owner }
        projection.reload("failed")
        assertEquals(RemoteReconciliationState.UNRESOLVED, projection.state.entries.single { it.book.identity == identity }.reconciliation)
        owner = "publisher/account-b"
        projection.reload("failed")
        assertEquals(RemoteReconciliationState.PENDING_USER_ACTION, projection.state.entries.single { it.book.identity == identity }.reconciliation)
        owner = null
        projection.reload("failed")
        assertEquals(null, projection.state.entries.single { it.book.identity == identity }.reconciliation)
        assertEquals(RemoteReconciliationState.UNRESOLVED, library.bookReconciliation(source, identity.remoteBookId, "publisher/account-a")?.state)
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
            val retiredOwner = "fixture-retired-native-owner"
            flow.open(packageInfo)
            val id = library.beginRemoteMutation(org.tsuyomi.core.database.RemoteMutationRequest(
                book = org.tsuyomi.shared.librarydomain.LibraryBook(book.identity, book.title, java.time.Instant.EPOCH, java.time.Instant.EPOCH),
                operation = "REMOVE", packageDigest = "captured-native-package", packageVersion = "1", capabilitySetFingerprint = "captured-native-grant",
                registryGeneration = 4, startedAt = java.time.Instant.EPOCH, pinLocalBook = false,
                credentialAuthority = "a".repeat(64), credentialStorageRevision = "captured-native-revision", writeIdentityMode = "credential-bound", capturedOwnerGeneration = 4,
                durableOwner = retiredOwner,
            ))
            assertTrue(library.transitionRemoteMutation(id, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, java.time.Instant.EPOCH))
            assertTrue(library.transitionRemoteMutation(id, RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.UNRESOLVED, java.time.Instant.EPOCH))
            flow.prepareBook(book)
            assertFalse(flow.remoteLibrary.selectedBookReconciliationReadOnly)
            assertEquals(RemoteMutationUiResult.Failure("no-reconciliation-record"), flow.retryRemoteMutation(book, options = null))
            assertFalse(flow.acknowledgeUnresolved(book.identity))
            assertEquals(0, calls.get())
            assertEquals(RemoteReconciliationState.UNRESOLVED,
                library.bookReconciliation(book.identity.sourceId, book.identity.remoteBookId, retiredOwner)?.state)
        } finally { flow.close() }
    }

    @Test
    fun capturedLegacyMutationCannotExecuteAgainstSameSourceModernReplacement() = runBlocking {
        val readReached = CompletableDeferred<Future<Boolean>>()
        val releaseRead = CountDownLatch(1)
        val armed = AtomicBoolean(true)
        val legacy = installUnsignedLegacyFixture()
        val sourceId = legacy.manifest.sourceId.value
        val credentials = (context.applicationContext as TsuyomiApplication).sourceCredentials
        val legacyBinding = SourceGatewayFactory.handoverBinding(legacy)
        val handoverGen = requireNotNull(credentials.beginHandover(legacyBinding, credentials.handoverState(sourceId).generation))
        assertTrue(org.tsuyomi.core.security.VerifiedBrowserSessionStore(credentials).completeHandover(
            legacyBinding,
            handoverGen,
            legacyBinding.origins.associateWith { origin ->
                org.tsuyomi.core.security.VerifiedBrowserSession("fixture_session=accepted", "fixture-webview-agent/1")
                    .takeIf { origin == "https://www.wenku8.net" }
            },
            requiresStableUid = false,
        ))
        val legacyOwner = SourceGatewayFactory.durableOwner(context, legacy)
        val book = summary(sourceId, "retired-legacy-write", "Captured legacy mutation")
        val installer = SourceInstallController(context, library)
        val archive = replacementArchive(legacy, modern = true)
        val writes = AtomicInteger()
        val flow = controller {
            FakeSession(removeRemote = { _, _ ->
                writes.incrementAndGet()
                error("A retired legacy authorization must not dispatch REMOVE")
            })
        }
        val continuationExecutor = Executors.newSingleThreadExecutor()
        val continuationDispatcher = continuationExecutor.asCoroutineDispatcher()
        try {
            assertEquals("Legacy session must be ready", SourceSessionOpenResult.PACKAGE_CHANGED, flow.open(legacy))
            queryObserver = { sql ->
                if (sql.startsWith("SELECT", ignoreCase = true) &&
                    sql.contains("FROM source_remote_policy", ignoreCase = true) &&
                    armed.compareAndSet(true, false)
                ) {
                    readReached.complete(continuationExecutor.parkPolicyLookupCaller(releaseRead))
                }
            }
            val staleAuthorization = async(continuationDispatcher) {
                flow.removeBookFromWebsite(book)
            }
            val continuationGate = withTimeout(5_000) { readReached.await() }
            assertFalse("The legacy policy lookup must not resume before replacement", staleAuthorization.isCompleted)
            installer.prepare(Uri.fromFile(archive), context.contentResolver)
            val approval = requirePackageApproval(installer, "Modern replacement must reach real package admission")
            installer.approve(allowDowngrade = false, allowUnsignedRisk = true, allowUnsignedIdentityTransition = true,
                expectedPackageSha256 = approval.packageSha256)
            assertTrue("Modern replacement must be activated", installer.state is BrowseUiState.Installed)
            val modern = requireNotNull(installer.activePackage)
            assertEquals(legacy.manifest.sourceId, modern.manifest.sourceId)
            assertEquals(legacy.publisherIdentity, modern.publisherIdentity)
            assertEquals(legacyOwner, SourceGatewayFactory.durableOwner(context, modern))
            assertNotNull(modern.sourcePolicy?.home)
            assertFalse(modern.manifest.capabilities.remoteLibrary.read)
            assertTrue(modern.manifest.capabilities.remoteLibrary.writeOperations.isEmpty())
            assertEquals("Replacement session must be ready", SourceSessionOpenResult.PACKAGE_CHANGED, flow.open(modern))
            releaseRead.countDown()
            assertTrue("Replacement must precede authorization continuation", continuationGate.get(5, TimeUnit.SECONDS))
            // No durable begin or transport acceptance occurred under either package.
            assertEquals(RemoteMutationUiResult.Failure("source-changed"), withTimeout(5_000) { staleAuthorization.await() })
            assertEquals(0, writes.get())
            assertEquals(null, library.bookReconciliation(sourceId, book.identity.remoteBookId, legacyOwner))
            assertEquals(null, flow.remoteReconciliation(book.identity))
            val replacementPolicy = requireNotNull(library.sourceRemotePolicy(sourceId))
            assertEquals(modern.effectiveGrantFingerprint, replacementPolicy.capabilitySetFingerprint)
        } finally {
            armed.set(false)
            releaseRead.countDown()
            queryObserver = null
            continuationDispatcher.close()
            flow.close()
            archive.delete()
        }
    }

    private fun ExecutorService.parkPolicyLookupCaller(release: CountDownLatch): Future<Boolean> {
        val callerSuspended = CountDownLatch(1)
        val gate = submit<Boolean> {
            callerSuspended.countDown()
            release.await(10, TimeUnit.SECONDS)
        }
        // The query callback must not return until the gate actually runs. Merely queueing it
        // lets a fast Room result complete before withContext suspends, bypassing the queue.
        // Room waits only for that handoff, not for the option change or replacement install.
        check(callerSuspended.await(5, TimeUnit.SECONDS)) { "Policy lookup caller did not yield its dispatcher" }
        return gate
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
            assertTrue(approval.requiresSessionChoice)
            fixtureInstaller.selectSessionChoice(BrowseSessionChoice.CLEAR)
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
            val policy = JSONObject().put("schemaVersion", 1).put("revision", 2).put("sourceId", legacy.manifest.sourceId.value)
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
                
                
                flow.open(packageInfo)
                flow.selectBook(book)
                val mutation = async(start = CoroutineStart.LAZY) { mutate(SOURCE_FLOW_TEST_TIME) }
                val cancelledAtLookup = cancelAtPostBeginLookup(table, mutation)
                mutation.start()
                withTimeout(5_000) { mutation.join() }

                assertTrue("The post-begin lookup must be reached", cancelledAtLookup.get())
                assertTrue(mutation.isCancelled)
                assertEquals(0, calls.get())
                val record = requireNotNull(library.bookReconciliation(sourceId, book.identity.remoteBookId, SourceGatewayFactory.durableOwner(context, packageInfo)))
                assertEquals(operation.name.lowercase(), record.operation)
                assertEquals(RemoteReconciliationState.CANCELLED, record.state)
                assertEquals("CANCELLED", reconciliationState(record.id))
                assertTrue(library.unresolvedReconciliationsForSource(sourceId, SourceGatewayFactory.durableOwner(context, packageInfo)).isEmpty())
                assertEquals(RemoteMutationUiResult.Unresolved, mutate(SOURCE_FLOW_TEST_TIME.plusSeconds(1)))
                assertEquals(1, calls.get())
                assertEquals(
                    RemoteReconciliationState.UNRESOLVED,
                    library.bookReconciliation(sourceId, book.identity.remoteBookId, SourceGatewayFactory.durableOwner(context, packageInfo))?.state,
                )
            } finally {
                flow.close()
            }
        }


    @Test
    fun removeAcknowledgementLeavesUnresolvedReconciliationAndRetainsLocalData() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val book = summary(sourceId, "4001", "删除测试")
        putCredential(sourceId)
        val session = FakeSession(
            removeRemote = { remoteBookId, token ->
                directActionTokens.accept(sourceId, remoteBookId, token)
                RemoteLibraryRemoveResult(book.identity, RemoteLibraryRemoveOutcome.ALREADY_ABSENT)
            },
        )
        val controller = controller { session }
        try {
            val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
            
            controller.open(packageInfo)
            controller.selectBook(book)
            // Add book to local library first
            controller.addSelectedBook((controller.detailState as? SourceBookState.Content)?.value, SOURCE_FLOW_TEST_TIME)
            assertTrue(library.libraryEntries().any { it.book.identity == book.identity })

            // Remove from remote website
            val result = controller.removeSelectedBookFromWebsite(SOURCE_FLOW_TEST_TIME)
            assertEquals(RemoteMutationUiResult.Unresolved, result)

            // Verify local entry still exists (D15: remote remove never deletes local data)
            val entry = requireNotNull(library.libraryEntries().firstOrNull { it.book.identity == book.identity })
            assertTrue(entry.localMembership)
            val record = requireNotNull(library.bookReconciliation(sourceId, book.identity.remoteBookId, SourceGatewayFactory.durableOwner(context, packageInfo)))
            assertEquals("remove", record.operation)
            assertEquals(RemoteReconciliationState.UNRESOLVED, record.state)
        } finally {
            controller.close()
        }
    }

    @Test
    fun moveAcknowledgementRetainsUnresolvedExactTargetBinding() = runBlocking {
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
            
            controller.open(packageInfo)
            controller.selectBook(book)
            controller.addSelectedBook((controller.detailState as? SourceBookState.Content)?.value, SOURCE_FLOW_TEST_TIME)

            val result = controller.moveSelectedBookOnWebsite("favorites", "特别收藏", SOURCE_FLOW_TEST_TIME)
            assertEquals(RemoteMutationUiResult.Unresolved, result)

            val record = requireNotNull(library.bookReconciliation(sourceId, book.identity.remoteBookId, SourceGatewayFactory.durableOwner(context, packageInfo)))
            assertEquals("move", record.operation)
            assertEquals("favorites", record.targetId)
            assertEquals("特别收藏", record.targetName)
            assertEquals(RemoteReconciliationState.UNRESOLVED, record.state)
        } finally {
            controller.close()
        }
    }

    @Test
    fun directWebsiteRemovalNeedsNoPersistedPermission() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val book = summary(sourceId, "4003", "明确请求移除网站收藏")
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

            val result = controller.removeSelectedBookFromWebsite(SOURCE_FLOW_TEST_TIME)
            assertEquals(RemoteMutationUiResult.Unresolved, result)
        } finally {
            controller.close()
        }
    }

    @Test
    fun completeCurrentStateReadbackUnlocksUnresolvedRemovalWithoutReplayingItsWrite() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val book = summary(sourceId, "4004", "锁定测试")
        putCredential(sourceId)
        val owner = SourceGatewayFactory.durableOwner(context, packageInfo)
        val accepted = CompletableDeferred<Unit>()
        val releaseResponse = CompletableDeferred<Unit>()
        var removeCalls = 0
        var reads = 0
        val session = FakeSession(
            listRemote = { cursor ->
                assertEquals(null, cursor)
                reads++
                RemoteLibraryPage(listOf(book), null, true)
            },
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

            val beforeMoveRetry = requireNotNull(library.bookReconciliation(sourceId, book.identity.remoteBookId, owner))
            val moveOnlyResult = controller.retryRemoteMutation(
                book,
                SOURCE_FLOW_TEST_TIME.plusSeconds(1),
                expectedOperation = RemoteOperation.MOVE,
                options = null,
            )
            assertEquals(RemoteMutationUiResult.Failure("reconciliation-operation-changed"), moveOnlyResult)
            assertEquals(beforeMoveRetry, library.bookReconciliation(sourceId, book.identity.remoteBookId, owner))
            assertEquals(1, removeCalls)
            assertEquals(0, reads)
            assertEquals(
                RemoteMutationUiResult.CurrentStateObserved,
                controller.retryRemoteMutation(book, expectedOperation = RemoteOperation.REMOVE, options = null),
            )
            val observed = requireNotNull(library.bookReconciliation(sourceId, book.identity.remoteBookId, owner))
            assertEquals(beforeMoveRetry.id, observed.id)
            assertEquals(RemoteReconciliationState.CURRENT_STATE_OBSERVED, observed.state)
            assertEquals("prior-outcome-unknown", observed.diagnosticId)
            assertEquals(1, reads)

            assertEquals(
                RemoteMutationUiResult.Failure("reconciliation-not-retryable"),
                controller.retryRemoteMutation(book, SOURCE_FLOW_TEST_TIME.plusSeconds(1), options = null),
            )
            assertEquals(RemoteReconciliationState.CURRENT_STATE_OBSERVED, controller.remoteLibrary.selectedBookReconciliation)
            assertEquals(1, removeCalls)
            assertFalse(controller.acknowledgeUnresolved(book.identity))
            assertTrue(library.unresolvedReconciliationsForSource(sourceId, owner).isEmpty())
            assertEquals(1, reads)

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
                assertEquals(RemoteMutationUiResult.Unresolved, movedResult)
            } finally {
                secondController.close()
            }
        } finally {
            releaseResponse.complete(Unit)
            controller.close()
        }
    }

    @Test
    fun unresolvedAddRemainsBlockedAcrossControllersWithoutAnotherWebsiteAction() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        putCredential(sourceId)
        val book = summary(sourceId, "direct-cross-controller", "Direct website intent")
        val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
        val first = controller { FakeSession(addRemote = { id, token ->
            directActionTokens.accept(sourceId, id, token)
            org.tsuyomi.shared.sourcecontract.RemoteLibraryAddResult(book.identity, org.tsuyomi.shared.sourcecontract.RemoteLibraryAddOutcome.APPLIED)
        }) }
        try {
            first.open(packageInfo)
            first.selectBook(book)
            assertEquals(RemoteAddUiResult.Unresolved, first.addSelectedBookToWebsite())
            assertEquals(policy, library.sourceRemotePolicy(sourceId))
        } finally {
            first.close()
        }

        val restored = controller { FakeSession(moveRemote = { id, target, token ->
            directActionTokens.accept(sourceId, id, token)
            RemoteLibraryMoveResult(book.identity, target, RemoteLibraryMoveOutcome.APPLIED)
        }) }
        try {
            restored.open(packageInfo)
            assertEquals(RemoteMutationUiResult.Failure("remote-mutation-blocked-unresolved"), restored.moveBookOnWebsite(book, "favorites", "特别收藏"))
            assertEquals(policy, library.sourceRemotePolicy(sourceId))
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

    @Test
    fun coldSavedLoginGatedHomeFallsBackOnceToPublicDefaultAndUpdatesPreference() = runBlocking {
        val baseline = installFixture()
        val sourceId = baseline.manifest.sourceId.value
        val script = """
            const SOURCE_ID = '$sourceId';
            const ORIGIN = 'https://www.wenku8.net';
            export const buildHomeRequestV2 = (r) => {
              const category = (r.selectedFilters && r.selectedFilters.category) || '0';
              return { url: ORIGIN + '/home?category=' + category, method: 'GET', decode: 'utf-8', cache: 'network-only', headers: {} };
            };
            export const parseHomeV2 = (html, _finalUrl, r) => {
              if (html === 'LOGIN_GATE') {
                return { kind: 'error', sourceId: r.sourceId, requestId: r.requestId, code: 'login-required' };
              }
              return {
                schemaVersion: 2,
                sourceId: r.sourceId,
                requestId: r.requestId,
                title: 'Public Home',
                filters: [{ id: 'category', label: 'Category', defaultValue: '0', options: [{ value: '0', label: 'Public' }, { value: '2', label: 'Member' }] }],
                selectedFilters: Object.assign({}, r.selectedFilters || {}),
                sections: [{ id: 'main', title: 'Public', items: [] }],
                features: [],
                tagReferences: [],
                nextCursor: null,
                complete: true,
              };
            };
            const api = { sourceId: SOURCE_ID, buildHomeRequestV2, parseHomeV2 };
            globalThis.tsuyomiExtension = api;
            export default api;
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val archive = ZipInputStream(context.assets.open("wenku8-fixture.hxp")).use { zip ->
            var manifest: JSONObject? = null
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == "manifest.json") manifest = JSONObject(zip.readBytes().toString(Charsets.UTF_8))
            }
            val m = requireNotNull(manifest)
            val policy = JSONObject().put("schemaVersion", 1).put("revision", 2).put("sourceId", sourceId)
            policy.put("home", JSONObject().put("version", 2))
            listOf("account", "history", "favorites", "forum").forEach { policy.put(it, JSONObject.NULL) }
            val contents = linkedMapOf(
                baseline.manifest.entry to script,
                "assets/source-policy-v1.json" to policy.toString().toByteArray(Charsets.UTF_8),
            )
            m.getJSONObject("capabilities")
                .put("home", JSONObject().put("enabled", true))
                .put("remoteLibrary", JSONObject().put("read", false).put("writeOperations", org.json.JSONArray()))
            m.put("manifestVersion", 2).put("version", "9.1.0").put("signing", JSONObject().put("algorithm", "none"))
            m.getJSONObject("hostApi").put("minInclusive", "1.4.0")
            fun digest(bytes: ByteArray): String = java.security.MessageDigest.getInstance("SHA-256")
                .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
            val files = JSONObject().apply { contents.forEach { (path, bytes) -> put(path, digest(bytes)) } }
            m.put("integrity", JSONObject().put("algorithm", "sha256").put("files", files)
                .put("contentDigest", digest(JsonCanonicalizer(files.toString()).encodedUTF8)))
            contents["manifest.json"] = m.toString().toByteArray(Charsets.UTF_8)
            File(context.cacheDir, "modern-home-guest-fallback-test.hxp").also { file ->
                ZipOutputStream(file.outputStream()).use { out ->
                    contents.forEach { (path, bytes) ->
                        out.putNextEntry(ZipEntry(path).apply { time = 0 })
                        out.write(bytes)
                        out.closeEntry()
                    }
                }
            }
        }
        val preferences = context.getSharedPreferences("source-home-v2", android.content.Context.MODE_PRIVATE)
        val originalPref = preferences.getString(sourceId, null)
        try {
            assertTrue(fixtureInstaller.uninstall(sourceId, fixtureInstaller.managementRevision))
            fixtureInstaller.prepare(Uri.fromFile(archive), context.contentResolver)
            val approval = requirePackageApproval(fixtureInstaller, "Synthetic modern home archive must reach approval")
            if (approval.requiresSessionChoice) fixtureInstaller.selectSessionChoice(BrowseSessionChoice.CLEAR)
            fixtureInstaller.approve(allowDowngrade = false, allowUnsignedRisk = true, allowUnsignedIdentityTransition = true,
                expectedPackageSha256 = approval.packageSha256)
            assertTrue("Synthetic modern home archive must activate: ${fixtureInstaller.state}", fixtureInstaller.state is BrowseUiState.Installed)
            val installed = requireNotNull(fixtureInstaller.activePackage)

            val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
            val transport = org.tsuyomi.core.network.HostHttpTransport { request ->
                val url = request.url.toString()
                requests += url
                val body = if (url.contains("category=2")) "LOGIN_GATE" else "PUBLIC_OK"
                org.tsuyomi.core.network.HostHttpResponse(
                    200, request.url,
                    org.tsuyomi.core.network.HostResponseHeaders.of("Content-Type" to "text/html; charset=utf-8"),
                    body.toByteArray(Charsets.UTF_8),
                )
            }
            preferences.edit().putString(sourceId, JSONObject(mapOf("category" to "2")).toString()).commit()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                val flow = controller { pkg ->
                    ExtensionSourceFlowSession(
                        org.tsuyomi.source.extensionmanager.SourceExtensionClient.open(
                            pkg, SourceGatewayFactory.create(context, pkg, transport, directActionTokens),
                        ),
                        { error("Cold guest fallback must not force interactive verification") },
                        SourceGatewayFactory.searchCredentialAuthority(context, pkg),
                        SourceGatewayFactory.credentialStorageRevision(context, pkg),
                    )
                }
                try {
                    flow.openHome(installed)
                    flow.modern.loadHome()
                    assertEquals(null, flow.modern.failure)
                    assertEquals(emptyMap<String, String>(), flow.modern.home?.selectedFilters)
                    assertEquals(
                        listOf("https://www.wenku8.net/home?category=2", "https://www.wenku8.net/home?category=0"),
                        requests.toList(),
                    )
                    assertEquals("{}", preferences.getString(sourceId, null))

                    // Explicit user selection of the login-gated category still surfaces login-required without silent fallback.
                    flow.modern.loadHome(selected = mapOf("category" to "2"))
                    assertEquals("login-required", flow.modern.failure)
                    assertEquals(
                        listOf(
                            "https://www.wenku8.net/home?category=2",
                            "https://www.wenku8.net/home?category=0",
                            "https://www.wenku8.net/home?category=2",
                        ),
                        requests.toList(),
                    )
                } finally {
                    flow.close()
                }
            }
        } finally {
            archive.delete()
            preferences.edit().apply { if (originalPref == null) remove(sourceId) else putString(sourceId, originalPref) }.commit()
        }
    }
}
