// SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
// SPDX-License-Identifier: Apache-2.0
package org.tsuyomi.reader.engine

import java.security.MessageDigest
import java.time.Instant
import java.util.LinkedHashMap
import kotlin.math.roundToLong
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.locator.LocatorPrecision
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.sourcecontract.ReaderBlock
import org.tsuyomi.shared.sourcecontract.ReaderDocument
import org.tsuyomi.shared.sourcecontract.ReaderResourceRef
import org.tsuyomi.shared.sourcecontract.canonicalAnchorText
import org.tsuyomi.shared.sourcecontract.inlineSpans

enum class ReaderPresentation { SCROLL, PAGED, DUAL_PAGE }

/** Main-owner queue. Only a presentable head can be claimed; a late ready signal cannot claim its replacement. */
class ReaderSessionCoordinator(private val headChanged: (Command?) -> Unit = {}) {
    class Command internal constructor(val sequence: Long, val direction: Int, val seek: Int?)

    private val pending = ArrayDeque<Command>()
    private var sequence = 0L
    val head: Command? get() = pending.firstOrNull()
    val size: Int get() = pending.size

    private fun enqueue(command: Command): Command {
        pending.addLast(command)
        if (pending.size == 1) headChanged(command)
        return command
    }

    fun turn(direction: Int): Command {
        require(direction == -1 || direction == 1)
        return enqueue(Command(++sequence, direction, null))
    }

    fun seek(value: Int): Command {
        cancel()
        return enqueue(Command(++sequence, 0, value))
    }

    fun apply(command: Command): Boolean {
        if (head !== command) return false
        pending.removeFirst()
        headChanged(head)
        return true
    }

    fun fail(command: Command): Int {
        if (head !== command) return 0
        val dependents = pending.size - 1
        cancel()
        return dependents
    }

    fun cancel() {
        if (pending.isEmpty()) return
        pending.clear()
        headChanged(null)
    }
}

/** Exclusive boundary in the immutable source item's native projection. Ruby fragments never renumber other items. */
data class ReaderBoundary(val item: Int, val offset: Int = 0, val part: Int = 0) : Comparable<ReaderBoundary> {
    override fun compareTo(other: ReaderBoundary): Int = when {
        item != other.item -> item.compareTo(other.item)
        part != other.part -> part.compareTo(other.part)
        else -> offset.compareTo(other.offset)
    }
}

/** Only the contiguous prefix proves page numbers. A direct semantic window never extends it by inference. */
class ReaderPageIndex(private val end: ReaderBoundary) {
    private val boundaries = arrayListOf(ReaderBoundary(0))
    private var suffix: List<ReaderBoundary> = emptyList()
    val next: ReaderBoundary get() = boundaries.last()
    val complete: Boolean get() = next == end
    val size: Int get() = boundaries.lastIndex
    operator fun get(page: Int): ReaderBoundary = boundaries[page]

    fun append(boundary: ReaderBoundary) {
        check(boundary > next && boundary <= end)
        boundaries.add(boundary)
        if (suffix.isNotEmpty() && boundary >= suffix.first()) {
            val match = suffix.binarySearch(boundary)
            if (match >= 0) boundaries.addAll(suffix.subList(match + 1, suffix.size))
            if (match >= 0 || boundary >= suffix.last()) suffix = emptyList()
        }
    }

    fun pageAt(boundary: ReaderBoundary): Int? {
        if (boundary >= next) return null
        val match = boundaries.binarySearch(boundary)
        return if (match >= 0) match else -match - 2
    }

    fun invalidateFrom(item: Int, lastChangedItem: Int = item) {
        // The preceding page might now have room to pull this item back across the break.
        val index = pageAt(ReaderBoundary(item)) ?: size
        val reusable = pageAt(ReaderBoundary(lastChangedItem))?.plus(1) ?: boundaries.size
        suffix = boundaries.subList(reusable, boundaries.size).toList()
        val keep = if (boundaries[index] == ReaderBoundary(item)) (index - 1).coerceAtLeast(0) else index
        boundaries.subList(keep + 1, boundaries.size).clear()
    }
}

/** Host-owned distinct-unit direction commands, independent of selectable directory aliases. */
data class ReaderAdjacentNavigation(
    val previousAvailable: Boolean,
    val nextAvailable: Boolean,
    /** Opts a mounted bounded fragment into the host's existing adjacent scroll continuation. */
    val scrollContinuationEnabled: Boolean = false,
    val onNavigate: (forward: Boolean, landAtEnd: Boolean) -> Unit,
)

/**
 * Resolves the presentation that can be rendered in the current window without
 * rewriting the user's requested presentation. A narrow window temporarily
 * renders a requested dual page as a single paged surface; it automatically
 * becomes dual again once the window is eligible.
 */
fun effectiveReaderPresentation(
    requested: ReaderPresentation,
    dualPageEligible: Boolean,
): ReaderPresentation =
    if (requested == ReaderPresentation.DUAL_PAGE && !dualPageEligible) {
        ReaderPresentation.PAGED
    } else {
        requested
    }

data class ResolvedReaderPosition(
    val blockIndex: Int,
    val characterOffset: Int,
    val precision: LocatorPrecision,
    val locator: ReaderLocator,
)

/** One structured document and one semantic position shared by every compatible presentation. */
class ReaderDocumentSession(
    val document: ReaderDocument,
    initialLocator: ReaderLocator?,
    initialPresentation: ReaderPresentation,
) {
    val identity: DocumentIdentity = document.identity
    val documentRevision: String = document.identity.revision ?: "unversioned"
    val contentDigest: String by lazy(LazyThreadSafetyMode.NONE) { readerContentDigest(document) }

    private val blockCodePointLengths = IntArray(document.blocks.size) { index ->
        document.blocks[index].textLengthCodePoints()
    }
    private val cumulativeCodePoints = LongArray(document.blocks.size + 1).also { cumulative ->
        blockCodePointLengths.indices.forEach { index ->
            cumulative[index + 1] = cumulative[index] + blockCodePointLengths[index]
        }
    }
    private val totalCodePoints = cumulativeCodePoints.last()
    private val anchors = arrayOfNulls<String>(document.blocks.size)
    private fun digestAt(index: Int): String = anchors[index] ?: document.blocks[index].anchorDigest().also { anchors[index] = it }

    /** Shared SCROLL and incomplete STANDARD seek mapping. Decorations are not chapter characters. */
    fun chapterTarget(progress: Int): Pair<Int, Int> {
        val fraction = progress.coerceIn(0, 100) / 100.0
        if (totalCodePoints == 0L) return (document.blocks.lastIndex * fraction).roundToLong().toInt() to 0
        if (progress <= 0) return 0 to 0
        val offset = (totalCodePoints * fraction).toLong()
        var low = 0
        var high = document.blocks.lastIndex
        while (low < high) {
            val middle = (low + high + 1) / 2
            if (cumulativeCodePoints[middle] <= offset) low = middle else high = middle - 1
        }
        return low to (offset - cumulativeCodePoints[low]).toInt()
    }

    fun chapterFraction(index: Int, offset: Int): Double = if (totalCodePoints == 0L) {
        if (document.blocks.size == 1) 0.0 else index.toDouble() / document.blocks.lastIndex
    } else {
        (cumulativeCodePoints[index] + offset.coerceIn(0, blockCodePointLengths[index])).toDouble() / totalCodePoints
    }
    var presentation: ReaderPresentation = initialPresentation
        private set
    var position: ResolvedReaderPosition = resolve(initialLocator)
        private set

    fun switchPresentation(target: ReaderPresentation): ResolvedReaderPosition {
        presentation = target
        return position
    }

    /** Immediate semantic navigation; no animation, debounce, or renderer-specific offset. */
    fun navigateToBlock(blockIndex: Int, characterOffset: Int = 0, exact: Boolean = true): ResolvedReaderPosition {
        val boundedIndex = blockIndex.coerceIn(document.blocks.indices)
        val boundedOffset = characterOffset.coerceIn(0, blockCodePointLengths[boundedIndex])
        position = if (exact) exactPosition(boundedIndex, boundedOffset) else degradedAt(boundedIndex, boundedOffset)
        return position
    }

    /** Resolves a preview target without moving the durable semantic position. */
    fun previewPositionAtBlock(blockIndex: Int, characterOffset: Int = 0, exact: Boolean = true): ResolvedReaderPosition {
        val boundedIndex = blockIndex.coerceIn(document.blocks.indices)
        val boundedOffset = characterOffset.coerceIn(0, blockCodePointLengths[boundedIndex])
        return if (exact) exactPosition(boundedIndex, boundedOffset) else degradedAt(boundedIndex, boundedOffset)
    }

    fun navigateByBlock(delta: Int): ResolvedReaderPosition = navigateToBlock(position.blockIndex + delta)

    fun capture(capturedAt: Instant = Instant.now()): ReaderLocator = position.locator.copy(capturedAt = capturedAt)

    private fun resolve(candidate: ReaderLocator?): ResolvedReaderPosition {
        if (candidate == null || !candidate.document.namesSameDocumentAs(identity)) return degradedAt(0, 0)
        val blockIndex = candidate.blockId?.let { id ->
            document.blocks.indexOfFirst { it.semanticBlockId() == id || it.blockId == id }
        } ?: -1
        val digest = candidate.textAnchorDigest
        val offset = candidate.characterOffset
        if (blockIndex >= 0 && digest != null && digest == digestAt(blockIndex)) {
            if (offset != null && offset <= blockCodePointLengths[blockIndex]) return exactPosition(blockIndex, offset)
            return degradedInBlock(blockIndex, candidate)
        }
        if (digest != null) {
            val anchorIndex = document.blocks.indices.firstOrNull { digestAt(it) == digest } ?: -1
            if (anchorIndex >= 0) return degradedInBlock(anchorIndex, candidate)
        }
        if (blockIndex >= 0) return degradedInBlock(blockIndex, candidate)
        val progress = candidate.chapterProgress ?: return degradedAt(0, 0)
        if (totalCodePoints == 0L) {
            val fallbackIndex = (progress * (document.blocks.size - 1)).toInt().coerceIn(document.blocks.indices)
            return degradedAt(fallbackIndex, 0)
        }
        val target = codePointAtProgress(progress)
        val search = cumulativeCodePoints.binarySearch(target)
        val fallbackIndex = if (search >= 0) {
            search.coerceAtMost(document.blocks.lastIndex)
        } else {
            (-search - 2).coerceIn(document.blocks.indices)
        }
        val fallbackOffset = (target - cumulativeCodePoints[fallbackIndex])
            .coerceAtMost(blockCodePointLengths[fallbackIndex].toLong())
            .toInt()
        return degradedAt(fallbackIndex, fallbackOffset)
    }

    private fun degradedInBlock(index: Int, candidate: ReaderLocator): ResolvedReaderPosition {
        val offset = candidate.characterOffset ?: candidate.chapterProgress?.let { progress ->
            (codePointAtProgress(progress) - cumulativeCodePoints[index])
                .coerceIn(0L, blockCodePointLengths[index].toLong()).toInt()
        } ?: 0
        return degradedAt(index, offset)
    }

    // Recover a captured code-point boundary despite floating-point division/multiplication.
    private fun codePointAtProgress(progress: Double): Long = (progress * totalCodePoints).roundToLong()

    private fun exactPosition(index: Int, offset: Int): ResolvedReaderPosition = positionAt(
        index = index,
        offset = offset,
        precision = LocatorPrecision.EXACT,
        includeExactAnchor = true,
    )

    private fun degradedAt(index: Int, offset: Int): ResolvedReaderPosition = positionAt(
        index = index.coerceIn(document.blocks.indices),
        offset = offset.coerceAtLeast(0),
        precision = LocatorPrecision.DEGRADED,
        includeExactAnchor = false,
    )

    private fun positionAt(
        index: Int,
        offset: Int,
        precision: LocatorPrecision,
        includeExactAnchor: Boolean,
    ): ResolvedReaderPosition {
        val block = document.blocks[index]
        val boundedOffset = offset.coerceIn(0, blockCodePointLengths[index])
        val locator = ReaderLocator(
            document = identity,
            blockId = block.semanticBlockId(),
            textAnchorDigest = if (includeExactAnchor) digestAt(index) else null,
            characterOffset = boundedOffset.takeIf { includeExactAnchor },
            chapterProgress = chapterFraction(index, boundedOffset),
            capturedAt = Instant.now(),
        )
        return ResolvedReaderPosition(index, boundedOffset, precision, locator)
    }
}

/** Bounded LRU of neighboring structured documents; eviction never changes active progress. */
class ReaderDocumentCache(private val capacity: Int = 5) {
    private val documents = object : LinkedHashMap<String, ReaderDocument>(capacity, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ReaderDocument>?): Boolean = size > capacity
    }

    init {
        require(capacity in 1..16)
    }

    @Synchronized
    fun put(document: ReaderDocument) {
        documents[key(document.identity)] = document
    }

    @Synchronized
    fun get(identity: DocumentIdentity): ReaderDocument? = documents[key(identity)]

    @Synchronized
    fun size(): Int = documents.size

    private fun key(identity: DocumentIdentity): String = buildString {
        append(identity.book.storageKey.length).append(':').append(identity.book.storageKey)
        append(identity.contentId.encodeToByteArray().size).append(':').append(identity.contentId)
        val revision = identity.revision
        if (revision == null) append("-:") else append(revision.encodeToByteArray().size).append(':').append(revision)
    }
}

fun defaultReaderPresentation(isEInk: Boolean): ReaderPresentation =
    if (isEInk) ReaderPresentation.PAGED else ReaderPresentation.SCROLL

fun readerContentDigest(document: ReaderDocument): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.updateField(document.identity.book.storageKey)
    digest.updateField(document.identity.contentId)
    digest.updateField(document.identity.revision)
    digest.updateField(document.title)
    document.blocks.forEach { it.updateDigest(digest) }
    document.anchors.toSortedMap().forEach { (anchorId, target) ->
        digest.updateField(anchorId)
        digest.updateField(target.blockId)
        digest.updateField(target.codePointOffset.toString())
    }
    return digest.digest().toHexString()
}

/** Canonical typed-body digest for separately admitted forum decorations, without constructing a document/session. */
fun readerBodyDigest(blocks: List<ReaderBlock>): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.updateField(blocks.size.toString())
    blocks.forEach { it.updateDigest(digest) }
    return digest.digest().toHexString()
}

private fun ReaderBlock.updateDigest(digest: MessageDigest) {
    digest.updateField(when (this) {
        is ReaderBlock.Paragraph -> "paragraph"
        is ReaderBlock.Heading -> "heading"
        is ReaderBlock.Image -> "image"
        is ReaderBlock.Divider -> "divider"
        is ReaderBlock.Quote -> "quote"
        is ReaderBlock.Listing -> "list"
        is ReaderBlock.Note -> "note"
        is ReaderBlock.Table -> "table"
        is ReaderBlock.Post -> "post"
        is ReaderBlock.Unsupported -> "unsupported"
    })
    digest.updateField(blockId)
    digest.updateField(anchorId)
    digest.updateField(canonicalAnchorText())
    inlineSpans().forEach { span ->
        digest.updateField(span.startCodePoint.toString())
        digest.updateField(span.endCodePoint.toString())
        digest.updateField(span.kind.toString())
    }
    when (this) {
        is ReaderBlock.Paragraph -> digest.updateField(preformatted.toString())
        is ReaderBlock.Heading -> digest.updateField(level.toString())
        is ReaderBlock.Image -> {
            when (val ref = resource) {
                is ReaderResourceRef.RemoteHttps -> { digest.updateField("https"); digest.updateField(ref.url); digest.updateField(ref.purpose.name) }
                is ReaderResourceRef.Local -> {
                    digest.updateField("local"); digest.updateField(ref.publicationId); digest.updateField(ref.resourceId)
                    digest.updateField(ref.mimeType); digest.updateField(ref.sha256)
                }
            }
            digest.updateField(width?.toString()); digest.updateField(height?.toString())
            aspectRatio?.let { digest.updateField("aspectRatio"); digest.updateField(it.toString()) }
        }
        is ReaderBlock.Divider -> Unit
        is ReaderBlock.Quote -> digest.updateField(attribution)
        is ReaderBlock.Listing -> {
            digest.updateField(ordered.toString()); digest.updateField(start.toString())
            items.forEach { item -> digest.updateField(item.itemId); item.blocks.forEach { it.updateDigest(digest) } }
        }
        is ReaderBlock.Note -> {
            digest.updateField(noteId); digest.updateField(label); blocks.forEach { it.updateDigest(digest) }
        }
        is ReaderBlock.Table -> rows.forEach { row -> row.cells.forEach { cell ->
            digest.updateField(cell.text); digest.updateField(cell.header.toString())
            cell.spans.forEach { span -> digest.updateField("${span.startCodePoint}:${span.endCodePoint}:${span.kind}") }
        } }
        is ReaderBlock.Post -> {
            digest.updateField(postId); digest.updateField(authorId); digest.updateField(authorName); digest.updateField(floor?.toString())
            digest.updateField(createdAt); digest.updateField(replyToPostId); blocks.forEach { it.updateDigest(digest) }
        }
        is ReaderBlock.Unsupported -> digest.updateField(featureCode)
    }
}

private fun MessageDigest.updateField(value: String?) {
    if (value == null) {
        update(0xFF.toByte())
        return
    }
    val bytes = value.encodeToByteArray()
    update((bytes.size ushr 24).toByte())
    update((bytes.size ushr 16).toByte())
    update((bytes.size ushr 8).toByte())
    update(bytes.size.toByte())
    update(bytes)
}

internal fun ReaderBlock.semanticBlockId(): String = (this as? ReaderBlock.Post)?.postId ?: blockId

private fun ReaderBlock.anchorDigest(): String = MessageDigest.getInstance("SHA-256")
    .digest(canonicalAnchorText().encodeToByteArray())
    .toHexString()

private fun ReaderBlock.textLengthCodePoints(): Int {
    val text = canonicalAnchorText()
    return text.codePointCount(0, text.length)
}
