/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import org.tsuyomi.core.ui.icons.MonochromeVectorPath
import org.tsuyomi.core.ui.icons.buildMonochromeVectorIcon
import org.tsuyomi.source.extensionmanager.HxpSvgLineCap
import org.tsuyomi.source.extensionmanager.HxpSvgLineJoin
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage

internal object SourceIconCache {
    private const val MAX_ENTRIES = 64

    private class Entry(val icon: ImageVector?)

    private val entries = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean = size > MAX_ENTRIES
    }

    fun iconFor(verified: VerifiedHxpPackage): ImageVector? {
        val raw = verified.icon ?: return null
        synchronized(entries) {
            entries[verified.packageSha256]?.let { return it.icon }
        }
        val built = buildMonochromeVectorIcon(
            name = "source-icon:${verified.manifest.sourceId.value}",
            minX = raw.minX,
            minY = raw.minY,
            viewportWidth = raw.viewportWidth,
            viewportHeight = raw.viewportHeight,
            paths = raw.paths.map { path ->
                MonochromeVectorPath(
                    data = path.data,
                    fill = path.fill,
                    evenOdd = path.evenOdd,
                    stroke = path.stroke,
                    strokeWidth = path.strokeWidth,
                    lineCap = when (path.strokeLineCap) {
                        HxpSvgLineCap.BUTT -> StrokeCap.Butt
                        HxpSvgLineCap.ROUND -> StrokeCap.Round
                        HxpSvgLineCap.SQUARE -> StrokeCap.Square
                    },
                    lineJoin = when (path.strokeLineJoin) {
                        HxpSvgLineJoin.MITER -> StrokeJoin.Miter
                        HxpSvgLineJoin.ROUND -> StrokeJoin.Round
                        HxpSvgLineJoin.BEVEL -> StrokeJoin.Bevel
                    },
                )
            },
        )
        synchronized(entries) {
            entries.putIfAbsent(verified.packageSha256, Entry(built))?.let { return it.icon }
        }
        return built
    }
}
