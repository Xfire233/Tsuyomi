/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import kotlin.math.abs

enum class HxpSvgLineCap { BUTT, ROUND, SQUARE }

enum class HxpSvgLineJoin { MITER, ROUND, BEVEL }

data class HxpSvgPath(
    val data: String,
    val fill: Boolean,
    val evenOdd: Boolean,
    val stroke: Boolean,
    val strokeWidth: Float,
    val strokeLineCap: HxpSvgLineCap,
    val strokeLineJoin: HxpSvgLineJoin,
)

/** Verified static monochrome vector icon decoded from an `.hxp` `display.icon` entry. */
data class HxpMonochromeSvgIcon(
    val minX: Float,
    val minY: Float,
    val viewportWidth: Float,
    val viewportHeight: Float,
    val paths: List<HxpSvgPath>,
)

internal object HxpMonochromeSvgIconParser {
    const val MAX_BYTES = 16 * 1024
    const val MAX_PATHS = 32
    const val MAX_PATH_DATA_LENGTH = 12 * 1024
    private const val MAX_COORDINATE = 100_000f
    private const val SVG_NAMESPACE = "http://www.w3.org/2000/svg"
    private val SVG_ATTRS = setOf("xmlns", "viewBox", "width", "height", "fill")
    private val PATH_ATTRS = setOf("d", "fill", "fill-rule", "stroke", "stroke-width", "stroke-linecap", "stroke-linejoin")
    private val DECIMAL = Regex("^[+-]?(?:\\d+\\.?\\d*|\\.\\d+)$")
    private val DIMENSION = Regex("^(?:\\d+\\.?\\d*|\\.\\d+)(?:px)?$")
    private val VIEWBOX_SEPARATOR = Regex("[ \\t\\r\\n,]+")

    fun parse(bytes: ByteArray): HxpMonochromeSvgIcon {
        if (bytes.size !in 1..MAX_BYTES) invalid()
        val text = runCatching {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        }.getOrElse { invalid() }
        if ('\u0000' in text || "<!" in text || '&' in text) invalid()

        val cursor = Cursor(text)
        cursor.skipWs()
        if (cursor.startsWith("<?")) {
            cursor.pos += 2
            if (!cursor.startsWith("xml") || !cursor.peek(3).isXmlWs()) invalid()
            val end = text.indexOf("?>", cursor.pos)
            if (end < 0 || '<' in text.substring(cursor.pos, end)) invalid()
            cursor.pos = end + 2
            cursor.skipWs()
        }
        if (text.indexOf("<?", cursor.pos) >= 0) invalid()

        val (svgTag, svgSelfClosing) = cursor.readStartTag("svg", SVG_ATTRS)
        if (svgSelfClosing) invalid()
        svgTag["xmlns"]?.let { if (it != SVG_NAMESPACE) invalid() }
        svgTag["width"]?.let(::validateDimension)
        svgTag["height"]?.let(::validateDimension)
        val rootFill = parsePaint(svgTag["fill"], defaultPainted = true)
        val (minX, minY, viewportWidth, viewportHeight) = parseViewBox(svgTag["viewBox"] ?: invalid())
        val maxDim = maxOf(viewportWidth, viewportHeight)

        val paths = mutableListOf<HxpSvgPath>()
        while (true) {
            cursor.skipWs()
            if (cursor.tryReadEndTag("svg")) break
            if (paths.size >= MAX_PATHS) invalid()
            val (attrs, selfClosing) = cursor.readStartTag("path", PATH_ATTRS)
            if (!selfClosing) {
                cursor.skipWs()
                if (!cursor.tryReadEndTag("path")) invalid()
            }
            val data = attrs["d"] ?: invalid()
            validatePathData(data)
            val fill = parsePaint(attrs["fill"], defaultPainted = rootFill)
            val evenOdd = when (attrs["fill-rule"]) {
                null, "nonzero" -> false
                "evenodd" -> true
                else -> invalid()
            }
            val stroke = parsePaint(attrs["stroke"], defaultPainted = false)
            val strokeWidth = attrs["stroke-width"]?.let { raw ->
                parseDecimal(raw).also { if (it <= 0f || it > maxDim) invalid() }
            }
            if (stroke && strokeWidth == null) invalid()
            if (!fill && !stroke) invalid()
            val lineCap = when (attrs["stroke-linecap"]) {
                null, "butt" -> HxpSvgLineCap.BUTT
                "round" -> HxpSvgLineCap.ROUND
                "square" -> HxpSvgLineCap.SQUARE
                else -> invalid()
            }
            val lineJoin = when (attrs["stroke-linejoin"]) {
                null, "miter" -> HxpSvgLineJoin.MITER
                "round" -> HxpSvgLineJoin.ROUND
                "bevel" -> HxpSvgLineJoin.BEVEL
                else -> invalid()
            }
            paths += HxpSvgPath(
                data = data,
                fill = fill,
                evenOdd = evenOdd,
                stroke = stroke,
                strokeWidth = strokeWidth ?: 0f,
                strokeLineCap = lineCap,
                strokeLineJoin = lineJoin,
            )
        }
        cursor.skipWs()
        if (cursor.pos != text.length || paths.isEmpty()) invalid()
        return HxpMonochromeSvgIcon(
            minX = minX,
            minY = minY,
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight,
            paths = java.util.Collections.unmodifiableList(paths),
        )
    }

    private fun parsePaint(raw: String?, defaultPainted: Boolean): Boolean = when (raw) {
        null -> defaultPainted
        "currentColor" -> true
        "none" -> false
        else -> invalid()
    }

    private fun validateDimension(raw: String) {
        if (!DIMENSION.matches(raw)) invalid()
        val numeric = raw.removeSuffix("px").toFloatOrNull() ?: invalid()
        if (!numeric.isFinite() || numeric <= 0f || numeric > MAX_COORDINATE) invalid()
    }

    private fun parseDecimal(raw: String): Float {
        if (!DECIMAL.matches(raw)) invalid()
        val value = raw.toFloatOrNull() ?: invalid()
        if (!value.isFinite() || abs(value) > MAX_COORDINATE) invalid()
        return value
    }

    private fun parseViewBox(raw: String): FloatArray {
        val trimmed = raw.trim { it.isXmlWs() }
        if (trimmed.isEmpty() || trimmed.startsWith(',') || trimmed.endsWith(',')) invalid()
        val parts = trimmed.split(VIEWBOX_SEPARATOR)
        if (parts.size != 4) invalid()
        val values = FloatArray(4) { index -> parseDecimal(parts[index]) }
        if (values[2] <= 0f || values[3] <= 0f) invalid()
        return values
    }

    private fun validatePathData(data: String) {
        if (data.length !in 1..MAX_PATH_DATA_LENGTH) invalid()
        var firstNonWs: Char? = null
        for (ch in data) {
            if (ch.isXmlWs()) continue
            if (firstNonWs == null) firstNonWs = ch
            if (!ch.isSvgPathChar()) invalid()
        }
        if (firstNonWs != 'M' && firstNonWs != 'm') invalid()
    }

    private class Cursor(private val text: String) {
        var pos: Int = 0

        fun peek(offset: Int = 0): Char = text.getOrElse(pos + offset) { '\u0000' }

        fun startsWith(prefix: String): Boolean = text.startsWith(prefix, pos)

        fun skipWs() {
            while (pos < text.length && text[pos].isXmlWs()) pos++
        }

        fun readStartTag(expectedName: String, allowedAttrs: Set<String>): Pair<Map<String, String>, Boolean> {
            if (!startsWith("<$expectedName")) invalid()
            pos += 1 + expectedName.length
            val boundary = peek()
            if (!boundary.isXmlWs() && boundary != '>' && boundary != '/') invalid()
            val attrs = linkedMapOf<String, String>()
            while (true) {
                val hadWs = pos < text.length && text[pos].isXmlWs()
                skipWs()
                when {
                    startsWith("/>") -> {
                        pos += 2
                        return attrs to true
                    }
                    peek() == '>' -> {
                        pos += 1
                        return attrs to false
                    }
                    else -> {
                        if (!hadWs) invalid()
                        val nameStart = pos
                        while (pos < text.length && text[pos].isAttrNameChar()) pos++
                        if (pos == nameStart) invalid()
                        val name = text.substring(nameStart, pos)
                        if (name !in allowedAttrs || name in attrs) invalid()
                        skipWs()
                        if (peek() != '=') invalid()
                        pos++
                        skipWs()
                        val quote = peek()
                        if (quote != '"' && quote != '\'') invalid()
                        pos++
                        val valueStart = pos
                        while (pos < text.length && text[pos] != quote) {
                            if (text[pos] == '<') invalid()
                            pos++
                        }
                        if (pos >= text.length) invalid()
                        attrs[name] = text.substring(valueStart, pos)
                        pos++
                    }
                }
            }
        }

        fun tryReadEndTag(expectedName: String): Boolean {
            if (!startsWith("</$expectedName")) return false
            val afterName = pos + 2 + expectedName.length
            var scan = afterName
            while (scan < text.length && text[scan].isXmlWs()) scan++
            if (scan >= text.length || text[scan] != '>') invalid()
            pos = scan + 1
            return true
        }
    }

    private fun Char.isXmlWs(): Boolean = this == ' ' || this == '\t' || this == '\r' || this == '\n'

    private fun Char.isAttrNameChar(): Boolean = this in 'a'..'z' || this in 'A'..'Z' || this == '-'

    private fun Char.isSvgPathChar(): Boolean = when (this) {
        in '0'..'9', '.', ',', '+', '-',
        'M', 'm', 'L', 'l', 'H', 'h', 'V', 'v',
        'C', 'c', 'S', 's', 'Q', 'q', 'T', 't',
        'A', 'a', 'Z', 'z',
        -> true
        else -> false
    }

    private fun invalid(): Nothing = throw HxpVerificationException(HxpVerificationError.INVALID_MANIFEST)
}
