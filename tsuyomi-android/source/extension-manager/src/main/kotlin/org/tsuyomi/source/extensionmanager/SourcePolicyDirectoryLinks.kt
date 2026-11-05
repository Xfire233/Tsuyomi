/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.net.URI

/** Closed evidence recognizer, not an HTML renderer or a source parser. Nothing raw survives admission. */
internal object SourcePolicyDirectoryLinks {
    private val inert = setOf("script", "style", "iframe", "object", "form", "noscript", "template", "textarea", "title", "xmp", "noembed", "plaintext", "select")
    private val void = setOf("area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr")
    private val whitespace = Regex("\\s+")
    private val nativeChapterPath = Regex("/forum/([0-9]{1,20})/([0-9]{1,20})\\.html")
    private val closedEnvelope = Regex("</body>\\s*</html>\\s*$", RegexOption.IGNORE_CASE)
    private val continuationLabels = setOf("next", "nextpage", "loadmore", "showmore", "more", "下一页", "下一頁", "下页", "下頁", "加载更多", "加載更多", "載入更多", "顯示更多", "显示更多", "更多")
    private class Tag(val name: String, val closing: Boolean, val selfClosing: Boolean, val attributes: Map<String, String>, val end: Int)

    fun chapterUrls(html: String, finalUrl: String, bookId: String, nativeOrigin: String?): Set<String> {
        require(html.length in 1..16 * 1024 * 1024)
        requireUtf8Bound(html)
        val base = URI(finalUrl)
        if (nativeOrigin != null) require(closedEnvelope.containsMatchIn(html))
        val urls = linkedSetOf<String>()
        val stack = ArrayList<String>()
        var regions = 0
        var complete = false
        var position = 0
        var tokens = 0
        var anchors = 0
        var activeAnchor = false
        var controlDepth = 0
        var controlText: StringBuilder? = null
        while (position < html.length) {
            val start = html.indexOf('<', position)
            if (start < 0) break
            controlText?.let { appendControlText(it, html, position, start) }
            require(++tokens <= 200_000)
            if (html.startsWith("<!--", start)) {
                val end = html.indexOf("-->", start + 4)
                require(end >= 0)
                position = end + 3
                continue
            }
            if (html.regionMatches(start, "<!doctype", 0, 9, ignoreCase = true)) {
                require(stack.isEmpty())
                val end = html.indexOf('>', start + 9)
                require(end >= 0 && end - start <= 4096)
                position = end + 1
                continue
            }
            val tag = parseTag(html, start, nativeOrigin != null)
            position = tag.end
            if (!tag.closing && tag.name in inert) {
                require(!tag.selfClosing)
                // Raw-text/inert bodies cannot create visible directory link evidence.
                val closeStart = closingInert(html, position, tag.name)
                val close = parseTag(html, closeStart)
                require(close.closing && close.name == tag.name)
                position = close.end
                continue
            }
            if (!tag.closing) {
                if (tag.name == "link" && tag.attributes["rel"]?.split(whitespace)?.any { it.equals("canonical", true) } == true) {
                    require(resolve(base, requireNotNull(tag.attributes["href"])) == finalUrl)
                }
                if (tag.name == "meta" && tag.attributes["property"] == "og:url") {
                    require(resolve(base, requireNotNull(tag.attributes["content"])) == finalUrl)
                }
                if (nativeOrigin != null) {
                    require(tag.attributes["rel"]?.split(whitespace)?.none { it.equals("next", true) } != false)
                    tag.attributes["href"]?.let { href ->
                        val raw = try { URI(href) } catch (_: java.net.URISyntaxException) { null }
                        require(raw == null || raw.isAbsolute || raw.rawAuthority != null || !raw.rawPath.isNullOrEmpty() || raw.rawQuery == null)
                        val target = try { raw?.let { base.resolve(it).normalize() } } catch (_: IllegalArgumentException) { null }
                        require(target == null || target.scheme != base.scheme || target.rawAuthority != base.rawAuthority ||
                            target.rawPath != base.rawPath || target.rawQuery == null)
                    }
                }
                if (tag.attributes["id"] == "chapterList") {
                    require("onclick" !in tag.attributes && "data-url" !in tag.attributes && "data-src" !in tag.attributes)
                    require(++regions == 1 && !complete && stack.isEmpty() && tag.name == "div" && !tag.selfClosing)
                    stack.add(tag.name)
                    continue
                }
            }
            if (stack.isEmpty()) continue
            require("onclick" !in tag.attributes && "data-url" !in tag.attributes && "data-src" !in tag.attributes)
            if (nativeOrigin != null) require(tag.attributes["rel"]?.split(whitespace)?.none { it.equals("next", true) } != false)
            if (tag.closing) {
                require(stack.last() == tag.name) { "Partial or ambiguous chapterList structure" }
                if (nativeOrigin != null && stack.size == controlDepth) {
                    controlText?.let {
                        require(it.toString().trimEnd('>', '›', '»', '→', '.', '…').lowercase(java.util.Locale.ROOT) !in continuationLabels)
                    }
                    controlDepth = 0
                    controlText = null
                }
                stack.removeAt(stack.lastIndex)
                if (tag.name == "a") { require(activeAnchor); activeAnchor = false }
                if (stack.isEmpty()) { require(!activeAnchor); complete = true }
                continue
            }
            var member = false
            if (tag.name == "a") {
                require(!activeAnchor && !tag.selfClosing && ++anchors <= 20_000)
                activeAnchor = true
                val href = tag.attributes["href"]
                // Discard the fragment first; only the closed native family may then discard one empty query.
                val transport = href?.substringBefore('#')?.let {
                    if (nativeOrigin != null && it.endsWith('?') && it.indexOf('?') == it.lastIndex) it.dropLast(1) else it
                }
                val raw = transport?.let { try { URI(it) } catch (_: java.net.URISyntaxException) { null } }
                val native = raw?.rawPath?.let { nativeChapterPath.matchEntire(it) }
                val resolved = raw?.let { base.resolve(it) }
                val nativeMember = raw != null && native != null && resolved != null &&
                    (nativeOrigin != null || native.groupValues[1] == bookId) &&
                    (raw.isAbsolute || raw.rawAuthority != null || transport == raw.rawPath) &&
                    resolved.scheme == base.scheme && resolved.rawAuthority == base.rawAuthority && resolved.rawQuery == null &&
                    transport == transport?.trim() && resolved.toASCIIString() == resolved.normalize().toASCIIString()
                val nativeFragment = nativeMember && href != null && '#' in href
                if (nativeOrigin != null && href != null && href.contains("/forum/")) {
                    require(nativeMember && resolved != null && "${resolved.scheme}://${resolved.rawAuthority}" == nativeOrigin)
                    urls.add(resolved.toASCIIString())
                    member = true
                }
                if (!nativeFragment && href != null && (href.contains("wenku8", ignoreCase = true) || href.contains("/novel/", ignoreCase = true))) {
                    val url = resolve(base, href, exactExternal = true)
                    val identity = "wenku8:" + url.replace(":", "%3A").replace("/", "%2F")
                    if (SourcePolicyWenku8.isExternal(url, "") || URI(url).path.orEmpty().contains("/novel/")) {
                        SourcePolicyWenku8.extract(url, identity)
                        urls.add(url)
                        member = true
                    }
                }
            }
            if (nativeOrigin != null && (tag.name == "a" || tag.name == "button")) {
                require(controlDepth == 0 && !tag.selfClosing)
                controlDepth = stack.size + 1
                controlText = if (member) null else StringBuilder()
            }
            if (tag.name !in void) {
                require(!tag.selfClosing && stack.size < 96)
                stack.add(tag.name)
            }
        }
        require(regions == 1 && complete && stack.isEmpty() && !activeAnchor) { "Missing or partial chapterList evidence" }
        return urls
    }

    /** Retain only a bounded normalized control label, never an unbounded HTML text node. */
    private fun appendControlText(label: StringBuilder, html: String, start: Int, end: Int) {
        var position = start
        while (position < end && label.length <= 32) {
            val char = html[position++]
            if (char == '&') {
                var close = position
                while (close < end && close - position < 16 && html[close] != ';') close++
                if (close < end && html[close] == ';' && close - position < 16) {
                    val entity = html.substring(position - 1, close + 1)
                    val decoded = if (entity == "&nbsp;") " " else decodeEntities(entity)
                    for (value in decoded) if (!value.isWhitespace() && label.length <= 32) label.append(value)
                    position = close + 1
                    continue
                }
            }
            if (!char.isWhitespace()) label.append(char)
        }
    }

    private fun closingInert(html: String, start: Int, name: String): Int {
        var position = start
        while (true) {
            val candidate = html.indexOf("</", position)
            require(candidate >= 0) { "Partial inert HTML region" }
            val end = candidate + 2 + name.length
            if (end < html.length && html.regionMatches(candidate + 2, name, 0, name.length, ignoreCase = true) &&
                (html[end].isWhitespace() || html[end] == '>')) return candidate
            position = candidate + 2
        }
    }

    private fun requireUtf8Bound(text: String) {
        var index = 0
        var bytes = 0
        while (index < text.length) {
            val char = text[index++]
            bytes += when {
                char.code < 0x80 -> 1
                char.code < 0x800 -> 2
                Character.isHighSurrogate(char) -> {
                    require(index < text.length && Character.isLowSurrogate(text[index++]))
                    4
                }
                else -> { require(!Character.isLowSurrogate(char)); 3 }
            }
            require(bytes <= 16 * 1024 * 1024)
        }
    }

    private fun parseTag(html: String, start: Int, nativeEvidence: Boolean = false): Tag {
        var position = start + 1
        val closing = html.getOrNull(position) == '/'
        if (closing) position++
        val nameStart = position
        require(html.getOrNull(position)?.let { it in 'a'..'z' || it in 'A'..'Z' } == true)
        while (html.getOrNull(position)?.let { it.isLetterOrDigit() || it in ":-" } == true) position++
        require(position - nameStart <= 64)
        val name = html.substring(nameStart, position).lowercase(java.util.Locale.ROOT)
        val attributes = linkedMapOf<String, String>()
        var attributeCount = 0
        while (true) {
            require(position - start <= 16 * 1024 && position < html.length)
            while (html.getOrNull(position)?.isWhitespace() == true) position++
            require(position - start <= 16 * 1024 && position < html.length)
            val char = html.getOrNull(position)
            if (char == '>') return Tag(name, closing, false, attributes, position + 1)
            if (char == '/' && html.getOrNull(position + 1) == '>') {
                require(!closing)
                return Tag(name, false, true, attributes, position + 2)
            }
            require(!closing && char != null)
            require(++attributeCount <= 64) { "Too many HTML attributes" }
            val keyStart = position
            // Quotes and other punctuation are literal name characters, not value or markup delimiters.
            while (html.getOrNull(position)?.let { !it.isWhitespace() && it !in "=/>" } == true) position++
            require(position > keyStart && position - keyStart <= 128)
            val key = html.substring(keyStart, position).lowercase(java.util.Locale.ROOT)
            while (html.getOrNull(position)?.isWhitespace() == true) position++
            var value = ""
            if (html.getOrNull(position) == '=') {
                position++
                while (html.getOrNull(position)?.isWhitespace() == true) position++
                val quote = html.getOrNull(position)
                if (quote == '\'' || quote == '"') {
                    position++
                    val valueStart = position
                    while (html.getOrNull(position) != quote) {
                        require(position < html.length && position - valueStart <= 4096 && html[position] != '<')
                        position++
                    }
                    value = html.substring(valueStart, position++)
                } else {
                    val valueStart = position
                    while (html.getOrNull(position)?.let { !it.isWhitespace() && it != '>' } == true) {
                        require(position - valueStart <= 4096 && html[position] !in "\"'<`=")
                        position++
                    }
                    require(position > valueStart)
                    value = html.substring(valueStart, position)
                }
            }
            when (key) {
                "id", "href", "rel", "property", "content" ->
                    require(attributes.put(key, decodeEntities(value)) == null) { "Duplicate or ambiguous HTML evidence attributes" }
                "onclick", "data-url", "data-src" -> if (nativeEvidence)
                    require(attributes.put(key, decodeEntities(value)) == null) { "Duplicate or ambiguous HTML evidence attributes" }
            }
        }
    }

    private fun resolve(base: URI, href: String, exactExternal: Boolean = false): String {
        val value = href.trim { it == ' ' || it in '\u0009'..'\u000D' }
        require(value.length in 1..4096 && value.none { it.code < 32 || it.code == 127 || it == '\\' })
        val raw = URI.create(value)
        require(raw.rawUserInfo == null && raw.rawFragment == null)
        if (exactExternal) {
            // Character references were decoded once; raw origin/path aliases must not gain proof through resolution.
            require(raw.isAbsolute && raw.scheme == "https" && raw.rawAuthority == raw.host)
            require(value == raw.toASCIIString() && value == raw.normalize().toASCIIString())
        }
        return base.resolve(raw).toASCIIString()
    }

    private fun decodeEntities(raw: String): String {
        if ('&' !in raw) return raw
        val result = StringBuilder(raw.length)
        var position = 0
        while (position < raw.length) {
            if (raw[position] != '&') { result.append(raw[position++]); continue }
            val end = raw.indexOf(';', position + 1)
            // Literal query separators are not character references. Unknown references remain literal,
            // so they can never turn into a hidden admitted origin/URL after a second decoding step.
            if (end < 0 || end - position > 16) { result.append(raw[position++]); continue }
            val token = raw.substring(position + 1, end)
            val decoded = when (token) {
                "amp" -> '&'.code; "quot" -> '"'.code; "apos" -> '\''.code; "lt" -> '<'.code; "gt" -> '>'.code
                "colon" -> ':'.code; "sol" -> '/'.code; "period" -> '.'.code
                else -> if (token.startsWith("#x", true) && token.length > 2 && token.substring(2).all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) token.substring(2).toIntOrNull(16)
                    else if (token.startsWith('#') && token.length > 1 && token.substring(1).all { it in '0'..'9' }) token.substring(1).toIntOrNull() else null
            }
            if (decoded == null) { result.append(raw[position++]); continue }
            require(decoded in 1..0x10ffff && decoded !in 0xd800..0xdfff)
            result.appendCodePoint(decoded)
            position = end + 1
        }
        return result.toString()
    }
}
