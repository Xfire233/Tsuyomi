/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.*

class SourcePolicyExternalChapterTest {
    private class Harness {
        val pkg = projectionPackage()
        val execution = SourcePolicyReadExecution(pkg.sourcePolicy)
        var live = true
        val lease = SourceReadLease(projectionSource, pkg.packageSha256, requireNotNull(pkg.effectiveGrantFingerprint), 1, 1, "authority") {
            if (!live) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        }
        val chapter = SourceChapter("opaque", "Chapter", "https://source.example/unrelated/tree/content?id=42")
        val request = SourceNetworkRequest(chapter.url, NetworkMethod.GET, decode = DecodeMode.UTF8, cache = NetworkCacheMode.NETWORK_ONLY)
        fun directory(complete: Boolean) = SourceDirectory(BookIdentity.Remote(projectionSource, "book"), listOf(chapter), complete = complete)
        suspend fun evidence(observed: SourceDirectory = directory(complete = true)): SourcePolicyDirectoryEvidence {
            val built = SourceNetworkRequest("https://source.example/history", NetworkMethod.GET, decode = DecodeMode.UTF8, cache = NetworkCacheMode.NETWORK_ONLY)
            val context = requireNotNull(execution.builtContext(SourcePolicyNativeReadOperation.DIRECTORY, built, mapOf(SourcePolicyBindingName.BOOK_ID to "book")))
            return execution.admitDirectory("book", observed,
                context, projectionResponse(built.url).copy(text = "No native directory HTML grammar"), lease) { it.admission() }
        }
    }
    @Test fun trustedDirectoryMembershipAllowsOpaqueAndCrossParentChapterUrls() = runBlocking {
        val h = Harness(); val evidence = h.evidence()
        val context = h.execution.directoryChapterContext("book", h.chapter, h.request, evidence, h.lease)
        assertEquals(h.request, context.request)
        assertEquals("chapter.read", context.rule.operation)
    }

    @Test fun partialProofAdmitsKnownReadingButNeitherHistoryMatchNorAbsence() = runBlocking {
        val h = Harness()
        val directory = h.directory(complete = false)
        val evidence = h.evidence(directory)
        val known = SourceHistoryChapterV1(h.chapter.chapterId, h.chapter.title, h.chapter.url)
        val absent = SourceHistoryChapterV1("unseen", "Unseen chapter", h.chapter.url + "&other=1")
        val context = h.execution.directoryChapterContext("book", h.chapter, h.request, evidence, h.lease)
        assertEquals(h.request, context.request)
        suspend fun incomplete(action: suspend () -> Unit) {
            try {
                action()
                throw AssertionError("Partial directory admitted as History evidence")
            } catch (failure: SourceProjectionException) {
                assertEquals(SourceFailureCodeV1.INCOMPLETE, failure.code)
            }
        }
        incomplete { h.execution.matchesDirectoryHistoryChapter("book", known, h.chapter, evidence, h.lease) }
        incomplete { h.execution.admitHistoryChapterAbsence("book", absent, directory, evidence, h.lease) }
        incomplete {
            h.execution.admitHistoryChapterAbsence("book", absent, directory.copy(complete = true), evidence, h.lease)
        }
        val complete = directory.copy(complete = true)
        val completeEvidence = h.evidence(complete)
        assertTrue(h.execution.matchesDirectoryHistoryChapter("book", known, h.chapter, completeEvidence, h.lease))
        h.execution.admitHistoryChapterAbsence("book", absent, complete, completeEvidence, h.lease)
        incomplete { h.execution.admitHistoryChapterAbsence("book", absent, directory, completeEvidence, h.lease) }
    }

    @Test fun rangeOnlyDirectoryCannotProveExactHistoryAbsence() = runBlocking {
        val h = Harness()
        val directory = h.directory(complete = true).copy(chapters = emptyList(), unavailableChapterRanges = listOf(1..238))
        val evidence = h.evidence(directory)
        val prior = SourceHistoryChapterV1(h.chapter.chapterId, h.chapter.title, h.chapter.url)
        val failure = assertThrows(SourceProjectionException::class.java) {
            runBlocking { h.execution.admitHistoryChapterAbsence("book", prior, directory, evidence, h.lease) }
        }
        assertEquals(SourceFailureCodeV1.INCOMPLETE, failure.code)
    }

    @Test fun unlistedChapterOrBorrowedBookCannotAcquireExactReadContext() = runBlocking {
        val h = Harness(); val evidence = h.evidence()
        for ((book, chapter) in listOf("other" to h.chapter, "book" to h.chapter.copy(chapterId = "unlisted"),
            "book" to h.chapter.copy(url = h.chapter.url + "&other=1"))) {
            assertThrows(Exception::class.java) { runBlocking { h.execution.directoryChapterContext(book, chapter, h.request, evidence, h.lease) } }
        }
    }
    @Test fun producerBuiltRequestCannotChangeAdmittedDirectoryUrl() = runBlocking<Unit> {
        val h = Harness(); val evidence = h.evidence()
        assertThrows(Exception::class.java) { runBlocking {
            h.execution.directoryChapterContext("book", h.chapter, h.request.copy(url = "https://source.example/foreign"), evidence, h.lease)
        } }
    }
    @Test fun retirementAfterDirectoryReadPreventsChapterAndMediaReuse() = runBlocking<Unit> {
        val h = Harness(); val evidence = h.evidence(); h.live = false
        assertThrows(SourceProjectionException::class.java) { runBlocking { h.execution.directoryChapterContext("book", h.chapter, h.request, evidence, h.lease) } }
    }
    @Test fun completedChapterResponseCannotClaimAnotherDestination() = runBlocking<Unit> {
        val h = Harness(); val evidence = h.evidence()
        val context = h.execution.directoryChapterContext("book", h.chapter, h.request, evidence, h.lease)
        assertThrows(IllegalArgumentException::class.java) { runBlocking {
            h.execution.admitDirectoryChapterResponse(evidence, h.lease, context, projectionResponse("https://source.example/foreign"))
        } }
    }

    @Test fun persistedDirectoryProofAdmitsValidChaptersAndRejectsNonGrantedOriginOrWrongBook() = runBlocking<Unit> {
        val h = Harness()
        val persisted = h.directory(complete = true)
        val evidence = h.execution.admitPersistedDirectoryProof("book", persisted, h.lease) { it.admission() }
        val context = h.execution.directoryChapterContext("book", h.chapter, h.request, evidence, h.lease)
        assertEquals(h.request, context.request)

        val historyMatchFailure = runCatching {
            runBlocking {
                h.execution.matchesDirectoryHistoryChapter(
                    "book",
                    SourceHistoryChapterV1("opaque", "Chapter", h.chapter.url),
                    h.chapter,
                    evidence,
                    h.lease,
                )
            }
        }.exceptionOrNull() as? SourceProjectionException
        assertEquals(SourceFailureCodeV1.INCOMPLETE, historyMatchFailure?.code)

        val historyAbsenceFailure = runCatching {
            runBlocking {
                h.execution.admitHistoryChapterAbsence(
                    "book",
                    SourceHistoryChapterV1("missing", "Missing", h.chapter.url),
                    persisted,
                    evidence,
                    h.lease,
                )
            }
        }.exceptionOrNull() as? SourceProjectionException
        assertEquals(SourceFailureCodeV1.INCOMPLETE, historyAbsenceFailure?.code)

        val evilUrlChapter = h.chapter.copy(url = "https://evil.example/ch1")
        val evilDir = SourceDirectory(BookIdentity.Remote(projectionSource, "book"), listOf(evilUrlChapter), complete = true)
        assertThrows(Exception::class.java) {
            runBlocking { h.execution.admitPersistedDirectoryProof("book", evilDir, h.lease) { it.admission() } }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { h.execution.admitPersistedDirectoryProof("other-book", persisted, h.lease) { it.admission() } }
        }
    }
}
