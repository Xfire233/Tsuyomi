/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.core.media.api.FallbackSpec
import org.tsuyomi.core.ui.R
import org.tsuyomi.core.ui.theme.TsuyomiEInkPalette
import org.tsuyomi.core.ui.theme.coverCardTitle
import kotlinx.coroutines.delay

@Immutable
internal data class CoverJacketSwatch(
    val background: Color,
    val band: Color,
    val ink: Color,
)

// Low-saturation 8-hue book-cloth palettes, deliberately excluding coral/pink reserved for activeAccent (G-53).
private val lightJacketPalette = listOf(
    CoverJacketSwatch(Color(0xFFE7EBF1), Color(0xFF647692), Color(0xFF1B212A)), // mist indigo
    CoverJacketSwatch(Color(0xFFE4ECE9), Color(0xFF5A7B70), Color(0xFF1A2421)), // pine soot
    CoverJacketSwatch(Color(0xFFEAECE3), Color(0xFF727C56), Color(0xFF212419)), // moss ash
    CoverJacketSwatch(Color(0xFFEFEAE3), Color(0xFF8B775F), Color(0xFF26211A)), // mulberry taupe
    CoverJacketSwatch(Color(0xFFECE8EF), Color(0xFF7A6A88), Color(0xFF231D28)), // dove plum
    CoverJacketSwatch(Color(0xFFE3ECEF), Color(0xFF557883), Color(0xFF192326)), // slate teal
    CoverJacketSwatch(Color(0xFFECEAE5), Color(0xFF7A7367), Color(0xFF23211D)), // tea stone
    CoverJacketSwatch(Color(0xFFE6ECE6), Color(0xFF5F7B63), Color(0xFF1B241C)), // sage paper
)

private val darkJacketPalette = listOf(
    CoverJacketSwatch(Color(0xFF222832), Color(0xFF7E94B4), Color(0xFFE9EDF3)),
    CoverJacketSwatch(Color(0xFF202B27), Color(0xFF70978A), Color(0xFFE7EFEC)),
    CoverJacketSwatch(Color(0xFF272B20), Color(0xFF8F9A6E), Color(0xFFECEFE6)),
    CoverJacketSwatch(Color(0xFF2E2720), Color(0xFFAC9478), Color(0xFFF1ECE6)),
    CoverJacketSwatch(Color(0xFF2A2430), Color(0xFF9887A8), Color(0xFFEFEBF2)),
    CoverJacketSwatch(Color(0xFF1F2A2E), Color(0xFF6C94A1), Color(0xFFE6EFF2)),
    CoverJacketSwatch(Color(0xFF2A2824), Color(0xFF978F82), Color(0xFFEFECE8)),
    CoverJacketSwatch(Color(0xFF212B22), Color(0xFF77977B), Color(0xFFE8EFE9)),
)

private val einkJacketSwatch = CoverJacketSwatch(
    background = TsuyomiEInkPalette.Paper,
    band = TsuyomiEInkPalette.Ink,
    ink = TsuyomiEInkPalette.Ink,
)

// Selected F6R front-plane squared open hiragana "つ" paths (G-51/G-52), intrinsic bounds [180..620] x [110..440].
private object TsuyomiBrandMarkPaths {
    const val MIN_X = 180f
    const val MIN_Y = 110f
    const val WIDTH = 440f
    const val HEIGHT = 330f

    val outer = PathParser().parsePathString(
        "M194,110 H430 C540,110 620,180 620,270 C620,365 550,435 450,440 H274 " +
            "Q260,440 260,426 V374 Q260,360 274,360 H430 C500,360 550,320 550,270 " +
            "C550,220 505,190 430,190 H194 Q180,190 180,176 V124 Q180,110 194,110 Z",
    ).toPath()

    val page = PathParser().parsePathString(
        "M234,225 H425 C478,225 510,242 510,270 C510,298 478,315 425,315 H234 " +
            "Q220,315 220,301 V239 Q220,225 234,225 Z",
    ).toPath()
}

private val LeadingBracketPattern = Regex("""^(\[[^\[\]]{1,24}\]|【[^【】]{1,24}】)\s*""")
private const val MaxLeadingBracketGroups = 3
private const val ColdCoverFallbackDelayMillis = 100L

internal data class EditorialCoverSlot(
    val title: String,
    val supportingText: String?,
    val metadataModifier: Modifier,
    val topOverlayInset: Dp = 0.dp,
)

internal val LocalEditorialCoverSlot = compositionLocalOf<EditorialCoverSlot?> { null }

internal data class SplitCoverTitle(
    val prefix: String?,
    val core: String,
)

/** True when [CoverImage] will paint a decoded bitmap rather than the deterministic book-jacket fallback. */
val CoverUiState.hasRenderableArtwork: Boolean
    get() = this is CoverUiState.Ready || this is CoverUiState.StaleReady

/** Display-only separation of up to three leading bracket annotations; falls back to the trimmed raw title. */
internal fun splitCoverTitleBrackets(rawTitle: String): SplitCoverTitle {
    val trimmed = rawTitle.trim()
    val prefixes = StringBuilder()
    var rest = trimmed
    var count = 0
    while (count < MaxLeadingBracketGroups) {
        val match = LeadingBracketPattern.find(rest) ?: break
        val candidate = rest.substring(match.range.last + 1).trim()
        if (candidate.isEmpty()) break
        prefixes.append(match.groupValues[1])
        rest = candidate
        count++
    }
    return SplitCoverTitle(
        prefix = prefixes.takeIf { it.isNotEmpty() }?.toString(),
        core = rest,
    )
}

/** Picks the first letter or digit after leading bracket prefixes and punctuation for fallback identification. */
internal fun coverAnchorGlyph(rawTitle: String): String {
    val core = splitCoverTitleBrackets(rawTitle).core
    val chosen = firstCodePoint(core, Character::isLetterOrDigit)
        ?: firstCodePoint(core) { !Character.isWhitespace(it) }
        ?: firstCodePoint(rawTitle) { !Character.isWhitespace(it) }
        ?: return "本"
    return if (chosen in 'a'.code..'z'.code) chosen.toChar().uppercaseChar().toString()
    else String(Character.toChars(chosen))
}

private inline fun firstCodePoint(text: String, predicate: (Int) -> Boolean): Int? {
    var index = 0
    while (index < text.length) {
        val codePoint = text.codePointAt(index)
        if (predicate(codePoint)) return codePoint
        index += Character.charCount(codePoint)
    }
    return null
}

internal fun jacketSwatchFor(spec: FallbackSpec, eInk: Boolean, dark: Boolean): CoverJacketSwatch {
    if (eInk) return einkJacketSwatch
    val palette = if (dark) darkJacketPalette else lightJacketPalette
    val seed = "${spec.title}\u0000${spec.sourceLabel.orEmpty()}".hashCode().toLong()
    val index = (seed % palette.size).toInt().let { if (it < 0) it + palette.size else it }
    return palette[index]
}

/** Shared cached grayscale draw filter for E-ink bitmap renderers. */
val EInkGrayscaleColorFilter = ColorFilter.colorMatrix(
    ColorMatrix().apply { setToSaturation(0f) },
)

/** Pure renderer: no repository reference, request construction, transport, or cache ownership. */
@Composable
fun CoverImage(
    state: CoverUiState,
    modifier: Modifier = Modifier,
    unresolvedBadge: Boolean = false,
    unresolvedDescription: String? = null,
) {
    val eInk = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
    val dark = MaterialTheme.colorScheme.surface.luminance() <= 0.5f
    val editorialSlot = LocalEditorialCoverSlot.current
    val bitmap = when (state) {
        is CoverUiState.Ready -> state.bitmap
        is CoverUiState.StaleReady -> state.bitmap
        else -> null
    }
    val loadingKey = if (!eInk && state is CoverUiState.Loading) state.fallback else null
    var showLoadingFallback by remember(loadingKey) { mutableStateOf(loadingKey == null) }
    LaunchedEffect(loadingKey) {
        if (loadingKey != null) {
            delay(ColdCoverFallbackDelayMillis)
            showLoadingFallback = true
        }
    }
    val contentScale = if (eInk) ContentScale.Crop else ContentScale.Fit
    val fallbackSpec = if (bitmap == null) state.fallbackSpec() else null
    val swatch = fallbackSpec?.let { jacketSwatchFor(it, eInk = eInk, dark = dark) }
    val border = when {
        swatch == null -> null
        eInk -> BorderStroke(1.dp, TsuyomiEInkPalette.Ink)
        else -> BorderStroke(0.5.dp, swatch.ink.copy(alpha = if (dark) 0.16f else 0.11f))
    }

    Surface(
        modifier = modifier,
        shape = when {
            eInk -> RoundedCornerShape(0.dp)
            editorialSlot != null -> MaterialTheme.shapes.medium
            else -> MaterialTheme.shapes.small
        },
        border = border,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = contentScale,
                    colorFilter = if (eInk) EInkGrayscaleColorFilter else null,
                )
            } else {
                val spec = checkNotNull(fallbackSpec)
                val resolvedSwatch = checkNotNull(swatch)
                val loading = state is CoverUiState.Loading
                if (loading && !showLoadingFallback) {
                    Box(modifier = Modifier.fillMaxSize().background(resolvedSwatch.background))
                } else {
                    // Fallback jackets adapt strictly to incoming constraints via BoxWithConstraints
                    // (SubcomposeLayout), so shield them from parent intrinsic queries such as ListItem.
                    Layout(
                        modifier = Modifier.fillMaxSize(),
                        measurePolicy = ZeroIntrinsicsMeasurePolicy,
                        content = {
                        if (editorialSlot != null) {
                            val effectiveSlot = if (unresolvedBadge) {
                                editorialSlot.copy(topOverlayInset = maxOf(editorialSlot.topOverlayInset, 26.dp))
                            } else {
                                editorialSlot
                            }
                            EditorialFallbackCover(
                                slot = effectiveSlot,
                                swatch = resolvedSwatch,
                                loading = loading,
                                eInk = eInk,
                                dark = dark,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            CompactFallbackCover(
                                title = spec.title,
                                swatch = resolvedSwatch,
                                loading = loading,
                                eInk = eInk,
                                dark = dark,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        },
                    )
                }
            }
            if (unresolvedBadge) {
                val pendingLabel = stringResource(R.string.cover_unresolved_pending)
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(4.dp)
                        .testTag("cover-unresolved-badge")
                        .clearAndSetSemantics { contentDescription = unresolvedDescription ?: pendingLabel },
                    shape = MaterialTheme.shapes.extraSmall,
                    color = if (eInk) MaterialTheme.colorScheme.errorContainer else
                        MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.92f),
                    border = if (eInk) BorderStroke(1.dp, MaterialTheme.colorScheme.outline) else null,
                ) {
                    Text(
                        text = pendingLabel,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
        }
    }
}

@Composable
private fun JacketBackdrop(
    swatch: CoverJacketSwatch,
    bandWidth: Dp,
    grooveFromEnd: Dp,
    eInk: Boolean,
    dark: Boolean,
    modifier: Modifier = Modifier,
) {
    val grooveColor = if (eInk) TsuyomiEInkPalette.N50 else swatch.ink.copy(alpha = if (dark) 0.18f else 0.12f)
    Canvas(modifier) {
        drawRect(swatch.background)
        val bandPx = bandWidth.toPx()
        drawRect(
            color = swatch.band,
            topLeft = Offset(size.width - bandPx, 0f),
            size = Size(bandPx, size.height),
        )
        val groovePx = grooveFromEnd.toPx()
        val strokePx = 1.dp.toPx()
        val grooveX = (size.width - groovePx).coerceAtLeast(0f)
        drawLine(
            color = grooveColor,
            start = Offset(grooveX, 0f),
            end = Offset(grooveX, size.height),
            strokeWidth = strokePx,
        )
    }
}

@Composable
private fun EditorialFallbackCover(
    slot: EditorialCoverSlot,
    swatch: CoverJacketSwatch,
    loading: Boolean,
    eInk: Boolean,
    dark: Boolean,
    modifier: Modifier = Modifier,
) {
    val split = splitCoverTitleBrackets(slot.title)
    val density = LocalDensity.current
    // Compose API 28+ routes exact FontWeight.Bold (700) to Typeface.DEFAULT_BOLD, which maps to
    // wght=500 on OriginOS (thinner than SemiBold 600); ExtraBold/SemiBold resolve via Typeface.create.
    val titleStyle = MaterialTheme.typography.coverCardTitle.copy(
        fontWeight = if (dark) FontWeight.SemiBold else FontWeight.ExtraBold,
        lineBreak = LineBreak.Simple,
    )
    val prefixStyle = MaterialTheme.typography.labelSmall.copy(
        fontSize = 10.sp,
        lineHeight = 14.sp,
        fontWeight = if (dark) MaterialTheme.typography.labelSmall.fontWeight else FontWeight.SemiBold,
    )
    BoxWithConstraints(modifier) {
        val bandWidth = (maxWidth * 0.036f).coerceIn(4.dp, 5.dp)
        val grooveFromEnd = bandWidth + 5.dp
        val contentEndPadding = grooveFromEnd + 6.dp
        JacketBackdrop(
            swatch = swatch,
            bandWidth = bandWidth,
            grooveFromEnd = grooveFromEnd,
            eInk = eInk,
            dark = dark,
            modifier = Modifier.fillMaxSize(),
        )
        if (!loading && !eInk) {
            // Keep the decorative glyph fully inset inside the open field to the left of the binding groove.
            val insetStart = 12.dp
            val insetEnd = grooveFromEnd + 12.dp
            val insetTop = 34.dp + slot.topOverlayInset
            val insetBottom = 22.dp
            val fieldWidth = (maxWidth - insetStart - insetEnd).coerceAtLeast(24.dp)
            val fieldHeight = (maxHeight - insetTop - insetBottom).coerceAtLeast(24.dp)
            val watermarkSize = with(density) { (minOf(fieldWidth, fieldHeight) * 0.60f).toSp() }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(start = insetStart, top = insetTop, end = insetEnd, bottom = insetBottom)
                    .clearAndSetSemantics {},
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = coverAnchorGlyph(slot.title),
                    fontSize = watermarkSize,
                    lineHeight = watermarkSize,
                    fontWeight = FontWeight.Bold,
                    color = swatch.band.copy(alpha = if (dark) 0.11f else 0.085f),
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 9.dp, top = 9.dp + slot.topOverlayInset, end = contentEndPadding, bottom = 7.dp)
                .then(slot.metadataModifier),
        ) {
            split.prefix?.let { prefix ->
                Text(
                    text = prefix,
                    modifier = Modifier.clearAndSetSemantics {},
                    style = prefixStyle,
                    color = if (eInk) TsuyomiEInkPalette.Ink else swatch.ink.copy(alpha = 0.66f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
            }
            Box(
                modifier = Modifier
                    .width(18.dp)
                    .height(1.5.dp)
                    .background(if (eInk) TsuyomiEInkPalette.Ink else swatch.band.copy(alpha = 0.48f)),
            )
            Spacer(Modifier.height(5.dp))
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val lineHeightDp = with(density) { titleStyle.lineHeight.toDp() }
                val maxLines = if (lineHeightDp > 0.dp) {
                    (maxHeight / lineHeightDp).toInt().coerceIn(1, 5)
                } else {
                    4
                }
                Text(
                    text = split.core,
                    modifier = if (split.prefix != null || split.core != slot.title) {
                        Modifier.semantics { this.text = AnnotatedString(slot.title) }
                    } else {
                        Modifier
                    },
                    style = titleStyle,
                    color = swatch.ink,
                    maxLines = maxLines,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom,
            ) {
                val supporting = slot.supportingText?.takeIf(String::isNotBlank)
                if (supporting != null) {
                    Text(
                        text = supporting,
                        modifier = Modifier.weight(1f).padding(end = 6.dp),
                        style = if (dark) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = if (eInk) TsuyomiEInkPalette.Ink else swatch.ink.copy(alpha = 0.72f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                if (!loading) {
                    TsuyomiFrontMark(
                        color = if (eInk) TsuyomiEInkPalette.Ink else swatch.ink.copy(alpha = 0.34f),
                        eInk = eInk,
                        modifier = Modifier.size(width = 16.dp, height = 12.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactFallbackCover(
    title: String,
    swatch: CoverJacketSwatch,
    loading: Boolean,
    eInk: Boolean,
    dark: Boolean,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    BoxWithConstraints(modifier) {
        val bandWidth = (maxWidth * 0.06f).coerceIn(3.dp, 6.dp)
        val grooveFromEnd = bandWidth + (maxWidth * 0.055f).coerceIn(3.dp, 7.dp)
        JacketBackdrop(
            swatch = swatch,
            bandWidth = bandWidth,
            grooveFromEnd = grooveFromEnd,
            eInk = eInk,
            dark = dark,
            modifier = Modifier.fillMaxSize(),
        )
        if (!loading) {
            val fieldWidth = (maxWidth - grooveFromEnd - 8.dp).coerceAtLeast(16.dp)
            val glyphSize = with(density) { (minOf(fieldWidth, maxHeight * 0.45f) * 0.56f).toSp() }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(end = grooveFromEnd)
                    .clearAndSetSemantics {},
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = coverAnchorGlyph(title),
                    fontSize = glyphSize,
                    lineHeight = glyphSize,
                    fontWeight = if (dark) FontWeight.SemiBold else FontWeight.ExtraBold,
                    color = if (eInk) TsuyomiEInkPalette.Ink else swatch.ink.copy(alpha = 0.80f),
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun TsuyomiFrontMark(
    color: Color,
    eInk: Boolean,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier) {
        val scale = minOf(size.width / TsuyomiBrandMarkPaths.WIDTH, size.height / TsuyomiBrandMarkPaths.HEIGHT)
        val offsetX = (size.width - TsuyomiBrandMarkPaths.WIDTH * scale) * 0.5f - TsuyomiBrandMarkPaths.MIN_X * scale
        val offsetY = (size.height - TsuyomiBrandMarkPaths.HEIGHT * scale) * 0.5f - TsuyomiBrandMarkPaths.MIN_Y * scale
        withTransform({
            translate(left = offsetX, top = offsetY)
            scale(scaleX = scale, scaleY = scale, pivot = Offset.Zero)
        }) {
            drawPath(TsuyomiBrandMarkPaths.outer, color = color)
            drawPath(
                TsuyomiBrandMarkPaths.page,
                color = if (eInk) color else color.copy(alpha = color.alpha * 0.52f),
            )
        }
    }
}
private val ZeroIntrinsicsMeasurePolicy = object : MeasurePolicy {
    override fun MeasureScope.measure(measurables: List<Measurable>, constraints: Constraints): MeasureResult {
        val placeables = measurables.map { it.measure(constraints) }
        val width = constraints.constrainWidth(placeables.maxOfOrNull { it.width } ?: 0)
        val height = constraints.constrainHeight(placeables.maxOfOrNull { it.height } ?: 0)
        return layout(width, height) { placeables.forEach { it.placeRelative(0, 0) } }
    }

    override fun IntrinsicMeasureScope.minIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int = 0
    override fun IntrinsicMeasureScope.maxIntrinsicWidth(measurables: List<IntrinsicMeasurable>, height: Int): Int = 0
    override fun IntrinsicMeasureScope.minIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int = 0
    override fun IntrinsicMeasureScope.maxIntrinsicHeight(measurables: List<IntrinsicMeasurable>, width: Int): Int = 0
}

private fun CoverUiState.fallbackSpec(): FallbackSpec = when (this) {
    is CoverUiState.Absent -> fallback
    is CoverUiState.Loading -> fallback
    is CoverUiState.Failed -> fallback
    is CoverUiState.Fallback -> spec
    is CoverUiState.Ready, is CoverUiState.StaleReady -> FallbackSpec("", null)
}
