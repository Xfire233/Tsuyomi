/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.ui.icons

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.vector.group
import androidx.compose.ui.unit.dp

data class MonochromeVectorPath(
    val data: String,
    val fill: Boolean,
    val evenOdd: Boolean,
    val stroke: Boolean,
    val strokeWidth: Float,
    val lineCap: StrokeCap,
    val lineJoin: StrokeJoin,
)

/**
 * Builds a centered, aspect-ratio-preserving 24dp monochrome [ImageVector] suitable for standard
 * Compose `Icon(..., tint = ...)` theming across light, dark, accent, and E-ink surfaces.
 */
fun buildMonochromeVectorIcon(
    name: String,
    minX: Float,
    minY: Float,
    viewportWidth: Float,
    viewportHeight: Float,
    paths: List<MonochromeVectorPath>,
): ImageVector? {
    if (viewportWidth <= 0f || viewportHeight <= 0f || paths.isEmpty()) return null
    val maxDim = maxOf(viewportWidth, viewportHeight)
    val scale = 24f / maxDim
    val offsetX = (24f - viewportWidth * scale) / 2f - minX * scale
    val offsetY = (24f - viewportHeight * scale) / 2f - minY * scale
    return runCatching {
        ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply {
            group(
                translationX = offsetX,
                translationY = offsetY,
                scaleX = scale,
                scaleY = scale,
            ) {
                paths.forEach { segment ->
                    val nodes = PathParser().parsePathString(segment.data).toNodes()
                    addPath(
                        pathData = nodes,
                        pathFillType = if (segment.evenOdd) PathFillType.EvenOdd else PathFillType.NonZero,
                        fill = if (segment.fill) SolidColor(Color.Black) else null,
                        stroke = if (segment.stroke) SolidColor(Color.Black) else null,
                        strokeLineWidth = if (segment.stroke) segment.strokeWidth else 0f,
                        strokeLineCap = segment.lineCap,
                        strokeLineJoin = segment.lineJoin,
                    )
                }
            }
        }.build()
    }.getOrNull()
}
