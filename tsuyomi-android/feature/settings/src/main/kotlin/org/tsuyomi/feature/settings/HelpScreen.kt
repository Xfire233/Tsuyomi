/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.feature.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.unit.Dp
import org.tsuyomi.core.ui.components.LocalTsuyomiPagerMaxContentHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import org.tsuyomi.core.ui.components.TsuyomiTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.TextFieldValue
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.core.ui.components.SettingsActionRow
import org.tsuyomi.core.ui.components.SettingsGroup
import org.tsuyomi.core.ui.components.SettingsSectionHeader
import org.tsuyomi.core.ui.components.TsuyomiMeasuredTextPager
import org.tsuyomi.core.ui.components.TsuyomiMeasuredPager
import org.tsuyomi.core.ui.theme.TsuyomiSpacing

private data class HelpPagerItem(
    val key: String,
    val content: @Composable () -> Unit,
)

@Composable
fun HelpScreen(
    modifier: Modifier = Modifier,
) {
    var query by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue()) }
    var expandedQuestion by rememberSaveable { mutableStateOf<String?>(null) }
    val questions = helpQuestions().filter { (question, answer) ->
        query.text.isBlank() || question.contains(query.text, ignoreCase = true) || answer.contains(query.text, ignoreCase = true)
    }
    val eInk = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK

    Box(modifier = modifier.fillMaxSize()) {
        val items = listOf(
            HelpPagerItem("help:search") {
                Column {
                    SettingsSectionHeader(stringResource(R.string.settings_help_search_section))
                    TsuyomiTextField(
                        value = query,
                        onValueChange = { query = it.copy(text = it.text.take(100)) },
                        label = stringResource(R.string.settings_help_search_label),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = TsuyomiSpacing.Md),
                    )
                }
            },
            HelpPagerItem("help:questions") {
                SettingsGroup(
                    modifier = Modifier
                        // Reserve the group's padding before the nested pager measures its pages.
                        .heightIn(max = LocalTsuyomiPagerMaxContentHeight.current ?: Dp.Infinity)
                        .padding(horizontal = TsuyomiSpacing.Md, vertical = TsuyomiSpacing.Sm),
                ) {
                    TsuyomiMeasuredPager(
                        itemCount = questions.size.coerceAtLeast(1),
                        itemKey = { index -> questions.getOrNull(index)?.first ?: "help:no-results" },
                        fillViewport = false,
                        itemContent = { index ->
                            val questionAndAnswer = questions.getOrNull(index)
                            if (questionAndAnswer == null) {
                                SettingsActionRow(
                                    title = stringResource(R.string.settings_help_no_results),
                                    onClick = { query = TextFieldValue() },
                                    summary = stringResource(R.string.settings_help_clear_search),
                                )
                            } else {
                                val (question, answer) = questionAndAnswer
                                val expanded = expandedQuestion == question
                                Column(Modifier.heightIn(max = LocalTsuyomiPagerMaxContentHeight.current ?: Dp.Infinity)) {
                                    SettingsActionRow(
                                        title = question,
                                        modifier = Modifier.semantics {
                                            if (expanded) collapse { expandedQuestion = null; true }
                                            else expand { expandedQuestion = question; true }
                                        },
                                        onClick = { expandedQuestion = if (expanded) null else question },
                                    )
                                    if (expanded) TsuyomiMeasuredTextPager(
                                        answer, fillViewport = false, alwaysShowPageControls = false,
                                        modifier = Modifier.padding(horizontal = TsuyomiSpacing.Md).weight(1f, fill = false),
                                    )
                                }
                            }
                        },
                    )
                }
            },
        )

        CenteredSettingsItems(
            modifier = Modifier.fillMaxSize(),
            itemCount = items.size,
            itemKey = { index -> items[index].key },
            itemContent = { index ->
                if (eInk) {
                    items[index].content()
                } else if (index == 0) {
                    StandardHelpContent(
                        query = query,
                        onQueryChange = { query = it.copy(text = it.text.take(100)) },
                        questions = questions,
                        expandedQuestion = expandedQuestion,
                        onQuestionClick = { question ->
                            expandedQuestion = if (expandedQuestion == question) null else question
                        },
                    )
                }
            },
        )
    }

}

@Composable
private fun StandardHelpContent(
    query: TextFieldValue,
    onQueryChange: (TextFieldValue) -> Unit,
    questions: List<Pair<String, String>>,
    expandedQuestion: String?,
    onQuestionClick: (String) -> Unit,
) {
    SettingsSectionHeader(stringResource(R.string.settings_help_search_section))
    TsuyomiTextField(
        value = query,
        onValueChange = onQueryChange,
        label = stringResource(R.string.settings_help_search_label),
        singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(horizontal = TsuyomiSpacing.Md),
    )
    SettingsGroup(modifier = Modifier.padding(horizontal = TsuyomiSpacing.Md, vertical = TsuyomiSpacing.Sm)) {
        questions.forEach { (question, answer) ->
            val expanded = expandedQuestion == question
            SettingsActionRow(
                title = question,
                summary = if (expanded) answer else null,
                modifier = Modifier.semantics {
                    if (expanded) {
                        collapse { onQuestionClick(question); true }
                    } else {
                        expand { onQuestionClick(question); true }
                    }
                },
                onClick = { onQuestionClick(question) },
            )
        }
        if (questions.isEmpty()) {
            SettingsActionRow(
                title = stringResource(R.string.settings_help_no_results),
                onClick = { onQueryChange(TextFieldValue()) },
                summary = stringResource(R.string.settings_help_clear_search),
            )
        }
    }
}
@Composable
private fun helpQuestions(): List<Pair<String, String>> = listOf(
    stringResource(R.string.settings_help_question_shelf_model) to stringResource(R.string.settings_help_answer_shelf_model),
    stringResource(R.string.settings_help_question_add_remove) to stringResource(R.string.settings_help_answer_add_remove),
    stringResource(R.string.settings_help_question_smart_and_search) to stringResource(R.string.settings_help_answer_smart_and_search),
    stringResource(R.string.settings_help_question_cache) to stringResource(R.string.settings_help_answer_cache),
    stringResource(R.string.settings_help_question_sync_pause) to stringResource(R.string.settings_help_answer_sync_pause),
    stringResource(R.string.settings_help_question_updates) to stringResource(R.string.settings_help_answer_updates),
    stringResource(R.string.settings_help_question_offline) to stringResource(R.string.settings_help_answer_offline),
    stringResource(R.string.settings_help_question_transfer) to stringResource(R.string.settings_help_answer_transfer),
    stringResource(R.string.settings_help_question_reset) to stringResource(R.string.settings_help_answer_reset),
)
