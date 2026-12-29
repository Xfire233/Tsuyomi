// SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
// SPDX-License-Identifier: Apache-2.0
package org.tsuyomi.feature.reader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.core.ui.components.TsuyomiButton
import org.tsuyomi.core.ui.components.TsuyomiButtonStyle
import org.tsuyomi.core.ui.components.TsuyomiDialog
import org.tsuyomi.core.ui.components.TsuyomiMeasuredPager
import org.tsuyomi.core.ui.components.TsuyomiSwitchVisual
import org.tsuyomi.core.ui.theme.TsuyomiSpacing
import org.tsuyomi.reader.engine.ForumAdoptionOffer
import org.tsuyomi.reader.engine.forumRepliesContentId
import org.tsuyomi.reader.engine.ForumCatalogueState
import org.tsuyomi.reader.engine.ForumFailureKind
import org.tsuyomi.reader.engine.ForumImageFailure
import org.tsuyomi.reader.engine.ForumReaderFailure
import org.tsuyomi.reader.engine.ForumReaderState
import org.tsuyomi.reader.engine.ForumReadingUnit
import org.tsuyomi.shared.sourcecontract.forumOwnerContentId
import org.tsuyomi.reader.engine.ReaderAdjacentNavigation
import org.tsuyomi.shared.sourcecontract.ReaderNavigationCountUnit
import org.tsuyomi.shared.locator.LocatorPrecision
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.sourcecontract.ReaderDocument
import org.tsuyomi.shared.sourcecontract.ReaderNavigationTarget

/** A single immutable route projection and typed action sink; no source/transport or second renderer. */
data class ForumReaderBinding(val state: ForumReaderState, val onAction: (ForumReaderAction) -> Unit) {
    val navigationCountUnit: ReaderNavigationCountUnit get() = when {
        !ownerNavigationActive -> ReaderNavigationCountUnit.PAGE
        state.storyBoundary != null && state.capabilities.repliesMode -> ReaderNavigationCountUnit.ENTRY
        else -> ReaderNavigationCountUnit.CHAPTER
    }
}

private val ForumReaderBinding.ownerNavigationActive: Boolean
    get() = state.catalogueEnabled && state.acceptedCatalogue?.entries?.isNotEmpty() == true

/** A natural-end fallback is readable, but does not verify a missing declared chapter delimiter. */
fun ForumReaderBinding.chapterContentComplete(): Boolean = !state.rootOnly &&
    (state.unit as? ForumReadingUnit.OwnerChapter)?.span?.document?.kind != org.tsuyomi.shared.sourcecontract.ReaderDocumentKind.THREAD_PAGE

sealed interface ForumReaderAction {
    data class ControlsVisible(val visible: Boolean) : ForumReaderAction
    data class CatalogueEnabled(val enabled: Boolean) : ForumReaderAction
    data class RepliesEnabled(val enabled: Boolean) : ForumReaderAction
    data class OwnerHeaderVisible(val visible: Boolean) : ForumReaderAction
    data object RebuildCatalogue : ForumReaderAction
    data object Cancel : ForumReaderAction
    data object OfferAdoption : ForumReaderAction
    data class ConfirmAdoption(val offer: ForumAdoptionOffer) : ForumReaderAction
    data object DismissFailure : ForumReaderAction
    data object DismissAdoption : ForumReaderAction
    data class SelectPhysical(val entryId: String) : ForumReaderAction
    data class SelectOwner(val entryId: String) : ForumReaderAction
    data class SelectPost(val pid: String) : ForumReaderAction
    data object RetryBoundary : ForumReaderAction
    data class CacheOwnerChapter(val entryId: String) : ForumReaderAction
    data class Adjacent(val forward: Boolean, val landAtEnd: Boolean = false) : ForumReaderAction
    data object RequestTrailingReplies : ForumReaderAction
    data class ObservedLocator(val documentGeneration: Long, val document: ReaderDocument, val locator: ReaderLocator, val precision: LocatorPrecision) : ForumReaderAction
}

/** Reader navigation rows retain entry identity even when physical aliases share content. */
fun ForumReaderBinding.navigationTargets(physicalSectionTitle: String? = null, ownerSectionTitle: String? = null): List<ReaderNavigationTarget> {
    if (state.retired) return emptyList()
    if (!ownerNavigationActive) return state.navigation?.catalogueEntries?.sortedBy { it.order }?.map {
        ReaderNavigationTarget(it.entryId, it.label, sectionTitle = physicalSectionTitle)
    }.orEmpty()
    val owner = state.acceptedCatalogue?.entries.orEmpty().map {
        ReaderNavigationTarget(forumOwnerContentId(it.candidate.entryId), it.candidate.label, sectionTitle = ownerSectionTitle)
    }
    val replies = state.storyBoundary?.takeIf { state.capabilities.repliesMode }?.let {
        listOf(ReaderNavigationTarget(forumRepliesContentId(it.lease.threadId), "后续回复", sectionTitle = ownerSectionTitle))
    }.orEmpty()
    return owner + replies
}

fun ForumReaderBinding.currentNavigationId(): String = when (val unit = state.unit) {
    is ForumReadingUnit.Physical -> unit.selectedEntryId
    is ForumReadingUnit.OwnerChapter -> forumOwnerContentId(unit.entryId)
    is ForumReadingUnit.TrailingReplies -> forumRepliesContentId(unit.boundary.lease.threadId)
    null -> ""
}

fun ForumReaderBinding.select(target: ReaderNavigationTarget) {
    if (state.retired) return
    if (target.contentId == forumRepliesContentId(state.lease.threadId)) {
        onAction(ForumReaderAction.RequestTrailingReplies); return
    }
    val owner = state.acceptedCatalogue?.entries?.singleOrNull { forumOwnerContentId(it.candidate.entryId) == target.contentId }
    if (state.catalogueEnabled && owner != null) onAction(ForumReaderAction.SelectOwner(owner.candidate.entryId))
    else state.navigation?.entry(target.contentId)?.let { onAction(ForumReaderAction.SelectPhysical(it.entryId)) }
}

fun ForumReaderBinding.adjacentNavigation(): ReaderAdjacentNavigation {
    val unit = state.unit
    val physical = unit as? ForumReadingUnit.Physical
    val owner = unit as? ForumReadingUnit.OwnerChapter
    val entries = state.acceptedCatalogue?.entries.orEmpty()
    val ownerEntry = entries.firstOrNull { it.candidate.entryId == owner?.entryId }
    val tail = unit as? ForumReadingUnit.TrailingReplies
    val previous = when {
        tail != null -> true
        physical != null -> state.navigation?.adjacent(physical.selectedEntryId, false) != null
        else -> ownerEntry != null && entries.any { it.candidate.nextStartPid == ownerEntry.candidate.startPid }
    }
    val next = when {
        tail != null -> state.navigation?.canonical(tail.page + 1) != null
        state.storyEnded -> state.storyBoundary != null && state.capabilities.repliesMode
        physical != null -> state.navigation?.adjacent(physical.selectedEntryId, true) != null
        else -> ownerEntry?.candidate?.nextStartPid != null
    }
    val available = !state.retired && !state.rootOnly && !state.loading && !state.controlsVisible &&
        state.adoptionOffer == null && state.failure == null
    val activeTail = available && tail != null && state.repliesEnabled && state.capabilities.repliesMode &&
        tail.boundary == state.storyBoundary && tail.boundary.lease == state.lease && tail.page >= tail.boundary.physicalPage &&
        state.document?.kind == org.tsuyomi.shared.sourcecontract.ReaderDocumentKind.THREAD_PAGE &&
        state.document?.identity?.book == state.lease.book &&
        state.document?.identity?.contentId == forumRepliesContentId(state.lease.threadId)
    return ReaderAdjacentNavigation(available && previous, available && next,
        scrollContinuationEnabled = activeTail) { forward, landAtEnd ->
        onAction(ForumReaderAction.Adjacent(forward, landAtEnd))
    }
}

internal val ForumReaderBinding.supportsReplySetting: Boolean
    get() = !state.retired && state.capabilities.ownerMode && state.capabilities.repliesMode

@Composable
internal fun ForumReplySetting(binding: ForumReaderBinding) {
    val state = binding.state
    val physical = state.unit is ForumReadingUnit.Physical
    ForumToggle(
        label = stringResource(if (physical) R.string.reader_forum_replies else R.string.reader_forum_chapter_replies),
        checked = if (physical) state.repliesEnabled else state.showReplies,
        enabled = !state.loading,
    ) { binding.onAction(ForumReaderAction.RepliesEnabled(it)) }
}

@Composable
internal fun ForumReaderDirectoryControls(binding: ForumReaderBinding, onDismissDirectory: () -> Unit) {
    if (binding.state.retired || !binding.state.capabilities.ownerMode && !binding.state.rootOnly) return
    TsuyomiButton(
        text = stringResource(R.string.reader_forum_controls),
        onClick = { onDismissDirectory(); binding.onAction(ForumReaderAction.ControlsVisible(true)) },
        style = TsuyomiButtonStyle.TEXT,
    )
}

@Composable
internal fun ForumReaderDialogs(binding: ForumReaderBinding, sourceFailureOwnedExternally: Boolean, unfinishedTurns: Int) {
    val state = binding.state
    val controls = buildList {
        if (state.capabilities.ownerCatalogue) add(0)
        if (binding.supportsReplySetting) add(1)
        if (state.capabilities.ownerMode && state.unit !is ForumReadingUnit.TrailingReplies) add(2)
        if (state.capabilities.ownerCatalogue) add(3)
        if (state.adoptionAvailable) add(4)
        if (state.capabilities.ownerCatalogue && state.acceptedCatalogue != null && state.unit is ForumReadingUnit.OwnerChapter) add(5)
        if (state.storyEnded && state.capabilities.repliesMode) add(6)
        if (state.rootOnly) add(7)
    }
    if (state.controlsVisible && state.adoptionOffer == null && controls.isNotEmpty()) {
        val close = { binding.onAction(ForumReaderAction.ControlsVisible(false)) }
        TsuyomiDialog(
            title = stringResource(R.string.reader_forum_controls),
            onDismissRequest = close,
            confirmLabel = stringResource(R.string.reader_forum_done),
            onConfirm = close,
            body = {
                if (state.storyBoundary == null && !state.loading) Text(stringResource(R.string.reader_forum_boundary_unresolved))
                if (LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK) {
                    TsuyomiMeasuredPager(
                        itemCount = controls.size,
                        itemKey = { "forum-control:${controls[it]}" },
                        itemContent = { ForumControl(binding, controls[it]) },
                        modifier = Modifier.weight(1f, fill = false),
                        fillViewport = false,
                        verticalSpacing = TsuyomiSpacing.Sm,
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(TsuyomiSpacing.Sm)) {
                        controls.forEach { ForumControl(binding, it) }
                    }
                }
            },
        )
    }
    state.adoptionOffer?.let { offer ->
        TsuyomiDialog(
            title = stringResource(R.string.reader_forum_adopt_title),
            text = stringResource(R.string.reader_forum_adopt_text, offer.label),
            onDismissRequest = { binding.onAction(ForumReaderAction.DismissAdoption) },
            confirmLabel = stringResource(R.string.reader_forum_adopt_confirm),
            onConfirm = { binding.onAction(ForumReaderAction.ConfirmAdoption(offer)) },
            dismissLabel = stringResource(R.string.reader_forum_keep_physical),
        )
    }
    state.failure?.takeIf { !state.controlsVisible && state.adoptionOffer == null &&
        (!sourceFailureOwnedExternally || it.sourceFailure == null && state.adjacentTicket == null) }?.let { failure ->
        TsuyomiDialog(
            title = stringResource(R.string.reader_forum_failed),
            text = stringResource(forumFailureLabel(failure)) + if (unfinishedTurns > 0)
                "\n" + stringResource(R.string.reader_dropped_turns, unfinishedTurns) else "",
            onDismissRequest = { binding.onAction(ForumReaderAction.DismissFailure) },
            confirmLabel = stringResource(R.string.reader_forum_keep_current),
            onConfirm = { binding.onAction(ForumReaderAction.DismissFailure) },
        )
    }
}

@Composable
private fun ForumControl(binding: ForumReaderBinding, index: Int) {
    val state = binding.state
    when (index) {
        0 -> ForumToggle(stringResource(R.string.reader_forum_catalogue), state.catalogueEnabled, !state.loading) {
            binding.onAction(ForumReaderAction.CatalogueEnabled(it))
        }
        1 -> ForumReplySetting(binding)
        2 -> ForumToggle(stringResource(R.string.reader_forum_owner_header), state.ownerHeaderVisible, !state.loading) {
            binding.onAction(ForumReaderAction.OwnerHeaderVisible(it))
        }
        3 -> Column {
            val catalogue = state.catalogue
            Text(when (catalogue) {
                ForumCatalogueState.Disabled -> stringResource(R.string.reader_forum_physical)
                ForumCatalogueState.NoDirectory -> stringResource(R.string.reader_forum_no_directory)
                is ForumCatalogueState.Building -> stringResource(R.string.reader_forum_verifying, catalogue.verified, catalogue.total)
                is ForumCatalogueState.Complete -> stringResource(if (catalogue.retainedAfterFailure) R.string.reader_forum_retained else R.string.reader_forum_verified,
                    catalogue.catalogue.entries.size)
                is ForumCatalogueState.Failed -> stringResource(forumFailureLabel(catalogue.failure))
            })
            state.failure?.takeIf { catalogue !is ForumCatalogueState.Failed }?.let { Text(stringResource(forumFailureLabel(it))) }
            if (state.loading) TsuyomiButton(stringResource(android.R.string.cancel), { binding.onAction(ForumReaderAction.Cancel) }, style = TsuyomiButtonStyle.TEXT)
            else TsuyomiButton(stringResource(R.string.reader_forum_rebuild), { binding.onAction(ForumReaderAction.RebuildCatalogue) }, style = TsuyomiButtonStyle.SECONDARY)
        }
        4 -> if (state.catalogueEnabled && state.acceptedCatalogue != null && !state.repliesEnabled && state.unit is ForumReadingUnit.Physical) {
            TsuyomiButton(
                text = stringResource(R.string.reader_forum_adopt_confirm),
                onClick = {
                    binding.onAction(ForumReaderAction.ControlsVisible(false))
                    binding.onAction(ForumReaderAction.OfferAdoption)
                },
                enabled = !state.loading && state.locationPrecision == LocatorPrecision.EXACT,
            )
        }
        5 -> (state.unit as? ForumReadingUnit.OwnerChapter)?.takeIf { state.acceptedCatalogue != null }?.let { unit ->
            Column {
                if (unit.entryId in state.cachedOwnerEntries) Text(stringResource(R.string.reader_forum_cached_chapter))
                TsuyomiButton(text = stringResource(R.string.reader_forum_cache_chapter),
                    onClick = { binding.onAction(ForumReaderAction.CacheOwnerChapter(unit.entryId)) },
                    enabled = !state.loading, style = TsuyomiButtonStyle.SECONDARY)
            }
        }
        6 -> TsuyomiButton(stringResource(R.string.reader_forum_view_trailing_replies),
            { binding.onAction(ForumReaderAction.RequestTrailingReplies) }, enabled = !state.loading)
        7 -> TsuyomiButton(stringResource(R.string.reader_forum_retry_boundary),
            { binding.onAction(ForumReaderAction.RetryBoundary) }, enabled = !state.loading)
    }
}

@Composable
private fun ForumToggle(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
        .padding(horizontal = TsuyomiSpacing.Sm), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f).padding(end = TsuyomiSpacing.Sm))
        TsuyomiSwitchVisual(checked = checked, enabled = enabled)
    }
}

internal fun forumFailureLabel(failure: ForumReaderFailure, adjacent: Boolean = false): Int = when (failure.imageFailure) {
    ForumImageFailure.DECODE -> R.string.reader_forum_image_decode
    ForumImageFailure.TIMEOUT -> R.string.reader_forum_image_timeout
    ForumImageFailure.OFFLINE_MISSING -> R.string.reader_forum_image_missing
    ForumImageFailure.NOT_GRANTED -> R.string.reader_forum_image_permission
    ForumImageFailure.INVALID_REFERENCE -> R.string.reader_forum_image_reference
    ForumImageFailure.RESPONSE_REJECTED -> R.string.reader_forum_image_rejected
    ForumImageFailure.UNAVAILABLE -> R.string.reader_forum_image_unavailable
    null -> when (failure.kind) {
        ForumFailureKind.TRANSIENT -> if (adjacent) R.string.reader_forum_turn_unavailable else R.string.reader_forum_transient
        ForumFailureKind.STRUCTURAL -> R.string.reader_forum_structural
        ForumFailureKind.INCOMPLETE -> if (adjacent) R.string.reader_forum_turn_incomplete else R.string.reader_forum_incomplete
        ForumFailureKind.CAPPED -> when {
            failure.deadlineExceeded -> R.string.reader_forum_timeout
            adjacent -> R.string.reader_forum_turn_limit
            else -> R.string.reader_forum_capped
        }
        ForumFailureKind.OFFLINE_MISSING -> R.string.reader_forum_offline_missing
        ForumFailureKind.STALE -> R.string.reader_forum_stale
        ForumFailureKind.UPGRADE_REQUIRED -> R.string.reader_forum_upgrade_required
    }
}
