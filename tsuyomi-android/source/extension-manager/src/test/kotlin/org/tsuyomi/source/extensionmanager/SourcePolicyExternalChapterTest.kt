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
        suspend fun evidence(): SourcePolicyDirectoryEvidence {
            val built = SourceNetworkRequest("https://source.example/history", NetworkMethod.GET, decode = DecodeMode.UTF8, cache = NetworkCacheMode.NETWORK_ONLY)
            val context = requireNotNull(execution.builtContext(SourcePolicyNativeReadOperation.DIRECTORY, built, mapOf(SourcePolicyBindingName.BOOK_ID to "book")))
            return execution.admitDirectory("book", SourceDirectory(BookIdentity.Remote(projectionSource, "book"), listOf(chapter)),
                context, projectionResponse(built.url).copy(text = "No native directory HTML grammar"), lease) { it.admission() }
        }
    }
    @Test fun trustedDirectoryMembershipAllowsOpaqueAndCrossParentChapterUrls() = runBlocking {
        val h = Harness(); val evidence = h.evidence()
        val context = h.execution.directoryChapterContext("book", h.chapter, h.request, evidence, h.lease)
        assertEquals(h.request, context.request)
        assertEquals("chapter.read", context.rule.operation)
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
}
