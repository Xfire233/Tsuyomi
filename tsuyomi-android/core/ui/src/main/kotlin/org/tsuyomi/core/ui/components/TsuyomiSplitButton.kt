/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.core.display.displayGrayscaleLayer
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.runtime.key
import org.tsuyomi.core.ui.theme.TsuyomiSpacing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SplitButtonDefaults
import androidx.compose.material3.SplitButtonLayout
import androidx.compose.material3.SplitButtonShapes
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.draw.rotate
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import org.tsuyomi.core.ui.theme.instantMotion
import org.tsuyomi.core.ui.theme.rememberSystemReducedMotion
import org.tsuyomi.core.ui.theme.tsuyomiAnimateFloatAsState

// Detail retains 48dp segments; pinned Material measures the trailing segment before the leading one.
private val SplitContainerHeight = 48.dp
private val SplitInnerCorner = CornerSize(4.dp)
private val SplitPressedInnerCorner = CornerSize(10.dp)

/** Visual emphasis tier for [TsuyomiSplitButton] in Standard mode. */
enum class TsuyomiSplitButtonStyle {
    FILLED,
    TONAL,
    OUTLINED,
}

/** Host-owned wrapper around the official Material 3 split button. */
@Composable
fun TsuyomiSplitButton(
    text: String,
    trailingIcon: ImageVector,
    trailingDescription: String,
    onLeadingClick: () -> Unit,
    onMenuOpen: () -> Unit,
    menuExpanded: Boolean,
    onMenuExpandedChange: (Boolean) -> Unit,
    leadingEnabled: Boolean,
    modifier: Modifier = Modifier,
    style: TsuyomiSplitButtonStyle = TsuyomiSplitButtonStyle.FILLED,
    leadingIcon: ImageVector? = null,
    menuTestTag: String = "detail-destination-menu",
    menuItemCount: Int,
    menuItemKey: (index: Int) -> String,
    menuItemContent: @Composable ColumnScope.(index: Int, dismissMenu: () -> Unit) -> Unit,
) {
    val environment = LocalDisplayEnvironment.current
    val eInk = environment.effectiveProfile == DisplayProfile.EINK
    val instant = environment.instantMotion || rememberSystemReducedMotion()
    require(menuItemCount >= 0) { "menuItemCount must not be negative" }
    // The extended FAB also resolves CornerLarge from MaterialTheme.shapes.large.
    val outerShape = MaterialTheme.shapes.large
    val pressedInner = if (instant) SplitInnerCorner else SplitPressedInnerCorner
    val leadingShapes = remember(outerShape, pressedInner) {
        val shape = outerShape.copy(topEnd = SplitInnerCorner, bottomEnd = SplitInnerCorner)
        val pressed = outerShape.copy(topEnd = pressedInner, bottomEnd = pressedInner)
        SplitButtonShapes(shape = shape, pressedShape = pressed, checkedShape = pressed)
    }
    val trailingShapes = remember(outerShape, pressedInner) {
        val shape = outerShape.copy(topStart = SplitInnerCorner, bottomStart = SplitInnerCorner)
        val pressed = outerShape.copy(topStart = pressedInner, bottomStart = pressedInner)
        SplitButtonShapes(shape = shape, pressedShape = pressed, checkedShape = pressed)
    }
    val chevronRotation = tsuyomiAnimateFloatAsState(
        target = if (menuExpanded) 180f else 0f,
        instant = instant,
        label = "splitButtonChevron",
    )
    Box(modifier) {
        if (eInk) {
            Row(horizontalArrangement = Arrangement.spacedBy(TsuyomiSpacing.Xs)) {
                TsuyomiButton(
                    text = text,
                    onClick = onLeadingClick,
                    enabled = leadingEnabled,
                    modifier = Modifier.weight(1f, fill = false).testTag("tsuyomi-split-leading"),
                )
                TsuyomiIconButton(
                    imageVector = trailingIcon,
                    contentDescription = trailingDescription,
                    onClick = { onMenuOpen(); onMenuExpandedChange(true) },
                    modifier = Modifier.testTag("tsuyomi-split-trailing"),
                )
            }
            TsuyomiDropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { onMenuExpandedChange(false) },
                itemCount = menuItemCount,
                itemKey = menuItemKey,
                itemContent = { index -> menuItemContent(index) { onMenuExpandedChange(false) } },
                modifier = Modifier.widthIn(min = 220.dp, max = 320.dp).testTag(menuTestTag),
                offset = DpOffset(x = 0.dp, y = 4.dp),
            )
            return@Box
        }
        val scheme = MaterialTheme.colorScheme
        val colors = when (style) {
            TsuyomiSplitButtonStyle.FILLED -> ButtonDefaults.buttonColors()
            TsuyomiSplitButtonStyle.TONAL -> ButtonDefaults.filledTonalButtonColors(
                containerColor = scheme.surfaceContainerHighest,
                contentColor = scheme.onSurface,
            )
            TsuyomiSplitButtonStyle.OUTLINED -> ButtonDefaults.outlinedButtonColors(
                contentColor = scheme.onSurface,
            )
        }
        val border = if (style == TsuyomiSplitButtonStyle.OUTLINED) BorderStroke(1.dp, scheme.outline) else null
        val leadingPadding = PaddingValues(
            start = if (leadingIcon != null) 12.dp else 14.dp,
            end = 14.dp,
        )
        val leadingContent: @Composable RowScope.() -> Unit = {
            if (leadingIcon != null) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(6.dp))
            }
            Text(text, maxLines = 1, style = MaterialTheme.typography.labelLarge)
        }
        SplitButtonLayout(
            leadingButton = {
                SplitButtonDefaults.LeadingButton(
                    onClick = onLeadingClick,
                    modifier = Modifier.height(SplitContainerHeight).testTag("tsuyomi-split-leading"),
                    enabled = leadingEnabled,
                    shapes = leadingShapes,
                    colors = colors,
                    border = border,
                    contentPadding = leadingPadding,
                    content = leadingContent,
                )
            },
            trailingButton = {
                SplitButtonDefaults.TrailingButton(
                    onClick = {
                        val next = !menuExpanded
                        if (next) onMenuOpen()
                        onMenuExpandedChange(next)
                    },
                    modifier = Modifier
                        .height(SplitContainerHeight)
                        .width(48.dp)
                        .semantics { contentDescription = trailingDescription }
                        .testTag("tsuyomi-split-trailing"),
                    shapes = trailingShapes,
                    colors = colors,
                    border = border,
                ) {
                    Icon(
                        trailingIcon,
                        contentDescription = null,
                        modifier = Modifier.size(24.dp).rotate(chevronRotation),
                    )
                }
            },
        )
        DropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { onMenuExpandedChange(false) },
            modifier = Modifier.widthIn(min = 220.dp, max = 320.dp).testTag(menuTestTag).displayGrayscaleLayer(),
            offset = DpOffset(x = 0.dp, y = 4.dp),
            shape = MaterialTheme.shapes.medium,
            containerColor = scheme.surfaceContainer,
            tonalElevation = 0.dp,
            shadowElevation = 6.dp,
        ) {
            for (index in 0 until menuItemCount) {
                key(menuItemKey(index)) { menuItemContent(index) { onMenuExpandedChange(false) } }
            }
        }
    }
}
