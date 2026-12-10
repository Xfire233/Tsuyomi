/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.ui.Alignment
import org.tsuyomi.core.ui.theme.activeAccent
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment

/**
 * Standard-only official Material pull-to-refresh container. E-ink keeps the same command through an
 * explicit labelled action and never receives a gesture-only path.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TsuyomiPullToRefresh(
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val standard = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.STANDARD
    if (standard && enabled) {
        val state = rememberPullToRefreshState()
        PullToRefreshBox(
            isRefreshing = isRefreshing,
            onRefresh = onRefresh,
            modifier = modifier,
            state = state,
            indicator = {
                PullToRefreshDefaults.Indicator(
                    modifier = Modifier.align(Alignment.TopCenter),
                    isRefreshing = isRefreshing,
                    state = state,
                    color = MaterialTheme.colorScheme.activeAccent,
                )
            },
        ) { content() }
    } else {
        Box(modifier.fillMaxSize()) { content() }
    }
}
