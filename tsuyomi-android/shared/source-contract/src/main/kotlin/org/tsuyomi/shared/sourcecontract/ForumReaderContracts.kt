// SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
// SPDX-License-Identifier: Apache-2.0
package org.tsuyomi.shared.sourcecontract

import org.tsuyomi.shared.model.BookIdentity

/** Stable host decoration slots never become document blocks or semantic progress identifiers. */
fun forumDecorationImageId(postId: String, signatureBlockId: String? = null): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    digest.update(postId.toByteArray(Charsets.UTF_8))
    digest.update(0.toByte())
    signatureBlockId?.let { digest.update(it.toByteArray(Charsets.UTF_8)) }
    val bytes = digest.digest()
    val prefix = if (signatureBlockId == null) "forum-avatar:" else "forum-signature:"
    val result = CharArray(prefix.length + bytes.size * 2)
    prefix.forEachIndexed { index, char -> result[index] = char }
    val alphabet = "0123456789abcdef"
    bytes.forEachIndexed { index, byte ->
        val value = byte.toInt() and 0xff
        result[prefix.length + index * 2] = alphabet[value ushr 4]
        result[prefix.length + index * 2 + 1] = alphabet[value and 0xf]
    }
    return result.concatToString()
}

/** Same opaque chapter identity in Detail, Reader navigation and retained semantic progress. */
fun forumOwnerContentId(entryId: String): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    val bytes = entryId.encodeToByteArray()
    digest.update(bytes.size.toString().encodeToByteArray())
    digest.update(0.toByte())
    digest.update(bytes)
    val hash = digest.digest()
    val prefix = "forum-owner:"
    val result = CharArray(prefix.length + hash.size * 2)
    prefix.forEachIndexed { index, char -> result[index] = char }
    val alphabet = "0123456789abcdef"
    hash.forEachIndexed { index, byte ->
        val value = byte.toInt() and 0xff
        result[prefix.length + index * 2] = alphabet[value ushr 4]
        result[prefix.length + index * 2 + 1] = alphabet[value and 0xf]
    }
    return result.concatToString()
}

/** Physical evidence is not a host-verified owner catalogue. These are source-neutral adapter DTOs. */
sealed interface ForumPageTarget {
    data class PhysicalPage(val page: Int) : ForumPageTarget {
        init { require(page in 1..1_000_000_000) }
    }
    data class Post(val pid: String) : ForumPageTarget {
        init { forumText(pid, 1024) }
    }
}

enum class ForumSelectionRole { CANONICAL, ALIAS }

data class ForumNavigationEntry(
    val entryId: String,
    val label: String,
    val contentId: String,
    val physicalPage: Int,
    val order: Int,
    val selectionRole: ForumSelectionRole,
    val postId: String? = null,
) {
    init {
        forumText(entryId, 1024); forumText(label, 4096); forumText(contentId, 1024)
        require(physicalPage in 1..1_000_000_000 && order in 0..1_000_000_000)
        postId?.let { forumText(it, 1024) }
    }
}

data class ForumThreadNavigation(
    val book: BookIdentity.Remote,
    val threadId: String,
    val revision: String,
    val catalogueEntries: List<ForumNavigationEntry>,
) {
    init {
        forumText(threadId, 1024); forumText(revision, 256)
        require(catalogueEntries.size in 1..100_000)
        require(catalogueEntries.map { it.entryId }.toSet().size == catalogueEntries.size)
        val pages = catalogueEntries.groupBy { it.physicalPage }
        require(pages.values.all { entries ->
            entries.count { it.selectionRole == ForumSelectionRole.CANONICAL } <= 1 &&
                entries.all { it.contentId == entries.first().contentId }
        })
        val contentIds = HashSet<String>(pages.size)
        require(pages.values.all { contentIds.add(it.first().contentId) }) { "Different physical pages must not share document identity" }
    }

    fun entry(entryId: String): ForumNavigationEntry? = catalogueEntries.firstOrNull { it.entryId == entryId }

    fun canonical(page: Int): ForumNavigationEntry? {
        val entries = catalogueEntries.filter { it.physicalPage == page }.sortedBy { it.order }
        return entries.firstOrNull { it.selectionRole == ForumSelectionRole.CANONICAL } ?: entries.firstOrNull()
    }

    /** Direct aliases stay selectable; direction commands visit each physical page once. */
    fun adjacent(entryId: String, forward: Boolean): ForumNavigationEntry? {
        val selected = entry(entryId) ?: return null
        val pages = catalogueEntries.sortedBy { it.order }.distinctBy { it.physicalPage }
        val index = pages.indexOfFirst { it.physicalPage == selected.physicalPage }
        val next = pages.getOrNull(index + if (forward) 1 else -1) ?: return null
        return canonical(next.physicalPage)
    }
}

data class ForumCatalogueCandidate(
    val entryId: String,
    val label: String,
    val startPid: String,
    val provenancePostId: String,
    val displayOrder: Int,
    val nextStartPid: String? = null,
) {
    init {
        forumText(entryId, 1024); forumText(label, 512); forumText(startPid, 1024)
        forumText(provenancePostId, 1024); require(displayOrder in 0..1_000_000_000)
        nextStartPid?.let { forumText(it, 1024); require(it != startPid) }
    }
}

/** Source-owned scalar catalogue provenance; native code validates normalized identity, not website bodies. */
enum class ForumCatalogueSourceKind(val wireValue: String) {
    FIRST("first"), LISTED_SECOND("listedSecond"), DECLARED_FLOOR_TWO("declaredFloorTwo"),
}

data class ForumCatalogueSource(
    val kind: ForumCatalogueSourceKind,
    val postId: String,
    val authorId: String,
    val listedIndex: Int,
    val floor: Int?,
) {
    init {
        forumText(postId, 1024); forumText(authorId, 1024)
        require(listedIndex in 0..1999 && (floor == null || floor in 1..1_000_000_000))
        require(when (kind) {
            ForumCatalogueSourceKind.FIRST -> listedIndex == 0 && (floor == null || floor == 1)
            ForumCatalogueSourceKind.LISTED_SECOND -> listedIndex == 1 && floor != 2
            ForumCatalogueSourceKind.DECLARED_FLOOR_TWO -> floor == 2
        })
    }
}

data class ForumPostPresentation(
    val postId: String,
    val avatarUrl: String?,
    val signature: List<ReaderBlock>?,
    val avatarPurpose: MediaPurpose = MediaPurpose.SOURCE_AUTHENTICATED,
) {
    init {
        forumText(postId, 1024)
        avatarUrl?.let { ReaderResourceRef.RemoteHttps(it) }
        signature?.let { require(it.size in 1..96 && it.none { block -> block is ReaderBlock.Post }) }
    }
}

sealed interface ForumCoverEvidence {
    data class Present(val url: String, val postId: String,
        val purpose: MediaPurpose = MediaPurpose.SOURCE_AUTHENTICATED) : ForumCoverEvidence {
        init { ReaderResourceRef.RemoteHttps(url); forumText(postId, 1024) }
    }
    data object Absent : ForumCoverEvidence
    data object Unresolved : ForumCoverEvidence
}

/** SDK has already admitted raw JSON (4 MiB/398); embedded Reader keeps 50k/96/390. */
data class ForumPageResult(
    val book: BookIdentity.Remote,
    val threadId: String,
    val physicalPage: Int,
    val ownerId: String,
    val pageComplete: Boolean,
    val nextPhysicalPage: Int?,
    val threadEnd: Boolean,
    val document: ReaderDocument,
    val navigation: ForumThreadNavigation,
    val postPresentation: List<ForumPostPresentation>,
    val candidates: List<ForumCatalogueCandidate>,
    val candidatesComplete: Boolean,
    val catalogueSource: ForumCatalogueSource?,
    val coverEvidence: ForumCoverEvidence,
    val normalizedBytes: Int,
    val catalogueBoundariesAvailable: Boolean = false,
    val postOrder: List<String>? = null,
) {
    /** Source-owned chapter/story order; physical display keeps [document]'s listed order. */
    val chronologicalPosts: List<ReaderBlock> = postOrder?.let { order ->
        val posts = document.blocks.associateBy { (it as ReaderBlock.Post).postId }
        require(order.size in 1..2000 && order.size == document.blocks.size && posts.size == order.size)
        val seen = HashSet<String>(order.size)
        order.map { pid -> require(seen.add(pid)); requireNotNull(posts[pid]) }
    } ?: document.blocks

    init {
        forumText(threadId, 1024); forumText(ownerId, 1024)
        require(physicalPage in 1..1_000_000_000 && normalizedBytes in 1..4 * 1024 * 1024)
        require(nextPhysicalPage == null || nextPhysicalPage > physicalPage)
        require(!threadEnd || pageComplete && nextPhysicalPage == null)
        require(!pageComplete || threadEnd || nextPhysicalPage != null)
        require(candidates.size <= if (catalogueSource != null) 4096 else 256)
        require(postPresentation.size <= 2000)
        require(candidates.map { it.entryId }.toSet().size == candidates.size)
        require(candidates.map { it.startPid }.toSet().size == candidates.size)
        require(candidates.map { it.displayOrder }.toSet().size == candidates.size)
        require(postPresentation.map { it.postId }.toSet().size == postPresentation.size)
        catalogueSource?.let { source ->
            require(physicalPage == 1 && candidates.isNotEmpty() && source.authorId == ownerId)
            require(candidates.all { it.provenancePostId == source.postId })
        }
    }
}

enum class ForumStoryBoundaryKind { EXPLICIT_END, LAST_OWNER }

/** Full-thread evidence, never the last owner observed in a loaded physical page. */
data class ForumStoryBoundary(
    val lease: ForumSourceLease,
    val endPid: String,
    val physicalPage: Int,
    val kind: ForumStoryBoundaryKind,
) {
    init { forumText(endPid, 1024); require(physicalPage in 1..1_000_000_000) }
}

/** No credentials are exposed; revisions/fingerprints are host-created opaque invalidation bindings. */
data class ForumSourceLease(
    val book: BookIdentity.Remote,
    val threadId: String,
    val packageRevision: String,
    val grantRevision: String,
    val credentialRevision: String,
    val sourceFingerprint: String,
    val navigationRevision: String,
    val ownerId: String,
    val verifierVersion: Int = 1,
) {
    init {
        listOf(threadId, packageRevision, grantRevision, credentialRevision, navigationRevision, ownerId).forEach {
            forumText(it, 1024)
        }
        require(sourceFingerprint.matches(Regex("^[a-f0-9]{64}$")))
        // Historical leases remain decodable; the installed source admits only its current verifier.
        require(verifierVersion in 1..3)
    }
}

data class ForumReaderLimits(
    val candidateStarts: Int = 256,
    val cataloguePages: Int = 256,
    val spanPages: Int = 128,
    val posts: Int = 2000,
    val normalizedBytes: Int = 16 * 1024 * 1024,
    val deadlineMillis: Long = 120_000,
) {
    init {
        require(candidateStarts in 1..4096 && cataloguePages in 1..256 && spanPages in 1..128)
        require(posts in 1..2000 && normalizedBytes in 1..16 * 1024 * 1024 && deadlineMillis in 1..120_000)
    }
}

/** Supplied only from the captured authenticated policy/effective grant, never from source name or body shape. */
data class ForumReaderCapabilities(val ownerMode: Boolean, val repliesMode: Boolean, val ownerCatalogue: Boolean) {
    init { require(ownerMode || repliesMode); require(!ownerCatalogue || ownerMode) }
}

/** Closed producer outcomes that must not collapse into an empty catalogue or generic network failure. */
enum class ForumEvidenceFailureKind { TRANSIENT, STRUCTURAL, INCOMPLETE, CAPPED }
class ForumEvidenceException(val kind: ForumEvidenceFailureKind) : RuntimeException(kind.name)

/** One host logical read; online subcalls and derived cache publication retain this authority. */
interface ForumReaderOperation {
    suspend fun admit()
    /** Activate only for actual transport, including ancillary media from an otherwise cached page. */
    suspend fun admitNetwork()
    suspend fun commit(action: suspend () -> Unit)
    /** Inside [commit], run the final non-suspending check and state mutation under the host's exact publication authority. */
    fun publish(action: () -> Unit)
}

/** Implemented by the app using its captured SDK operation; PID loads use the bounded staged two-GET path. */
interface ForumReaderSource {
    val capabilities: ForumReaderCapabilities
    val limits: ForumReaderLimits
    fun isCurrent(lease: ForumSourceLease): Boolean
    /** Capture before operation queues; local/cache-only use does not itself authorize or start HTTP. */
    suspend fun captureOperation(): ForumReaderOperation
    /** Bound the complete staged load by this remaining whole-operation budget; exhaustion is CAPPED, not empty. */
    suspend fun load(target: ForumPageTarget, offlineOnly: Boolean, remainingMillis: Long, operation: ForumReaderOperation): ForumPageResult
    /** Owner evidence stays independent; invoke the unique complete same-lease PID lookup on the caller's owner context. */
    suspend fun resolveStoryBoundary(lease: ForumSourceLease, remainingMillis: Long, operation: ForumReaderOperation,
        admittedPostPage: suspend (String) -> Int?): ForumStoryBoundary?
    /** Resolve identity/page without decoding physical content, so an unconfirmed tail target cannot fetch its body. */
    suspend fun resolvePostPage(pid: String, remainingMillis: Long, operation: ForumReaderOperation): Int
    /** Public media uses anonymous transport; authenticated media retains its source credential scope. */
    fun isMediaGranted(url: String, purpose: MediaPurpose = MediaPurpose.SOURCE_AUTHENTICATED): Boolean
}

private fun forumText(value: String, max: Int) {
    require(value.isNotBlank() && value.codePointCount(0, value.length) <= max)
    require(value.none { it.isISOControl() } && value.encodeToByteArray().size <= max * 4)
    var index = 0
    while (index < value.length) {
        val char = value[index++]
        if (Character.isHighSurrogate(char)) {
            require(index < value.length && Character.isLowSurrogate(value[index++]))
        } else require(!Character.isLowSurrogate(char))
    }
}
