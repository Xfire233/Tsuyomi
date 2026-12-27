/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.tsuyomi.feature.library

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.tsuyomi.shared.model.BookIdentity

class LibraryDragCoordinatorTest {
    @Test
    fun remoteMirrorAcceptsExactlyOneBookFromTheSameSource() {
        val destination = destinationFor(
            identities = setOf(BookIdentity.Remote("source-a", "book-1")),
            kind = LibraryShortcutDropKind.REMOTE_FOLDER,
            mirror = LibraryMirrorShortcut("source-a", "folder-1", "收藏", 1, false),
        )

        assertEquals(LibraryDropDestination.RemoteMirror("source-a", "folder-1", "收藏"), destination)
    }

    @Test
    fun remoteMirrorRejectsMultiBookAndCrossSourcePayloads() {
        val mirror = LibraryMirrorShortcut("source-a", "folder-1", "收藏", 1, false)

        assertNull(
            destinationFor(
                identities = setOf(BookIdentity.Remote("source-a", "book-1"), BookIdentity.Remote("source-a", "book-2")),
                kind = LibraryShortcutDropKind.REMOTE_FOLDER,
                mirror = mirror,
            ),
        )
        assertNull(
            destinationFor(
                identities = setOf(BookIdentity.Remote("source-b", "book-1")),
                kind = LibraryShortcutDropKind.REMOTE_FOLDER,
                mirror = mirror,
            ),
        )
    }

    @Test
    fun remoteRemoveRejectsMultiBookPayloads() {
        assertEquals(
            LibraryDropDestination.RemoteRemove,
            destinationFor(
                identities = setOf(BookIdentity.Remote("source-a", "book-1")),
                kind = LibraryShortcutDropKind.REMOTE_REMOVE,
            ),
        )
        assertNull(
            destinationFor(
                identities = setOf(BookIdentity.Remote("source-a", "book-1"), BookIdentity.Remote("source-a", "book-2")),
                kind = LibraryShortcutDropKind.REMOTE_REMOVE,
            ),
        )
    }

    @Test
    fun remoteMirrorRootAcceptsOneSameSourceBook() {
        val destination = destinationFor(
            identities = setOf(BookIdentity.Remote("source-a", "book-1")),
            kind = LibraryShortcutDropKind.REMOTE_MIRROR,
            mirror = LibraryMirrorShortcut("source-a", null, "网站书架", 3, false),
        )

        assertEquals(LibraryDropDestination.RemoteMirror("source-a", null, "网站书架"), destination)
    }

    @Test
    fun localCopyAcceptsSingleAndMultiBookPayloads() {
        assertEquals(
            LibraryDropDestination.LocalCopy,
            destinationFor(
                identities = setOf(BookIdentity.Remote("source-a", "book-1")),
                kind = LibraryShortcutDropKind.LOCAL_COPY,
            ),
        )
        assertEquals(
            LibraryDropDestination.LocalCopy,
            destinationFor(
                identities = setOf(BookIdentity.Remote("source-a", "book-1"), BookIdentity.Remote("source-a", "book-2")),
                kind = LibraryShortcutDropKind.LOCAL_COPY,
            ),
        )
    }

    @Test
    fun disposingVisibleTargetWithdrawsDrop() {
        val coordinator = LibraryDragCoordinator()
        val source = BookIdentity.Remote("source-a", "book-1")
        val mirror = LibraryMirrorShortcut("source-a", "folder-1", "收藏", 1, false)
        coordinator.registerRail(Rect(0f, 0f, 120f, 100f))
        coordinator.registerShortcut(
            id = "target",
            index = 0,
            kind = LibraryShortcutDropKind.REMOTE_FOLDER,
            inRail = true,
            bounds = Rect(40f, 0f, 100f, 80f),
            mirror = mirror,
        )
        coordinator.start(
            subjectKey = "subject",
            positionInWindow = Offset(10f, 10f),
            payload = LibraryDragPayload.Books(setOf(source)),
            canRemove = false,
            libraryReorderSource = false,
        )
        coordinator.moveTo(Offset(60f, 10f))
        assertEquals(LibraryDropDestination.RemoteMirror("source-a", "folder-1", "收藏"), coordinator.destination)

        coordinator.unregisterShortcut("target", true)

        assertNull(coordinator.destination)
    }

    @Test
    fun relayoutUnderHeldPointerDropsOnlyOnCurrentTargetAndCancellationNeverCommits() {
        val coordinator = LibraryDragCoordinator()
        val source = BookIdentity.Remote("source-a", "source")
        val peer = BookIdentity.Remote("source-a", "peer")
        val drops = mutableListOf<LibraryDropDestination>()
        coordinator.onDrop = { _, destination -> drops += destination }
        val under = Rect(40f, 0f, 100f, 80f)
        val away = Rect(140f, 0f, 200f, 80f)
        coordinator.registerBook(peer, 0, under)
        coordinator.registerShortcut("collection:folder", 1, LibraryShortcutDropKind.COLLECTION, false, away, null)
        fun drag() {
            coordinator.start("subject", Offset(10f, 10f), LibraryDragPayload.Books(setOf(source)), true, true)
            coordinator.moveTo(Offset(70f, 40f))
        }
        drag()
        assertEquals(peer, coordinator.bookTargetIdentity)
        coordinator.registerBook(peer, 0, away)
        coordinator.registerShortcut("collection:folder", 1, LibraryShortcutDropKind.COLLECTION, false, under, null)
        assertEquals("folder", coordinator.collectionTargetId)
        coordinator.finish()
        drag()
        coordinator.cancel()
        coordinator.finish()
        drag()
        coordinator.unregisterShortcut("collection:folder", false)
        coordinator.finish()
        assertEquals(listOf(LibraryDropDestination.Collection("folder")), drops)
    }

    @Test
    fun railAndRootWithSameIdentityDoNotStealEachOthersDrops() {
        val coordinator = LibraryDragCoordinator()
        val source = BookIdentity.Remote("source-a", "book")
        val mirror = LibraryMirrorShortcut("source-a", null, "网站收藏", 1, false)
        val id = libraryMirrorRootId(mirror.sourceId)
        val root = Rect(0f, 120f, 100f, 200f)
        val rail = Rect(0f, 0f, 100f, 80f)
        val drops = mutableListOf<LibraryDropDestination>()
        coordinator.onDrop = { _, destination -> drops += destination }
        coordinator.registerRail(rail)
        coordinator.registerShortcut(id, 0, LibraryShortcutDropKind.REMOTE_MIRROR, false, root, mirror)
        coordinator.registerShortcut(id, 0, LibraryShortcutDropKind.REMOTE_MIRROR, true, rail, mirror)
        coordinator.start("book", rail.center, LibraryDragPayload.Books(setOf(source)), true, true)
        assertEquals(LibraryDropDestination.RemoteMirror(mirror.sourceId, null, mirror.label), coordinator.destination)
        coordinator.unregisterShortcut(id, true)
        assertNull(coordinator.destination)
        coordinator.moveTo(root.center)
        coordinator.finish()
        assertEquals(listOf(LibraryDropDestination.RemoteMirror(mirror.sourceId, null, mirror.label)), drops)
    }

    @Test
    fun clippedBookUsesFullCardForCentreAndAxisButCannotHitTheHiddenPart() {
        val coordinator = LibraryDragCoordinator()
        val moving = BookIdentity.Remote("source-a", "moving")
        val other = BookIdentity.Remote("source-a", "other")
        coordinator.registerLibrary(Rect(0f, 0f, 300f, 500f), true)
        coordinator.registerBook(other, 2, Rect(0f, 0f, 100f, 30f), Rect(0f, -110f, 100f, 30f))
        coordinator.start("moving", Offset(20f, 15f), LibraryDragPayload.Books(setOf(moving)), true, true)
        assertEquals(LibraryDropDestination.Library(2), coordinator.destination)
        coordinator.moveTo(Offset(80f, 15f))
        assertEquals(LibraryDropDestination.Library(3), coordinator.destination)
        coordinator.moveTo(Offset(50f, -40f))
        assertNull(coordinator.destination)
    }

    private fun destinationFor(
        identities: Set<BookIdentity>,
        kind: LibraryShortcutDropKind,
        mirror: LibraryMirrorShortcut? = null,
    ): LibraryDropDestination? {
        val coordinator = LibraryDragCoordinator()
        val targetBounds = Rect(40f, 0f, 100f, 80f)
        coordinator.registerRail(Rect(0f, 0f, 120f, 100f))
        coordinator.registerShortcut("target", 0, kind, true, targetBounds, mirror)
        coordinator.start(
            subjectKey = "subject",
            positionInWindow = Offset(10f, 10f),
            payload = LibraryDragPayload.Books(identities),
            canRemove = false,
            libraryReorderSource = false,
        )
        coordinator.moveTo(Offset(60f, 10f))
        return coordinator.destination
    }
}
