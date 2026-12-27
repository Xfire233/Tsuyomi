/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import org.tsuyomi.feature.book.SourceBookState
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.tsuyomi.core.database.RemoteMirrorReplaceRequest
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.ReadingProgress
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.librarydomain.RemoteReconciliationState
import org.tsuyomi.shared.sourcecontract.RemoteLibraryAddOutcome
import org.tsuyomi.shared.sourcecontract.RemoteLibraryAddResult
import org.tsuyomi.shared.sourcecontract.RemoteLibraryPage
import org.tsuyomi.shared.sourcecontract.RemoteLibraryMoveOutcome
import org.tsuyomi.shared.sourcecontract.RemoteLibraryMoveResult
import org.tsuyomi.shared.sourcecontract.RemoteTarget
import org.tsuyomi.shared.sourcecontract.SourceBookDetail
import org.tsuyomi.shared.sourcecontract.SourceDiagnostic
import org.tsuyomi.shared.sourcecontract.SourceErrorCode
import org.tsuyomi.shared.sourcecontract.SourceException
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage

@RunWith(AndroidJUnit4::class)
internal class SourceRemoteLibraryAddInstrumentedTest : SourceFlowInstrumentedTestFixture() {
    @Test
    fun sourceOffOnBeforeAddAcceptanceCancelsWithoutPhysicalWrite() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val book = summary(sourceId, "source-optout-add", "Retired ADD")
        putCredential(sourceId)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var writes = 0
        val flow = controller {
            FakeSession(addRemote = { remoteBookId, token ->
                entered.complete(Unit)
                release.await()
                directActionTokens.accept(sourceId, remoteBookId, token)
                writes++
                RemoteLibraryAddResult(book.identity, RemoteLibraryAddOutcome.APPLIED)
            })
        }
        try {
            val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
            
            flow.open(packageInfo)
            flow.selectBook(book)
            val add = async { flow.addSelectedBookToWebsite(SOURCE_FLOW_TEST_TIME) }
            withTimeout(5_000) { entered.await() }
            library.setSourceEnabled(sourceId, false)
            library.setSourceEnabled(sourceId, true)
            flow.sourceOptionsChanged(sourceId, sourceEnabledChanged = true, favoritesPullChanged = false)
            release.complete(Unit)
            assertEquals(RemoteAddUiResult.Cancelled, add.await())
            assertEquals(0, writes)
            assertEquals(RemoteReconciliationState.CANCELLED, library.bookReconciliation(sourceId, book.identity.remoteBookId, SourceGatewayFactory.durableOwner(context, packageInfo))?.state)
            assertFalse(library.libraryEntry(book.identity)?.localMembership == true)
            assertTrue(requireNotNull(library.sourceRemotePolicy(sourceId)).sourceEnabled)
        } finally {
            release.complete(Unit)
            flow.close()
        }
    }

    @Test
    fun leavingDetailCancelsUnacceptedTargetButCannotUndoAnAcceptedAddOrRepublishIt() = runBlocking {
        val installed = installFixture()
        val sourceId = installed.manifest.sourceId.value
        putCredential(sourceId)
        val foreground = java.util.concurrent.atomic.AtomicBoolean(true)
        var writes = 0
        val flow = controller {
            FakeSession(addRemote = { id, token ->
                if (id == "before") foreground.set(false)
                directActionTokens.accept(sourceId, id, token)
                writes++
                foreground.set(false)
                RemoteLibraryAddResult(summary(sourceId, id, id).identity, RemoteLibraryAddOutcome.APPLIED)
            })
        }
        try {
            flow.open(installed)
            for (id in listOf("before", "after")) {
                foreground.set(true)
                val book = summary(sourceId, id, id)
                flow.selectBook(book)
                val result = flow.remoteLibrary.addBookToWebsiteTarget(book, null,
                    pinLocally = true, routeCurrent = foreground::get)
                val accepted = id == "after"
                assertEquals(if (accepted) RemoteTargetedAddResult.PinnedPendingRemoteVerify else RemoteTargetedAddResult.Cancelled, result)
                assertEquals(if (accepted) RemoteReconciliationState.UNRESOLVED else RemoteReconciliationState.CANCELLED,
                    library.bookReconciliation(sourceId, id, SourceGatewayFactory.durableOwner(context, installed))?.state)
                assertEquals(accepted, library.libraryEntry(book.identity)?.localMembership == true)
                assertFalse(flow.remoteLibrary.selectedBookInLibrary)
            }
            assertEquals(1, writes)
        } finally { flow.close() }
    }

    @Test
    fun acceptedTargetedAddKeepsTruthfulOutcomeButDisabledSourceCannotDispatchMoveOrPull() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val book = summary(sourceId, "accepted-optout-add", "Accepted ADD")
        putCredential(sourceId)
        seedEmptyOwnedMirror(packageInfo)
        val accepted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var adds = 0
        var moves = 0
        var pulls = 0
        val flow = controller {
            FakeSession(
                addRemote = { remoteBookId, token ->
                    directActionTokens.accept(sourceId, remoteBookId, token)
                    adds++
                    accepted.complete(Unit)
                    release.await()
                    RemoteLibraryAddResult(book.identity, RemoteLibraryAddOutcome.APPLIED)
                },
                moveRemote = { _, _, _ -> moves++; error("Source disablement forbids a new MOVE") },
                listRemote = { pulls++; error("Pull opt-out forbids a full refresh") },
            )
        }
        try {
            val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
            
            
            flow.open(packageInfo)
            flow.selectBook(book)
            val retained = LibraryBook(book.identity, "Authoritative", SOURCE_FLOW_TEST_TIME, SOURCE_FLOW_TEST_TIME,
                author = "A", authors = linkedSetOf("A", "B"), status = "ongoing", remoteTags = setOf("tag"),
                coverUrl = "https://example.org/retained.jpg")
            library.ensureRetainedLibraryEntry(retained)
            val position = ReadingProgress(book.identity, ReaderLocator(DocumentIdentity(book.identity, "chapter"),
                bookProgress = 0.4, capturedAt = SOURCE_FLOW_TEST_TIME))
            library.saveProgress(position)
            val add = async { flow.remoteLibrary.addBookToWebsiteTarget(book, RemoteTarget("favorites", "特别收藏"), pinLocally = true) }
            withTimeout(5_000) { accepted.await() }
            library.setFavoritesPullEnabled(sourceId, false)
            library.setSourceEnabled(sourceId, false)
            flow.sourceOptionsChanged(sourceId, sourceEnabledChanged = true, favoritesPullChanged = true)
            release.complete(Unit)
            assertEquals(RemoteTargetedAddResult.PinnedPendingRemoteVerify, add.await())
            assertTrue(requireNotNull(library.libraryEntry(book.identity)).localMembership)
            assertEquals(retained, library.book(book.identity))
            assertEquals(position, library.progress(book.identity))
            assertEquals(RemoteReconciliationState.UNRESOLVED, library.bookReconciliation(sourceId, book.identity.remoteBookId, SourceGatewayFactory.durableOwner(context, packageInfo))?.state)
            assertTrue(requireNotNull(flow.remoteMirrorSnapshot(packageInfo)).books.isEmpty())
            assertEquals(RemoteLibrarySnapshotRefreshResult.Failure("source-disabled"), flow.refreshRemoteLibrarySnapshot(packageInfo))
            assertEquals(RemoteAddUiResult.Failure("source-disabled"), flow.addSelectedBookToWebsite())
            library.setSourceEnabled(sourceId, true)
            flow.sourceOptionsChanged(sourceId, sourceEnabledChanged = true, favoritesPullChanged = false)
            assertEquals(RemoteLibrarySnapshotRefreshResult.Failure("favorites-pull-disabled"), flow.refreshRemoteLibrarySnapshot(packageInfo))
            assertEquals(1, adds)
            assertEquals(0, moves)
            assertEquals(0, pulls)
            val retainedPolicy = requireNotNull(library.sourceRemotePolicy(sourceId))
            assertTrue(retainedPolicy.sourceEnabled)
            assertFalse(retainedPolicy.favoritesPullEnabled)
        } finally {
            release.complete(Unit)
            flow.close()
        }
    }

    @Test
    fun credentialReplacementAfterAcceptedAddCannotPinForReplacementActor() = runBlocking {
        val pkg = installFixture()
        val sourceId = pkg.manifest.sourceId.value
        putCredential(sourceId)
        val book = summary(sourceId, "actor-change", "Private book")
        var writes = 0
        val flow = controller {
            FakeSession(addRemote = { id, token ->
                directActionTokens.accept(sourceId, id, token)
                writes++
                putCredential(sourceId, cookieHeader = "fixture_session=replaced")
                RemoteLibraryAddResult(book.identity, RemoteLibraryAddOutcome.APPLIED)
            })
        }
        try {
            flow.open(pkg)
            flow.selectBook(book)
            val original = SourceGatewayFactory.durableOwner(context, pkg)
            val result = flow.remoteLibrary.addBookToWebsiteTarget(book, null, pinLocally = true)
            assertEquals(RemoteTargetedAddResult.Unresolved, result)
            assertEquals(RemoteReconciliationState.UNRESOLVED,
                library.bookReconciliation(sourceId, book.identity.remoteBookId, original)?.state)
            assertFalse(library.libraryEntry(book.identity)?.localMembership == true)
            assertFalse(flow.remoteLibrary.selectedBookInLibrary)
            assertEquals(1, writes)
        } finally { flow.close() }
    }

    @Test
    fun acceptedAddLocalFaultKeepsLedgerUnresolvedAndRetryOnlyPins() = runBlocking {
        val pkg = installFixture()
        val sourceId = pkg.manifest.sourceId.value
        putCredential(sourceId)
        val book = summary(sourceId, "local-fault", "Local failure")
        var calls = 0
        val flow = controller {
            FakeSession(addRemote = { remoteId, token ->
                directActionTokens.accept(sourceId, remoteId, token)
                calls++
                RemoteLibraryAddResult(book.identity, RemoteLibraryAddOutcome.APPLIED)
            })
        }
        try {
            flow.open(pkg)
            flow.selectBook(book)
            val db = database.openHelper.writableDatabase
            db.execSQL("CREATE TRIGGER block_pin BEFORE INSERT ON library_entries BEGIN SELECT RAISE(ABORT, 'isolated'); END")
            val result = try {
                flow.remoteLibrary.addBookToWebsiteTarget(book, null, pinLocally = true)
            } finally { db.execSQL("DROP TRIGGER block_pin") }
            assertEquals(RemoteTargetedAddResult.Failure("remote-unresolved-local-pin-failed"), result)
            val owner = SourceGatewayFactory.durableOwner(context, pkg)
            val ledger = requireNotNull(library.bookReconciliation(sourceId, book.identity.remoteBookId, owner))
            assertEquals(RemoteReconciliationState.UNRESOLVED, ledger.state)
            assertFalse(library.libraryEntry(book.identity)?.localMembership == true)
            assertEquals(RemoteAddUiResult.LocalOnly, flow.remoteLibrary.addLocalBook(book))
            assertTrue(requireNotNull(library.libraryEntry(book.identity)).localMembership)
            assertEquals(ledger, library.bookReconciliation(sourceId, book.identity.remoteBookId, owner))
            assertEquals(1, calls)
        } finally { flow.close() }
    }

    @Test
    fun cancellationInsideAddRecordCreationCannotStrandPendingIntent() = runBlocking {
        assertPostBeginAddCancellation(null)
    }

    @Test
    fun cancellationDuringPostBeginAddAvailabilityLookupCancelsAndUnblocksExplicitAdd() = runBlocking {
        assertPostBeginAddCancellation("source_availability")
    }

    @Test
    fun cancellationDuringPostBeginAddPolicyLookupCancelsAndUnblocksExplicitAdd() = runBlocking {
        assertPostBeginAddCancellation("source_remote_policy")
    }

    @Test
    fun cancellationDuringPostBeginAddSelectionLookupCancelsAndUnblocksExplicitAdd() = runBlocking {
        assertPostBeginAddCancellation("books", selectBook = true)
    }

    private suspend fun assertPostBeginAddCancellation(table: String?, selectBook: Boolean = false) =
        kotlinx.coroutines.coroutineScope {
            val packageInfo = installFixture()
            val sourceId = packageInfo.manifest.sourceId.value
            val book = summary(sourceId, "post-begin-add", "取消后显式加入")
            putCredential(sourceId)
            val calls = AtomicInteger()
            val flow = controller {
                FakeSession(addRemote = { remoteBookId, token ->
                    calls.incrementAndGet()
                    directActionTokens.accept(sourceId, remoteBookId, token)
                    RemoteLibraryAddResult(book.identity, RemoteLibraryAddOutcome.APPLIED)
                })
            }
            try {
                val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
                
                flow.open(packageInfo)
                if (selectBook) flow.selectBook(book)
                val add = async(start = CoroutineStart.LAZY) {
                    flow.remoteLibrary.addBookToWebsite(book, SOURCE_FLOW_TEST_TIME)
                }
                val cancelledAtLookup = if (table != null && !selectBook) cancelAtPostBeginLookup(table, add)
                else java.util.concurrent.atomic.AtomicBoolean().also { reached ->
                    val began = java.util.concurrent.atomic.AtomicBoolean()
                    queryObserver = { sql ->
                        if (sql.startsWith("INSERT", true) && sql.contains("remote_library_reconciliation", true)) began.set(true)
                        if (began.get() && (table == null || sql.trimStart().startsWith("SELECT", true) && sql.contains("FROM $table", true)) &&
                            reached.compareAndSet(false, true)) add.cancel()
                    }
                }
                add.start()
                withTimeout(5_000) { add.join() }

                assertTrue("The post-begin lookup must be reached", cancelledAtLookup.get())
                assertTrue(add.isCancelled)
                assertEquals(0, calls.get())
                val record = requireNotNull(library.bookReconciliation(sourceId, book.identity.remoteBookId, SourceGatewayFactory.durableOwner(context, packageInfo)))
                assertEquals(RemoteReconciliationState.CANCELLED, record.state)
                assertEquals("CANCELLED", reconciliationState(record.id))
                assertTrue(library.unresolvedReconciliationsForSource(sourceId, SourceGatewayFactory.durableOwner(context, packageInfo)).isEmpty())
                assertEquals(
                    RemoteAddUiResult.Unresolved,
                    flow.remoteLibrary.addBookToWebsite(book, SOURCE_FLOW_TEST_TIME.plusSeconds(1)),
                )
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
    fun leaseChangeAfterTransportAcceptanceEndsUnresolved() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val accepted = CompletableDeferred<Unit>()
        val releaseResponse = CompletableDeferred<Unit>()
        val selected = summary(sourceId, "3001", "接受后状态变化")
        putCredential(sourceId)
        val session = FakeSession(
            detail = { SourceBookDetail(it, "fixture", emptyList(), "连载中") },
            addRemote = { remoteBookId, token ->
                directActionTokens.accept(sourceId, remoteBookId, token)
                accepted.complete(Unit)
                releaseResponse.await()
                RemoteLibraryAddResult(selected.identity, RemoteLibraryAddOutcome.APPLIED)
            },
        )
        val controller = controller { session }
        try {
            val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
            
            controller.open(packageInfo)
            controller.selectBook(selected)

            val add = async { controller.remoteLibrary.addBookToWebsiteTarget(selected, null,
                SOURCE_FLOW_TEST_TIME, pinLocally = true) }
            withTimeout(5_000) { accepted.await() }
            val availability = requireNotNull(library.sourceAvailability(sourceId))
            library.setSourceAvailability(sourceId, availability.verifiedVersion, false, availability.generation + 1)
            releaseResponse.complete(Unit)

            assertEquals(RemoteTargetedAddResult.Unresolved, add.await())
            assertFalse(library.libraryEntry(selected.identity)?.localMembership == true)
            assertEquals(RemoteReconciliationState.UNRESOLVED, library.bookReconciliation(sourceId, selected.identity.remoteBookId, SourceGatewayFactory.durableOwner(context, packageInfo))?.state)
        } finally {
            releaseResponse.complete(Unit)
            controller.close()
        }
    }

    @Test
    fun replacementSessionCannotAcceptPendingAddToken() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val replacementPackage = packageInfo.withPackageSha256(alternateSha(packageInfo.packageSha256))
        val selected = summary(sourceId, "3009", "来源切换时加入")
        putCredential(sourceId)
        var websiteWrites = 0
        var replacementCalls = 0
        lateinit var flow: SourceFlowController
        val firstSession = FakeSession(
            addRemote = { remoteBookId, token ->
                flow.open(replacementPackage)
                directActionTokens.accept(sourceId, remoteBookId, token)
                websiteWrites++
                RemoteLibraryAddResult(selected.identity, RemoteLibraryAddOutcome.APPLIED)
            },
        )
        val replacementSession = FakeSession(
            addRemote = { _, _ ->
                replacementCalls++
                error("A pending mutation must not be forwarded to the replacement client")
            },
        )
        flow = controller { candidate ->
            if (candidate.packageSha256 == packageInfo.packageSha256) firstSession else replacementSession
        }
        try {
            val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
            
            flow.open(packageInfo)
            flow.selectBook(selected)

            assertEquals(RemoteAddUiResult.Cancelled, flow.addSelectedBookToWebsite(SOURCE_FLOW_TEST_TIME))
            assertEquals(0, websiteWrites)
            assertEquals(0, replacementCalls)
            assertEquals(
                RemoteReconciliationState.CANCELLED,
                library.bookReconciliation(sourceId, selected.identity.remoteBookId, SourceGatewayFactory.durableOwner(context, packageInfo))?.state,
            )
        } finally {
            flow.close()
        }
    }

    @Test
    fun completedAddDoesNotOverwriteANewerBookSelection() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        putCredential(sourceId)
        val accepted = CompletableDeferred<Unit>()
        val releaseResponse = CompletableDeferred<Unit>()
        val firstBook = summary(sourceId, "3002", "第一本")
        val secondBook = summary(sourceId, "3003", "第二本")
        val session = FakeSession(
            addRemote = { remoteBookId, token ->
                directActionTokens.accept(sourceId, remoteBookId, token)
                accepted.complete(Unit)
                releaseResponse.await()
                RemoteLibraryAddResult(firstBook.identity, RemoteLibraryAddOutcome.APPLIED)
            },
        )
        val controller = controller { session }
        try {
            val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
            
            controller.open(packageInfo)
            controller.selectBook(firstBook)

            val add = async { controller.addSelectedBookToWebsite(SOURCE_FLOW_TEST_TIME) }
            withTimeout(5_000) { accepted.await() }
            controller.selectBook(secondBook)
            releaseResponse.complete(Unit)

            assertEquals(RemoteAddUiResult.Unresolved, add.await())
            assertEquals(secondBook.identity, controller.selectedBook?.identity)
            assertFalse(controller.remoteLibrary.selectedBookInLibrary)
            assertEquals(null, controller.remoteLibrary.selectedBookReconciliation)
            assertEquals(
                RemoteReconciliationState.UNRESOLVED,
                library.bookReconciliation(sourceId, firstBook.identity.remoteBookId, SourceGatewayFactory.durableOwner(context, packageInfo))?.state,
            )
        } finally {
            releaseResponse.complete(Unit)
            controller.close()
        }
    }

    @Test
    fun preAcceptanceLeaseRejectionCancelsDurableOperation() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        putCredential(sourceId)
        val transportEntered = CompletableDeferred<Unit>()
        val releaseAcceptance = CompletableDeferred<Unit>()
        val selected = summary(sourceId, "4001", "接受前状态变化")
        val session = FakeSession(
            addRemote = { remoteBookId, token ->
                transportEntered.complete(Unit)
                releaseAcceptance.await()
                directActionTokens.accept(sourceId, remoteBookId, token)
                RemoteLibraryAddResult(selected.identity, RemoteLibraryAddOutcome.APPLIED)
            },
        )
        val controller = controller { session }
        try {
            val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
            
            controller.open(packageInfo)
            controller.selectBook(selected)

            val add = async { controller.addSelectedBookToWebsite(SOURCE_FLOW_TEST_TIME) }
            withTimeout(5_000) { transportEntered.await() }
            val availability = requireNotNull(library.sourceAvailability(sourceId))
            library.setSourceAvailability(sourceId, availability.verifiedVersion, false, availability.generation + 1)
            releaseAcceptance.complete(Unit)

            assertEquals(RemoteAddUiResult.Cancelled, add.await())
            assertFalse(library.libraryEntry(selected.identity)?.localMembership == true)
            assertEquals(RemoteReconciliationState.CANCELLED, library.bookReconciliation(sourceId, selected.identity.remoteBookId, SourceGatewayFactory.durableOwner(context, packageInfo))?.state)
            library.setSourceAvailability(sourceId, availability.verifiedVersion, true, availability.generation + 2)
            assertEquals(
                RemoteAddUiResult.Unresolved,
                controller.addSelectedBookToWebsite(SOURCE_FLOW_TEST_TIME.plusSeconds(1)),
            )
        } finally {
            releaseAcceptance.complete(Unit)
            controller.close()
        }
    }

    @Test
    fun disablingSourceBeforeAcceptanceCancelsWithoutRemoteCommit() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        putCredential(sourceId)
        val transportEntered = CompletableDeferred<Unit>()
        val releaseAcceptance = CompletableDeferred<Unit>()
        val selected = summary(sourceId, "4003", "接受前关闭写回")
        val session = FakeSession(
            addRemote = { remoteBookId, token ->
                transportEntered.complete(Unit)
                releaseAcceptance.await()
                directActionTokens.accept(sourceId, remoteBookId, token)
                RemoteLibraryAddResult(selected.identity, RemoteLibraryAddOutcome.APPLIED)
            },
        )
        val controller = controller { session }
        try {
            val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
            
            controller.open(packageInfo)
            controller.selectBook(selected)

            val add = async { controller.addSelectedBookToWebsite(SOURCE_FLOW_TEST_TIME) }
            withTimeout(5_000) { transportEntered.await() }
            library.setSourceEnabled(sourceId, false)
            controller.sourceOptionsChanged(sourceId, sourceEnabledChanged = true, favoritesPullChanged = false)
            releaseAcceptance.complete(Unit)

            assertEquals(RemoteAddUiResult.Cancelled, add.await())
            assertEquals(
                RemoteReconciliationState.CANCELLED,
                library.bookReconciliation(sourceId, selected.identity.remoteBookId, SourceGatewayFactory.durableOwner(context, packageInfo))?.state,
            )
        } finally {
            releaseAcceptance.complete(Unit)
            controller.close()
        }
    }

    @Test
    fun localAddRemainsLocalWhenWebsiteWritebackIsReady() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        putCredential(sourceId)
        val selected = summary(sourceId, "4004", "仅加入本地")
        val controller = controller { FakeSession() }
        try {
            val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
            
            controller.open(packageInfo)
            controller.selectBook(selected)
            assertTrue(controller.remoteLibrary.selectedBookAddWritesRemote)

            assertEquals(RemoteAddUiResult.LocalOnly, controller.addSelectedBook((controller.detailState as? SourceBookState.Content)?.value, SOURCE_FLOW_TEST_TIME))
            assertTrue(controller.remoteLibrary.selectedBookInLibrary)
            assertEquals(null, controller.remoteLibrary.selectedBookReconciliation)
            assertTrue(controller.removeSelectedBook())
        } finally {
            controller.close()
        }
    }

    @Test
    fun concurrentAddTapsSerializeToOneRemoteOperation() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        putCredential(sourceId)
        val transportEntered = CompletableDeferred<Unit>()
        val releaseResponse = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val selected = summary(sourceId, "4005", "并发加入")
        val session = FakeSession(
            addRemote = { remoteBookId, token ->
                calls.incrementAndGet()
                directActionTokens.accept(sourceId, remoteBookId, token)
                transportEntered.complete(Unit)
                releaseResponse.await()
                RemoteLibraryAddResult(selected.identity, RemoteLibraryAddOutcome.APPLIED)
            },
        )
        val controller = controller { session }
        try {
            val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
            
            controller.open(packageInfo)
            controller.selectBook(selected)

            val first = async { controller.addSelectedBookToWebsite(SOURCE_FLOW_TEST_TIME) }
            withTimeout(5_000) { transportEntered.await() }
            val second = async { controller.addSelectedBookToWebsite(SOURCE_FLOW_TEST_TIME.plusSeconds(1)) }
            releaseResponse.complete(Unit)

            assertEquals(RemoteAddUiResult.Unresolved, first.await())
            assertEquals(RemoteAddUiResult.Failure("remote-mutation-blocked-unresolved"), second.await())
            assertEquals(1, calls.get())
        } finally {
            releaseResponse.complete(Unit)
            controller.close()
        }
    }

    @Test
    fun coroutineCancellationRevokesTokenAndCancelsDurableOperation() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        putCredential(sourceId)
        val transportEntered = CompletableDeferred<Unit>()
        val selected = summary(sourceId, "4002", "协程取消")
        val session = FakeSession(
            addRemote = { _, _ ->
                transportEntered.complete(Unit)
                CompletableDeferred<RemoteLibraryAddResult>().await()
            },
        )
        val controller = controller { session }
        try {
            val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
            
            controller.open(packageInfo)
            controller.selectBook(selected)

            val add = async { controller.addSelectedBookToWebsite(SOURCE_FLOW_TEST_TIME) }
            withTimeout(5_000) { transportEntered.await() }
            add.cancelAndJoin()
            withTimeout(5_000) {
                while (library.bookReconciliation(sourceId, selected.identity.remoteBookId, SourceGatewayFactory.durableOwner(context, packageInfo))?.state != RemoteReconciliationState.CANCELLED) {
                    kotlinx.coroutines.yield()
                }
            }
            assertEquals(
                RemoteReconciliationState.CANCELLED,
                library.bookReconciliation(sourceId, selected.identity.remoteBookId, SourceGatewayFactory.durableOwner(context, packageInfo))?.state,
            )
        } finally {
            controller.close()
        }
    }

    @Test
    fun completeOppositeStateReadbackReleasesUnresolvedAddWithoutReplayingAndIncompleteCannot() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val selected = summary(sourceId, "7001", "重试收藏")
        putCredential(sourceId)
        val owner = SourceGatewayFactory.durableOwner(context, packageInfo)
        var calls = 0
        var reads = 0
        var complete = false
        val unrelated = summary(sourceId, "7000", "Unrelated favorite on first page")
        val acceptedIds = mutableListOf<String>()
        val session = FakeSession(
            listRemote = { cursor ->
                reads++
                if (complete) RemoteLibraryPage(emptyList(), null, true)
                else if (cursor == null) RemoteLibraryPage(listOf(unrelated), "next", false)
                else throw SourceException(SourceErrorCode.MALFORMED_SOURCE_RESPONSE,
                    SourceDiagnostic("incomplete-fixture", "remote-library", "incomplete-page"))
            },
            addRemote = { remoteBookId, token ->
                calls++
                val binding = directActionTokens.accept(sourceId, remoteBookId, token)
                acceptedIds += binding.reconciliationId
                if (calls == 1) error("ambiguous accepted response")
                RemoteLibraryAddResult(selected.identity, RemoteLibraryAddOutcome.APPLIED)
            },
        )
        controller { session }.use { flow ->
            flow.open(packageInfo); flow.selectBook(selected)
            assertEquals(RemoteAddUiResult.Unresolved, flow.addSelectedBookToWebsite(SOURCE_FLOW_TEST_TIME))
            assertTrue(flow.refreshRemoteLibrarySnapshot(packageInfo) is RemoteLibrarySnapshotRefreshResult.Failure)
            assertEquals(RemoteReconciliationState.UNRESOLVED, library.bookReconciliation(sourceId, selected.identity.remoteBookId, owner)?.state)
            assertEquals(1, calls)
            complete = true
            assertTrue(flow.refreshRemoteLibrarySnapshot(packageInfo) is RemoteLibrarySnapshotRefreshResult.Success)
            assertEquals(RemoteReconciliationState.CURRENT_STATE_OBSERVED, library.bookReconciliation(sourceId, selected.identity.remoteBookId, owner)?.state)
            assertEquals(RemoteReconciliationState.CURRENT_STATE_OBSERVED, flow.remoteLibrary.selectedBookReconciliation)
            assertEquals("CURRENT_STATE_OBSERVED", reconciliationState(acceptedIds.single()))
            assertEquals(1, calls)
            assertEquals(3, reads)
            assertTrue(requireNotNull(flow.remoteMirrorSnapshot(packageInfo)).books.isEmpty())
            assertFalse(library.libraryEntry(selected.identity)?.localMembership == true)
            assertEquals(RemoteAddUiResult.Unresolved, flow.addSelectedBookToWebsite(SOURCE_FLOW_TEST_TIME.plusSeconds(1)))
            assertEquals(2, calls)
            assertEquals(2, acceptedIds.distinct().size)
            assertEquals(RemoteReconciliationState.UNRESOLVED, library.bookReconciliation(sourceId, selected.identity.remoteBookId, owner)?.state)
        }
    }

    @Test
    fun targetedAddAcknowledgementDoesNotStartMoveAndLaterExplicitReadOnlyObserves() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val selected = summary(sourceId, "7002", "分步移动")
        putCredential(sourceId)
        seedEmptyOwnedMirror(packageInfo)
        var addCalls = 0
        var moveCalls = 0
        var reads = 0
        val session = FakeSession(
            listRemote = { cursor ->
                assertEquals(null, cursor)
                reads++
                RemoteLibraryPage(listOf(selected.copy(remoteTargetId = "default")), null, true)
            },
            addRemote = { remoteBookId, token ->
                addCalls += 1
                directActionTokens.accept(sourceId, remoteBookId, token)
                RemoteLibraryAddResult(selected.identity, RemoteLibraryAddOutcome.ALREADY_PRESENT)
            },
            moveRemote = { remoteBookId, targetId, token ->
                moveCalls += 1
                directActionTokens.accept(sourceId, remoteBookId, token)
                if (moveCalls == 1) error("ambiguous move response")
                RemoteLibraryMoveResult(selected.identity, targetId, RemoteLibraryMoveOutcome.APPLIED)
            },
        )
        val controller = controller { session }
        try {
            val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
            
            
            controller.open(packageInfo)

            controller.selectBook(selected)
            val initial = controller.remoteLibrary.addBookToWebsiteTarget(
                selected, RemoteTarget("favorites", "特别收藏"),
            )
            assertEquals(RemoteTargetedAddResult.Unresolved, initial)
            assertEquals(1, addCalls)
            assertEquals(0, moveCalls)
            assertTrue(requireNotNull(controller.remoteMirrorSnapshot(packageInfo)).books.isEmpty())
            assertEquals(RemoteReconciliationState.UNRESOLVED, controller.remoteLibrary.selectedBookReconciliation)
            assertEquals("add", controller.remoteLibrary.selectedBookReconciliationOperation)
            assertEquals(0, reads)

            assertEquals(
                RemoteMutationUiResult.CurrentStateObserved,
                controller.retryRemoteMutation(selected, SOURCE_FLOW_TEST_TIME.plusSeconds(1), options = null),
            )
            assertEquals(1, reads)
            assertEquals(0, moveCalls)
            assertEquals(RemoteReconciliationState.CURRENT_STATE_OBSERVED, controller.remoteLibrary.selectedBookReconciliation)
            assertEquals(RemoteMutationUiResult.Unresolved, controller.moveBookOnWebsite(selected, "favorites", "特别收藏", SOURCE_FLOW_TEST_TIME.plusSeconds(2)))
            assertEquals(1, addCalls)
            assertEquals(1, moveCalls)
            assertTrue(requireNotNull(controller.remoteMirrorSnapshot(packageInfo)).books.isEmpty())
        } finally {
            controller.close()
        }
    }
    @Test
    fun unresolvedTargetedAddDoesNotResumeMoveAfterCoordinatorRecreation() = runBlocking {
        val packageInfo = installFixture()
        val sourceId = packageInfo.manifest.sourceId.value
        val selected = summary(sourceId, "7003", "持久目标移动")
        putCredential(sourceId)
        seedEmptyOwnedMirror(packageInfo)
        var addCalls = 0
        var moveCalls = 0
        var reads = 0
        var complete = false
        val session = FakeSession(
            listRemote = { cursor ->
                reads += 1
                if (complete) RemoteLibraryPage(listOf(selected.copy(remoteTargetId = "default")), null, true)
                else if (cursor == null) RemoteLibraryPage(emptyList(), "next", false)
                else throw SourceException(SourceErrorCode.MALFORMED_SOURCE_RESPONSE,
                    SourceDiagnostic("incomplete-fixture", "remote-library", "incomplete-page"))
            },
            addRemote = { remoteBookId, token ->
                addCalls += 1
                directActionTokens.accept(sourceId, remoteBookId, token)
                // Retire the follow-up MOVE only after the original ADD is accepted.
                library.setSourceEnabled(sourceId, false)
                RemoteLibraryAddResult(selected.identity, RemoteLibraryAddOutcome.APPLIED)
            },
            moveRemote = { remoteBookId, targetId, token ->
                moveCalls += 1
                directActionTokens.accept(sourceId, remoteBookId, token)
                RemoteLibraryMoveResult(selected.identity, targetId, RemoteLibraryMoveOutcome.APPLIED)
            },
        )
        val policy = requireNotNull(library.sourceRemotePolicy(sourceId))
        

        controller { session }.use { firstController ->
            firstController.open(packageInfo)
            assertEquals(
                RemoteTargetedAddResult.Unresolved,
                firstController.remoteLibrary.addBookToWebsiteTarget(
                    selected, RemoteTarget("favorites", "特别收藏"),
                ),
            )
        }

        val pendingMove = requireNotNull(library.bookReconciliation(sourceId, selected.identity.remoteBookId, SourceGatewayFactory.durableOwner(context, packageInfo)))
        assertEquals("ADD", pendingMove.operation)
        assertEquals(RemoteReconciliationState.UNRESOLVED, pendingMove.state)
        assertEquals("favorites", pendingMove.targetId)
        assertEquals(1, addCalls)
        assertEquals(0, moveCalls)

        library.setSourceEnabled(sourceId, true)
        controller { session }.use { restoredController ->
            restoredController.open(packageInfo)
            assertEquals(RemoteMutationUiResult.Unresolved, restoredController.retryRemoteMutation(selected, options = null))
            assertEquals(2, reads)
            complete = true
            assertEquals(RemoteMutationUiResult.CurrentStateObserved, restoredController.retryRemoteMutation(selected, options = null))
            assertEquals(3, reads)
            assertTrue(requireNotNull(restoredController.remoteMirrorSnapshot(packageInfo)).books.isEmpty())
        }
        assertEquals(1, addCalls)
        assertEquals(0, moveCalls)
    }

    private suspend fun seedEmptyOwnedMirror(packageInfo: VerifiedHxpPackage) {
        library.saveRemoteMirrorSnapshot(RemoteMirrorReplaceRequest(
            sourceId = packageInfo.manifest.sourceId.value,
            sourceName = packageInfo.manifest.displayName,
            books = emptyList(),
            targets = emptyList(),
            updatedAt = SOURCE_FLOW_TEST_TIME,
            durableOwner = SourceGatewayFactory.durableOwner(context, packageInfo),
        ))
    }

}
