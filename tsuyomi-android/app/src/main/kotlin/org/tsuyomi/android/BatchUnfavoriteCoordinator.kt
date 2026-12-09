/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.tsuyomi.feature.library.BatchUnfavoriteEligibility
import org.tsuyomi.feature.library.BatchUnfavoriteReport
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.SourceBookSummary

internal data class BatchUnfavoriteItem(
    val identity: BookIdentity.Remote,
    val title: String,
    val summary: SourceBookSummary,
)

/** Fixed, wholly eligible same-source same-account snapshot captured before local removal. */
internal data class BatchUnfavoritePlan(
    val sourceId: String,
    val sourceName: String,
    val accountLabel: String?,
    val durableOwner: String,
    val ownerGeneration: String,
    val packageSha256: String,
    val effectiveGrantFingerprint: String,
    val initialSessionRevision: String,
    val books: List<BatchUnfavoriteItem>,
) {
    init {
        require(books.isNotEmpty()) { "Batch unfavorite plan requires at least one book" }
        require(books.all { it.identity.sourceId == sourceId }) { "Batch unfavorite plan must target one source" }
    }

    fun toEligibility(): BatchUnfavoriteEligibility = BatchUnfavoriteEligibility(
        sourceId = sourceId,
        sourceName = sourceName,
        accountLabel = accountLabel,
        count = books.size,
    )
}

internal data class BatchSessionSnapshot(
    val durableOwner: String,
    val ownerGeneration: String,
    val packageSha256: String,
    val effectiveGrantFingerprint: String,
    val sourceEnabled: Boolean,
    val sessionRevision: String,
)

internal sealed interface BatchRemoteRemoveStep {
    /**
     * Independent readback proved this book is removed on the website.
     * [postWriteSessionRevision] is the exact credential storage revision produced by this batch step.
     */
    data class Confirmed(val postWriteSessionRevision: String) : BatchRemoteRemoveStep

    /** Write was accepted or readback was interrupted/ambiguous; never auto-retry. */
    data class Unresolved(val reason: String? = null) : BatchRemoteRemoveStep

    /** Rejected, unavailable, or cancelled before server acceptance. */
    data class NotAttempted(val reason: String? = null) : BatchRemoteRemoveStep
}

internal data class BatchUnfavoriteExecution(
    val report: BatchUnfavoriteReport,
    val ownerSwitched: Boolean,
    val localFailed: Boolean = false,
)

/**
 * Serial, foreground D8 batch unfavorite executor shared by modern and legacy source paths.
 *
 * Local removal always preserves its own contract independently of website permission loss.
 * Each remote REMOVE executes only after verifying exact owner/package/grant continuity and
 * attributable session evolution from this batch's own prior verified step.
 */
internal suspend fun executeBatchUnfavorite(
    plan: BatchUnfavoritePlan,
    executeLocalRemoval: suspend (List<BatchUnfavoriteItem>) -> List<String>?,
    readSession: suspend (String) -> BatchSessionSnapshot?,
    removeOne: suspend (item: BatchUnfavoriteItem, expectedSessionRevision: String) -> BatchRemoteRemoveStep,
    classifyCancelled: (suspend (BatchUnfavoriteItem) -> Boolean)? = null,
    onCancelledReport: (suspend (BatchUnfavoriteExecution) -> Unit)? = null,
): BatchUnfavoriteExecution {
    val localProcessed = executeLocalRemoval(plan.books) ?: return BatchUnfavoriteExecution(
        report = BatchUnfavoriteReport(
            sourceId = plan.sourceId,
            sourceName = plan.sourceName,
            durableOwner = plan.durableOwner,
            ownerGeneration = plan.ownerGeneration,
            localProcessed = emptyList(),
            remoteConfirmed = emptyList(),
            remoteUnresolved = emptyList(),
            notAttempted = plan.books.map(BatchUnfavoriteItem::title),
            stopReason = null,
        ),
        ownerSwitched = false,
        localFailed = true,
    )
    val confirmed = mutableListOf<String>()
    val unresolved = mutableListOf<String>()
    val notAttempted = mutableListOf<String>()
    var stopReason: String? = null
    var ownerSwitched = false
    var expectedSessionRevision = plan.initialSessionRevision

    for (index in plan.books.indices) {
        val item = plan.books[index]
        val remaining = plan.books.subList(index, plan.books.size).map(BatchUnfavoriteItem::title)
        val snap = readSession(plan.sourceId)
        if (snap == null) {
            notAttempted.addAll(remaining)
            stopReason = "来源或登录状态不可用，已停止剩余网站取消收藏。"
            break
        }
        if (snap.durableOwner != plan.durableOwner || snap.ownerGeneration != plan.ownerGeneration) {
            ownerSwitched = true
            notAttempted.addAll(remaining)
            stopReason = "账号已切换，已停止剩余网站取消收藏。"
            break
        }
        if (!snap.sourceEnabled ||
            snap.packageSha256 != plan.packageSha256 ||
            snap.effectiveGrantFingerprint != plan.effectiveGrantFingerprint
        ) {
            notAttempted.addAll(remaining)
            stopReason = "来源状态或权限已变化，已停止剩余网站取消收藏。"
            break
        }
        if (snap.sessionRevision != expectedSessionRevision) {
            notAttempted.addAll(remaining)
            stopReason = "检测到外部会话变化，已停止剩余网站取消收藏。"
            break
        }

        val step = try {
            removeOne(item, expectedSessionRevision)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                val currentUnresolved = runCatching { classifyCancelled?.invoke(item) == true }.getOrDefault(false)
                if (currentUnresolved) {
                    unresolved += item.title
                    if (index + 1 < plan.books.size) {
                        notAttempted.addAll(plan.books.subList(index + 1, plan.books.size).map(BatchUnfavoriteItem::title))
                    }
                } else {
                    notAttempted.addAll(remaining)
                }
                stopReason = "操作已取消，已停止剩余网站取消收藏。"
                val cancelSnap = runCatching { readSession(plan.sourceId) }.getOrNull()
                val cancelOwnerSwitched = ownerSwitched || cancelSnap == null ||
                    cancelSnap.durableOwner != plan.durableOwner ||
                    cancelSnap.ownerGeneration != plan.ownerGeneration
                onCancelledReport?.invoke(
                    BatchUnfavoriteExecution(
                        report = BatchUnfavoriteReport(
                            sourceId = plan.sourceId,
                            sourceName = plan.sourceName,
                            durableOwner = plan.durableOwner,
                            ownerGeneration = plan.ownerGeneration,
                            localProcessed = localProcessed,
                            remoteConfirmed = confirmed.toList(),
                            remoteUnresolved = unresolved.toList(),
                            notAttempted = notAttempted.toList(),
                            stopReason = stopReason,
                        ),
                        ownerSwitched = cancelOwnerSwitched,
                    ),
                )
            }
            throw cancelled
        }

        when (step) {
            is BatchRemoteRemoveStep.Confirmed -> {
                confirmed += item.title
                val after = readSession(plan.sourceId)
                if (after != null && (after.durableOwner != plan.durableOwner || after.ownerGeneration != plan.ownerGeneration)) {
                    ownerSwitched = true
                    if (index + 1 < plan.books.size) {
                        notAttempted.addAll(plan.books.subList(index + 1, plan.books.size).map(BatchUnfavoriteItem::title))
                    }
                    stopReason = "账号已切换，已停止剩余网站取消收藏。"
                    break
                }
                // Advance only to the revision attributable to this verified batch write.
                expectedSessionRevision = step.postWriteSessionRevision
            }
            is BatchRemoteRemoveStep.Unresolved -> {
                unresolved += item.title
                if (index + 1 < plan.books.size) {
                    notAttempted.addAll(plan.books.subList(index + 1, plan.books.size).map(BatchUnfavoriteItem::title))
                }
                stopReason = step.reason ?: "存在待核对的取消收藏请求，已停止后续写入且不会自动重发。"
                break
            }
            is BatchRemoteRemoveStep.NotAttempted -> {
                notAttempted.addAll(remaining)
                stopReason = step.reason ?: "写入未受理，已停止剩余网站取消收藏。"
                break
            }
        }
    }

    if (!ownerSwitched) {
        val finalSnap = readSession(plan.sourceId)
        if (finalSnap == null || finalSnap.durableOwner != plan.durableOwner || finalSnap.ownerGeneration != plan.ownerGeneration) {
            ownerSwitched = true
        }
    }

    return BatchUnfavoriteExecution(
        report = BatchUnfavoriteReport(
            sourceId = plan.sourceId,
            sourceName = plan.sourceName,
            durableOwner = plan.durableOwner,
            ownerGeneration = plan.ownerGeneration,
            localProcessed = localProcessed,
            remoteConfirmed = confirmed,
            remoteUnresolved = unresolved,
            notAttempted = notAttempted,
            stopReason = stopReason,
        ),
        ownerSwitched = ownerSwitched,
    )
}
