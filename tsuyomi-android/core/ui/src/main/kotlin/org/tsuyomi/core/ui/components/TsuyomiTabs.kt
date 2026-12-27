/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.ui.components

import androidx.compose.foundation.gestures.TargetedFlingBehavior
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.paddingFromBaseline
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.width
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.stringResource
import org.tsuyomi.core.ui.R
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.core.ui.theme.TsuyomiSpacing
import org.tsuyomi.core.ui.theme.libraryTabSelected
import org.tsuyomi.core.ui.theme.libraryTabUnselected
import org.tsuyomi.core.ui.theme.TsuyomiMotion
import org.tsuyomi.core.ui.theme.instantMotion
import org.tsuyomi.core.ui.theme.policyMotionSpec
import org.tsuyomi.core.ui.theme.rememberSystemReducedMotion
import org.tsuyomi.core.ui.theme.tsuyomiAnimateFloatAsState
import kotlin.math.abs
import kotlin.math.roundToInt

import org.tsuyomi.core.ui.theme.activeAccent
data class TsuyomiTabOption(
    val key: String,
    val label: String,
)

private const val TEXT_TAB_PAGER_SNAP_POSITIONAL_THRESHOLD = 0.25f

/**
 * Native fling policy shared by bounded text-tab Pagers.
 *
 * It commits a deliberate drag earlier than Compose's default half-page threshold while retaining
 * [PagerDefaults]' velocity handling and continuous spring settling.
 */
object TsuyomiTextTabPagerDefaults {
    @Composable
    fun flingBehavior(state: PagerState): TargetedFlingBehavior = PagerDefaults.flingBehavior(
        state = state,
        snapPositionalThreshold = TEXT_TAB_PAGER_SNAP_POSITIONAL_THRESHOLD,
    )

    suspend fun animateScrollToTab(state: PagerState, target: Int, instant: Boolean) {
        if (instant) {
            state.scrollToPage(target)
        } else {
            state.animateScrollToPage(
                page = target,
                animationSpec = policyMotionSpec(instant = false, durationMillis = TsuyomiMotion.PAGE_TURN_DURATION_MS),
            )
        }
    }
}

@Composable
fun TsuyomiTabRow(
    options: List<TsuyomiTabOption>,
    selectedKey: String?,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    equalWidthWhenFits: Boolean = true,
) {
    if (options.isEmpty()) return
    if (LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK) {
        val state = rememberTsuyomiMeasuredPagerState(selectedKey ?: options.first().key)
        val selectedDescription = stringResource(R.string.coreui_state_selected)
        val unselectedDescription = stringResource(R.string.coreui_state_not_selected)
        TsuyomiMeasuredPager(
            itemCount = options.size,
            itemKey = { options[it].key },
            itemContent = { index ->
                val option = options[index]
                TsuyomiToggleChip(
                    text = option.label,
                    selected = option.key == selectedKey,
                    stateDescription = if (option.key == selectedKey) selectedDescription else unselectedDescription,
                    onClick = { onSelect(option.key) },
                    modifier = Modifier.testTag("tsuyomi-tab-${option.key}"),
                    role = Role.Tab,
                )
            },
            modifier = modifier.fillMaxWidth().selectableGroup(),
            state = state,
            horizontalSpacing = TsuyomiSpacing.Sm,
            verticalSpacing = TsuyomiSpacing.Sm,
            fillViewport = false,
            wrapItems = true,
        )
        return
    }
    val selectedIndex = options.indexOfFirst { it.key == selectedKey }.coerceAtLeast(0)
    val activeAccent = MaterialTheme.colorScheme.activeAccent
    val tabs: @Composable () -> Unit = {
        options.forEach { option ->
            val selected = option.key == selectedKey
            Tab(
                selected = selected,
                onClick = { onSelect(option.key) },
                modifier = Modifier.testTag("tsuyomi-tab-${option.key}"),
                selectedContentColor = activeAccent,
                unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                text = { Text(option.label) },
            )
        }
    }
    if (equalWidthWhenFits && options.size <= 4) {
        PrimaryTabRow(
            selectedTabIndex = selectedIndex,
            modifier = modifier.fillMaxWidth(),
            containerColor = Color.Transparent,
            contentColor = activeAccent,
            indicator = {
                TsuyomiPrimaryTabIndicator(
                    color = activeAccent,
                    modifier = Modifier.tabIndicatorOffset(selectedIndex, matchContentSize = true),
                )
            },
            divider = {},
            tabs = tabs,
        )
    } else {
        PrimaryScrollableTabRow(
            selectedTabIndex = selectedIndex,
            modifier = modifier.fillMaxWidth(),
            containerColor = Color.Transparent,
            contentColor = activeAccent,
            indicator = {
                TsuyomiPrimaryTabIndicator(
                    color = activeAccent,
                    modifier = Modifier.tabIndicatorOffset(selectedIndex, matchContentSize = true),
                )
            },
            edgePadding = 16.dp,
            divider = {},
            tabs = tabs,
        )
    }
}

@Composable
private fun TsuyomiPrimaryTabIndicator(
    color: Color,
    modifier: Modifier = Modifier,
    width: Dp = 24.dp,
    height: Dp = 3.dp,
) {
    Spacer(
        modifier
            .requiredHeight(height)
            .requiredWidth(width)
            .drawBehind {
                val radius = height.toPx().coerceAtMost(size.width * 0.5f)
                clipRect(left = 0f, top = 0f, right = size.width, bottom = size.height) {
                    drawRoundRect(
                        color = color,
                        topLeft = Offset.Zero,
                        size = Size(size.width, size.height + radius),
                        cornerRadius = CornerRadius(radius, radius),
                    )
                }
            },
    )
}

@Composable
fun TsuyomiTextTabRow(
    options: List<TsuyomiTabOption>,
    selectedKey: String?,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    pagerState: PagerState? = null,
    lockedTargetIndex: Int? = null,
) {
    if (LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK) {
        TsuyomiTabRow(options, selectedKey, onSelect, modifier)
        return
    }
    val instant = LocalDisplayEnvironment.current.instantMotion || rememberSystemReducedMotion()
    val selectedStyle = MaterialTheme.typography.libraryTabSelected
    val unselectedStyle = MaterialTheme.typography.libraryTabUnselected
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val fontFamilyResolver = LocalFontFamilyResolver.current
    val scrollState = rememberScrollState()
    val tabBounds = remember { mutableStateMapOf<Int, Pair<Int, Int>>() }
    val selectedIndex = options.indexOfFirst { it.key == selectedKey }.coerceAtLeast(0)
    val rowWidthPx = remember { mutableIntStateOf(0) }
    LaunchedEffect(selectedIndex, instant) {
        val bounds = tabBounds[selectedIndex] ?: return@LaunchedEffect
        val targetScroll = (bounds.first + bounds.second / 2 - rowWidthPx.intValue / 2).coerceIn(0, scrollState.maxValue)
        if (instant) scrollState.scrollTo(targetScroll) else scrollState.animateScrollTo(targetScroll)
    }
    val activeColor = MaterialTheme.colorScheme.activeAccent
    val inactiveColor = MaterialTheme.colorScheme.onSurfaceVariant
    val unselectedScale = (unselectedStyle.fontSize.value / selectedStyle.fontSize.value).coerceIn(0.75f, 1f)
    Row(
        modifier.fillMaxWidth()
            .onGloballyPositioned { rowWidthPx.intValue = it.size.width }
            .horizontalScroll(scrollState)
            .selectableGroup()
            .padding(horizontal = TsuyomiSpacing.Sm),
        horizontalArrangement = Arrangement.spacedBy(TsuyomiSpacing.Sm),
    ) {
        options.forEachIndexed { index, option ->
            val selected = option.key == selectedKey
            val selectedLayout = remember(option.label, selectedStyle, density, fontFamilyResolver) {
                textMeasurer.measure(option.label, selectedStyle, softWrap = false, maxLines = 1)
            }
            val slotWidth = with(density) { selectedLayout.size.width.toDp() }
            val baseline = with(density) { selectedLayout.firstBaseline.toDp() }
            val descent = with(density) { (selectedLayout.size.height - selectedLayout.firstBaseline).toDp() }
            val liveFraction = remember(pagerState, index) {
                mutableFloatStateOf(if (selected) 1f else 0f)
            }
            LaunchedEffect(pagerState, index, lockedTargetIndex, instant) {
                if (pagerState != null && lockedTargetIndex == null && !instant) {
                    snapshotFlow {
                        (1f - abs((pagerState.currentPage + pagerState.currentPageOffsetFraction) - index)).coerceIn(0f, 1f)
                    }.collect { liveFraction.floatValue = it }
                }
            }
            val targetFraction = when {
                lockedTargetIndex != null -> if (index == lockedTargetIndex) 1f else 0f
                else -> if (selected) 1f else 0f
            }
            val animatedFraction = tsuyomiAnimateFloatAsState(targetFraction, instant, "textTabFraction_${option.key}")
            val fraction = if (pagerState != null && lockedTargetIndex == null && !instant) {
                liveFraction.floatValue
            } else {
                animatedFraction
            }
            val scale = unselectedScale + (1f - unselectedScale) * fraction
            val color = lerp(inactiveColor, activeColor, fraction)
            Tab(
                selected = selected,
                onClick = { onSelect(option.key) },
                modifier = Modifier
                    .onGloballyPositioned { coords ->
                        tabBounds[index] = coords.positionInParent().x.roundToInt() to coords.size.width
                    }
                    .testTag("tsuyomi-tab-${option.key}")
                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                selectedContentColor = activeColor,
                unselectedContentColor = inactiveColor,
            ) {
                Box(
                    modifier = Modifier
                        .padding(horizontal = TsuyomiSpacing.Sm)
                        .width(slotWidth),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Text(
                        text = option.label,
                        modifier = Modifier
                            .paddingFromBaseline(top = baseline + TsuyomiSpacing.Sm, bottom = descent + TsuyomiSpacing.Sm)
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                                transformOrigin = TransformOrigin(0f, 0.82f)
                            },
                        style = if (fraction >= 0.5f) selectedStyle else unselectedStyle.copy(
                            fontSize = selectedStyle.fontSize,
                            lineHeight = selectedStyle.lineHeight,
                        ),
                        color = color,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}
