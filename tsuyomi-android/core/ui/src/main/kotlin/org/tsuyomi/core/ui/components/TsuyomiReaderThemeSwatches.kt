/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.core.ui.icons.TsuyomiIcons
import org.tsuyomi.core.ui.theme.activeAccent

const val DEFAULT_CUSTOM_READER_BG_HEX = "#F6EFE2"
const val DEFAULT_CUSTOM_READER_FG_HEX = "#2E2923"

val READER_BG_SWATCH_PRESETS = listOf(
    "#FFFDF7", "#F5EBD6", "#E6EEDB", "#DCE9F5",
    "#F6E6EA", "#2A2420", "#1B2635", "#121212",
)
val READER_FG_SWATCH_PRESETS = listOf(
    "#1A1A1A", "#3B2F20", "#1B2A1F", "#1D2B3A", "#E6DDD1", "#F2F4F8",
)

private val READER_HEX_COLOR = Regex("^#[0-9A-F]{6}$")

/** Canonical reader paper/ink specification shared by in-reader and global default selectors. */
@Immutable
data class TsuyomiReaderThemePalette(
    val key: String,
    val background: Long,
    val foreground: Long,
    val secondary: Long,
    val dark: Boolean,
)

val TsuyomiReaderThemePalettes: List<TsuyomiReaderThemePalette> = listOf(
    TsuyomiReaderThemePalette("paper", 0xFFFFFBF2, 0xFF292723, 0xFF5F5B53, dark = false),
    TsuyomiReaderThemePalette("sepia", 0xFFF4ECD8, 0xFF3B2F20, 0xFF6B5B47, dark = false),
    TsuyomiReaderThemePalette("warmGray", 0xFFF0EEE9, 0xFF292825, 0xFF5D5A54, dark = false),
    TsuyomiReaderThemePalette("inkGreen", 0xFFEFF4E8, 0xFF1B2A1F, 0xFF506055, dark = false),
    TsuyomiReaderThemePalette("mistBlue", 0xFFEDF3F8, 0xFF1D2B3A, 0xFF516273, dark = false),
    TsuyomiReaderThemePalette("blushPaper", 0xFFFAF0F1, 0xFF332125, 0xFF6B5258, dark = false),
    TsuyomiReaderThemePalette("warmNight", 0xFF241F1B, 0xFFE6DDD1, 0xFFB5A99A, dark = true),
    TsuyomiReaderThemePalette("midnightBlue", 0xFF16202C, 0xFFDCE4EE, 0xFF9EB0C4, dark = true),
    TsuyomiReaderThemePalette("nightInk", 0xFF202124, 0xFFE8EAED, 0xFFBDC1C6, dark = true),
    TsuyomiReaderThemePalette("black", 0xFF000000, 0xFFFFFFFF, 0xFFD0D0D0, dark = true),
    TsuyomiReaderThemePalette("custom", 0xFFF6EFE2, 0xFF2E2923, 0xFF635B52, dark = false),
)

fun readerThemePaletteFor(key: String): TsuyomiReaderThemePalette =
    TsuyomiReaderThemePalettes.firstOrNull { it.key == key } ?: TsuyomiReaderThemePalettes.first()

fun parseReaderHexColor(value: String?): Color? =
    value?.takeIf { READER_HEX_COLOR.matches(it) }
        ?.substring(1)
        ?.toLongOrNull(16)
        ?.let { Color(0xFF000000L or it) }

/** Palette-colored radio tile previewing a reader theme's real paper background and ink color. */
@Composable
fun TsuyomiReaderThemeTile(
    label: String,
    background: Color,
    foreground: Color,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    selectedDescription: String = "已选择",
    unselectedDescription: String = "未选择",
) {
    val dynamic = LocalDisplayEnvironment.current.dynamicColorEffective
    val tileDark = (0.2126f * background.red + 0.7152f * background.green + 0.0722f * background.blue) < 0.45f
    val accentRing = when {
        dynamic -> MaterialTheme.colorScheme.primary
        tileDark -> Color(0xFFFF6B7A)
        else -> Color(0xFFCC2B46)
    }
    val restingBorder = if (tileDark) Color.White.copy(alpha = 0.24f) else Color.Black.copy(alpha = 0.16f)
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(10.dp),
        color = background,
        contentColor = foreground,
        border = BorderStroke(
            width = if (selected) 2.dp else 1.dp,
            color = if (selected) accentRing else restingBorder,
        ),
        modifier = modifier
            .heightIn(min = 42.dp)
            .semantics {
                this.selected = selected
                role = Role.RadioButton
                stateDescription = if (selected) selectedDescription else unselectedDescription
            },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (selected) {
                Icon(
                    imageVector = TsuyomiIcons.Selected,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = accentRing,
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge.copy(
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                ),
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

/** Row of quick-pick circular color dots backing a `#RRGGBB` reader color override field. */
@Composable
fun TsuyomiColorSwatchRow(
    label: String,
    selectedHex: String,
    presets: List<String>,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = MaterialTheme.colorScheme.activeAccent
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        presets.forEach { hex ->
            val color = parseReaderHexColor(hex) ?: return@forEach
            val active = selectedHex.equals(hex, ignoreCase = true)
            Surface(
                onClick = { onSelect(hex) },
                shape = CircleShape,
                color = color,
                border = BorderStroke(
                    width = if (active) 2.5.dp else 1.dp,
                    color = if (active) accent else MaterialTheme.colorScheme.outline.copy(alpha = 0.45f),
                ),
                modifier = Modifier
                    .size(32.dp)
                    .semantics {
                        selected = active
                        role = Role.RadioButton
                        stateDescription = "$label $hex"
                    },
            ) {}
        }
    }
}
