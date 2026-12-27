/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.feature.book

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.tsuyomi.core.ui.components.TsuyomiDialog
import org.tsuyomi.core.ui.components.TsuyomiMenuItem
import org.tsuyomi.core.ui.components.TsuyomiTextField
import org.tsuyomi.core.ui.icons.TsuyomiIcons

/** One independently selectable local manual-collection destination. */
data class DetailCollectionDestination(
    val id: String,
    val label: String,
    val selected: Boolean,
)

/** Both Detail routes use the same action order, keys and checked-state projection. */
class BookDestinationMenu(
    private val readLater: Boolean?,
    internal val collections: List<DetailCollectionDestination>,
    private val onToggleReadLater: (Boolean) -> Unit,
    private val onToggleCollection: (String) -> Unit,
    private val onCreateCollection: () -> Unit,
    internal val website: List<WebsiteAction> = emptyList(),
    internal val refresh: WebsiteAction? = null,
) {
    class WebsiteAction(
        val key: String,
        val label: String,
        val selected: Boolean? = null,
        val onClick: () -> Unit,
    )

    internal val createIndex = 1 + website.size + if (refresh == null) 0 else 1

    @Composable
    fun Item(index: Int, dismiss: () -> Unit) {
        fun invoke(action: () -> Unit) {
            dismiss()
            action()
        }
        when {
            index == 0 -> {
                val description = stringResource(
                    when (readLater) {
                        null -> R.string.book_read_later_loading
                        true -> R.string.book_read_later_selected
                        false -> R.string.book_read_later_unselected
                    },
                )
                TsuyomiMenuItem(
                    label = stringResource(R.string.book_read_later),
                    maxLines = Int.MAX_VALUE,
                    leadingIcon = if (readLater == true) TsuyomiIcons.Bookmark else TsuyomiIcons.BookmarkOutline,
                    enabled = readLater != null,
                    selected = readLater == true,
                    modifier = Modifier.testTag("detail-read-later-action").semantics {
                        stateDescription = description
                    },
                    onClick = { if (readLater != null) invoke { onToggleReadLater(!readLater) } },
                )
            }
            index <= website.size -> {
                val action = website[index - 1]
                val tag = when {
                    action.key == "flat" -> Modifier.testTag("detail-apply-website-destination")
                    action.selected == true -> Modifier.testTag("detail-selected-website-destination")
                    else -> Modifier
                }
                TsuyomiMenuItem(
                    label = action.label,
                    maxLines = Int.MAX_VALUE,
                    leadingIcon = TsuyomiIcons.Mirror,
                    selected = action.selected == true,
                    modifier = tag,
                    onClick = { invoke(action.onClick) },
                )
            }
            index < createIndex -> {
                val action = requireNotNull(refresh)
                TsuyomiMenuItem(action.label, { invoke(action.onClick) }, leadingIcon = TsuyomiIcons.Refresh, maxLines = Int.MAX_VALUE)
            }
            index == createIndex -> TsuyomiMenuItem(
                label = stringResource(R.string.book_create_collection),
                maxLines = Int.MAX_VALUE,
                leadingIcon = TsuyomiIcons.CreateFolder,
                onClick = { invoke(onCreateCollection) },
            )
            else -> {
                val collection = collections[index - createIndex - 1]
                TsuyomiMenuItem(
                    label = collection.label,
                    leadingIcon = TsuyomiIcons.Folder,
                    selected = collection.selected,
                    maxLines = Int.MAX_VALUE,
                    onClick = { invoke { onToggleCollection(collection.id) } },
                )
            }
        }
    }

    companion object {
        /** Only the local draft survives recreation. A restored draft never submits itself. */
        @Composable
        fun rememberCreateAction(
            bookKey: String,
            bookTitle: String,
            create: suspend (title: String, draftId: String) -> Boolean,
        ): () -> Unit = key(bookKey) {
            var draftId by rememberSaveable { mutableStateOf<String?>(null) }
            val id = draftId
            if (id != null) {
                val scope = rememberCoroutineScope()
                var title by rememberSaveable(id) { mutableStateOf("") }
                var failed by rememberSaveable(id) { mutableStateOf(false) }
                var saving by remember(id) { mutableStateOf(false) }
                val tooLong = title.trim().length > 256
                TsuyomiDialog(
                    title = stringResource(R.string.book_create_collection),
                    text = stringResource(R.string.book_create_collection_message, bookTitle),
                    body = {
                        TsuyomiTextField(
                            value = title,
                            onValueChange = { title = it; failed = false },
                            label = stringResource(R.string.book_collection_name),
                            enabled = !saving,
                            singleLine = true,
                            isError = tooLong || failed,
                            supportingText = when {
                                tooLong -> stringResource(R.string.book_collection_too_long)
                                failed -> stringResource(R.string.book_create_collection_failed)
                                else -> null
                            },
                            modifier = Modifier.testTag("detail-collection-name"),
                        )
                    },
                    onDismissRequest = { if (!saving) draftId = null },
                    dismissLabel = if (saving) null else stringResource(R.string.book_cancel),
                    confirmLabel = stringResource(R.string.book_create_and_join),
                    confirmEnabled = title.isNotBlank() && !tooLong && !saving,
                    onConfirm = {
                        if (!saving && draftId == id) {
                            saving = true
                            failed = false
                            scope.launch {
                                try {
                                    if (create(title.trim(), id)) draftId = null else failed = true
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    failed = true
                                } finally {
                                    saving = false
                                }
                            }
                        }
                    },
                )
            }
            val open: () -> Unit = { if (draftId == null) draftId = UUID.randomUUID().toString() }
            open
        }
    }
}

fun bookDestinationMenuItemCount(menu: BookDestinationMenu): Int = menu.createIndex + 1 + menu.collections.size

fun bookDestinationMenuItemKey(index: Int, menu: BookDestinationMenu): String = when {
    index == 0 -> "read-later"
    index <= menu.website.size -> "website:${menu.website[index - 1].key}"
    index < menu.createIndex -> "refresh-website"
    index == menu.createIndex -> "create-collection"
    else -> "collection:${menu.collections[index - menu.createIndex - 1].id}"
}
