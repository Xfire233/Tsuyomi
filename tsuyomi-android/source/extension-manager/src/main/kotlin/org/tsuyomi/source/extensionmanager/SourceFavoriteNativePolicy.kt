/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.net.URLEncoder
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.UUID
import kotlinx.serialization.json.*
import org.tsuyomi.core.network.ProtectedSourceNativeRule
import org.tsuyomi.core.network.ProtectedSourceSurface
import org.tsuyomi.core.network.ProtectedSourceTransaction
import org.tsuyomi.shared.sourcecontract.NetworkMethod
import org.tsuyomi.shared.sourcecontract.SourceNetworkResponse

/** Native values, never a source-built request or copied HTML field map. */
internal class SourceFavoriteNativePolicy(policy: SourcePolicyV1?) {
    private val rules = java.util.IdentityHashMap<SourcePolicyRequest, ProtectedSourceNativeRule>()
    init {
        listOfNotNull(policy?.favorites?.add, policy?.favorites?.remove).forEach { sequence ->
            listOf(sequence.stateRead, sequence.verifyRead, sequence.mutate).plus(listOfNotNull(sequence.preflight?.request)).forEach { request ->
                rules[request] = ProtectedSourceNativeRule(request.destination.surface(), request.method, request.referrer?.surface(),
                    request.redirects.map { it.surface() }, request.headers.map { it.name }.toSet() + if (request.accept == null) emptySet() else setOf("accept"),
                    request === sequence.mutate,
                    if (request === sequence.preflight?.request) requireNotNull(sequence.preflight).response.maxBytes * 2 + 3 else null)
            }
        }
    }
    val grantedRules: List<ProtectedSourceNativeRule> get() = rules.values.toList()

    suspend fun request(session: ProtectedSourceTransaction, request: SourcePolicyRequest, lease: SourceFavoriteWriteLease,
        inputs: Map<SourcePolicyBindingName, String?>, secrets: NativeFavoriteSecrets? = null,
        admission: suspend () -> Unit, acceptance: suspend () -> Unit = {}): SourceNetworkResponse {
        admission()
        secrets?.validate(lease)
        val resolved = mutableSetOf<String>()
        fun value(part: SourcePolicyValue, path: Boolean = false): String = when (part) {
            is SourcePolicyValue.Literal -> part.value.also { require(it.none { char -> Character.isISOControl(char) }) }
            is SourcePolicyValue.FilterValue -> error("Favorite filter binding")
            is SourcePolicyValue.Template -> {
                require(path)
                part.parts.joinToString("") { value(it, true) }.also { SourceProjectionJsonCodec.text(it, 1024, bytes = true) }
            }
            is SourcePolicyValue.Secret -> {
                require(!path && resolved.add(part.slot)); requireNotNull(secrets).value(part.slot, lease)
            }
            is SourcePolicyValue.Binding -> requireNotNull(inputs[part.name]).also { raw ->
                SourceProjectionJsonCodec.text(raw, 1024, bytes = true)
                require(raw.none { Character.isISOControl(it) })
                if (part.type == SourcePolicyBindingType.POSITIVE_INTEGER) require(raw.matches(Regex("[1-9][0-9]{0,9}")) && raw.toLong() <= 1_000_000_000)
                if (part.type == SourcePolicyBindingType.ACTION) require(raw == "add" || raw == "remove")
                if (path) require(raw != "." && raw != ".." && raw.none { it in "/\\?#%" })
            }
        }
        var rawSize = 0
        fun count(raw: String) { rawSize += raw.encodeToByteArray().size; require(rawSize <= 65536) }
        fun uri(rule: SourcePolicyUri): String {
            val path = rule.path.joinToString("/") { part ->
                require(part !is SourcePolicyValue.Secret)
                value(part, true).encodeToByteArray().joinToString("") { byte ->
                    val c = byte.toInt() and 255
                    if (c in 65..90 || c in 97..122 || c in 48..57 || c in setOf(45, 46, 95, 126)) c.toChar().toString() else "%%%02X".format(c)
                }
            }
            val charset = rule.queryEncoding.charset()
            val query = rule.query.mapNotNull { field ->
                require(field.value !is SourcePolicyValue.Secret)
                val binding = field.value as? SourcePolicyValue.Binding
                if (field.presence == SourcePolicyPresence.WHEN_PRESENT && binding?.name == SourcePolicyBindingName.CURSOR && inputs[binding.name] == null) null
                else { val raw = value(field.value); count(field.name); count(raw); "${encode(field.name, charset)}=${encode(raw, charset)}" }
            }.joinToString("&")
            require(query.encodeToByteArray().size <= 65536)
            return rule.origin.canonical + "/" + path + if (query.isEmpty()) "" else "?$query"
        }
        val url = uri(request.destination)
        val referrer = request.referrer?.let(::uri)
        val redirects = request.redirects.map(::uri)
        val headers = linkedMapOf<String, String>()
        request.accept?.let { headers["Accept"] = it }
        request.headers.forEach { header ->
            require(resolved.add(header.slot))
            val raw = header.prefix + requireNotNull(secrets).value(header.slot, lease)
            require(raw.none { it.code < 32 || it.code == 127 }); count(header.name); count(raw)
            headers[header.name] = raw
        }
        var contentType: String? = null
        val body = request.body?.let { bodyRule ->
            val fields = bodyRule.fields.map { field ->
                val raw = value(field.value); count(field.name); count(raw); field.name to raw
            }
            when (bodyRule.encoding) {
                SourcePolicyBodyEncoding.MULTIPART_UTF8 -> {
                    val boundary = "tsuyomi-" + UUID.randomUUID().toString()
                    contentType = "multipart/form-data; boundary=$boundary"
                    buildString {
                        fields.forEach { (name, raw) ->
                            require(name.none { it in "\"\\\r\n" } && !raw.contains(boundary))
                            append("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$raw\r\n")
                        }
                        append("--$boundary--\r\n")
                    }.encodeToByteArray()
                }
                else -> {
                    val charset = bodyRule.encoding.charset()
                    contentType = "application/x-www-form-urlencoded; charset=${charset.name()}"
                    fields.joinToString("&") { (name, raw) -> "${encode(name, charset)}=${encode(raw, charset)}" }.encodeToByteArray()
                }
            }
        }
        try {
            require((body?.size ?: 0) + headers.entries.sumOf { it.key.encodeToByteArray().size + it.value.encodeToByteArray().size } + (java.net.URI(url).rawQuery?.encodeToByteArray()?.size ?: 0) <= 65536)
            require(resolved == secrets?.ids.orEmpty())
            secrets?.validate(lease)
            val response = session.request(requireNotNull(rules[request]), url, headers, body, contentType, request.decode, referrer, redirects) {
                admission(); secrets?.validate(lease)
                // The native slots and direct token are retired together at the last physical handoff.
                acceptance()
                secrets?.validate(lease)
                secrets?.consume()
            }
            admission()
            return response
        } finally { body?.fill(0); headers.clear() }
    }
}

internal class NativeFavoriteSecrets private constructor(
    private val entries: MutableMap<String, Entry>, private val now: () -> Long,
    private val owner: SourceFavoriteWriteLease,
) {
    private val nonce = owner.nonce
    private class Entry(val value: CharArray, val expires: Long)
    val ids: Set<String> get() = entries.keys.toSet()
    fun validate(lease: SourceFavoriteWriteLease) { require(lease === owner && lease.nonce == nonce && entries.isNotEmpty() && entries.values.all { now() < it.expires }) }
    fun value(id: String, lease: SourceFavoriteWriteLease): String { validate(lease); return String(requireNotNull(entries[id]).value) }
    fun consume() = destroy()
    fun destroy() { entries.values.forEach { it.value.fill('\u0000') }; entries.clear() }
    companion object {
        fun extract(rule: SourcePolicyResponse, response: SourceNetworkResponse, lease: SourceFavoriteWriteLease,
            inputs: Map<SourcePolicyBindingName, String?>, now: () -> Long): NativeFavoriteSecrets {
            require(response.status in rule.statuses && response.headers["content-type"]?.substringBefore(';')?.trim()?.lowercase(java.util.Locale.ROOT) == rule.mediaType)
            val raw = requireNotNull(response.text)
            require(raw.encodeToByteArray().size <= rule.maxBytes && rule.slots.size + rule.identityAssertions.size <= rule.maxFields)
            // JSON is validated as a whole before any path is traversed, including duplicate siblings.
            val needsJson = rule.slots.any { it.extract is SourcePolicyExtraction.JsonStringField } || rule.identityAssertions.any { it.extract is SourcePolicyExtraction.JsonStringField }
            val json = if (needsJson) SourceProjectionJsonCodec.decode(raw) else null
            fun extract(primitive: SourcePolicyExtraction, maximum: Int): String {
                val value = when (primitive) {
                    is SourcePolicyExtraction.LiteralMarkers -> bounded(raw, primitive.before, primitive.after)
                    is SourcePolicyExtraction.JsonStringField -> {
                        var element: JsonElement = requireNotNull(json)
                        primitive.path.forEach { key -> element = requireNotNull((element as? JsonObject)?.get(key)) }
                        require((element as? JsonPrimitive)?.isString == true); element.jsonPrimitive.content
                    }
                    is SourcePolicyExtraction.HtmlHiddenField -> hidden(raw, primitive)
                    is SourcePolicyExtraction.HtmlBoundFormHiddenField -> boundHidden(raw, primitive, inputs)
                }
                require(value.none { Character.isISOControl(it) })
                return SourceProjectionJsonCodec.text(value, maximum, bytes = true)
            }
            rule.identityAssertions.forEach { assertion -> require(extract(assertion.extract, assertion.maxBytes) == requireNotNull(inputs[assertion.binding])) }
            require(if (rule.credentialBound) rule.identityAssertions.isEmpty() else
                rule.identityAssertions.any { it.binding == SourcePolicyBindingName.ACCOUNT_ID })
            val entries = mutableMapOf<String, Entry>()
            try {
                rule.slots.forEach { slot ->
                    val value = extract(slot.extract, slot.maxBytes)
                    require(entries.put(slot.id, Entry(value.toCharArray(), now() + slot.lifetimeMs * 1_000_000L)) == null)
                }
                return NativeFavoriteSecrets(entries, now, lease)
            } catch (error: Throwable) { entries.values.forEach { it.value.fill('\u0000') }; entries.clear(); throw error }
        }
    }
}

private fun SourcePolicyUri.surface() = ProtectedSourceSurface(origin, path.map { (it as? SourcePolicyValue.Literal)?.value })
private fun SourcePolicyQueryEncoding.charset(): Charset = Charset.forName(when (this) {
    SourcePolicyQueryEncoding.UTF8 -> "UTF-8"; SourcePolicyQueryEncoding.GB18030 -> "GB18030"; SourcePolicyQueryEncoding.BIG5_HKSCS -> "Big5-HKSCS"
})
private fun SourcePolicyBodyEncoding.charset(): Charset = Charset.forName(when (this) {
    SourcePolicyBodyEncoding.URLENCODED_UTF8 -> "UTF-8"; SourcePolicyBodyEncoding.URLENCODED_GB18030 -> "GB18030"; SourcePolicyBodyEncoding.URLENCODED_BIG5_HKSCS -> "Big5-HKSCS"
    SourcePolicyBodyEncoding.MULTIPART_UTF8 -> error("Multipart has no form codec")
})
private fun encode(raw: String, charset: Charset): String {
    charset.newEncoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(raw))
    return URLEncoder.encode(raw, charset.name())
}
private fun bounded(raw: String, before: String, after: String): String {
    val start = raw.indexOf(before)
    require(start >= 0 && raw.indexOf(before, start + 1) == -1)
    val end = raw.indexOf(after, start + before.length)
    require(end >= 0 && raw.indexOf(after) == end && raw.indexOf(after, end + 1) == -1)
    return raw.substring(start + before.length, end)
}

private fun asciiAt(raw: String, index: Int, expected: String): Boolean = index >= 0 && index + expected.length <= raw.length && expected.indices.all { offset ->
    val actual = raw[index + offset]
    (if (actual in 'A'..'Z') actual + 32 else actual) == expected[offset]
}
private fun tagEnd(raw: String, start: Int): Int {
    var quote: Char? = null
    for (index in start + 1 until raw.length) {
        val c = raw[index]
        if (quote != null) { if (c == quote) quote = null }
        else if (c == '\'' || c == '"') quote = c
        else if (c == '>') return index
        else require(c != '<')
    }
    error("Malformed native form tag")
}
/** Literal form delimiters must identify actual markup, never text in script/comment/attributes. */
private fun safeFormContext(raw: String, target: Int) {
    var cursor = 0
    var formOpen = false
    while (cursor < target) {
        val start = raw.indexOf('<', cursor)
        if (start < 0 || start >= target) break
        if (raw.startsWith("<!--", start)) {
            val end = raw.indexOf("-->", start + 4)
            require(end >= 0 && end + 3 <= target); cursor = end + 3; continue
        }
        val end = tagEnd(raw, start)
        require(end < target)
        var index = start + 1
        val closing = raw.getOrNull(index) == '/'
        if (closing) index++
        val nameStart = index
        while (raw.getOrNull(index)?.let { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' } == true) index++
        val name = raw.substring(nameStart, index).lowercase(java.util.Locale.ROOT)
        if (name == "form") {
            if (closing) { require(formOpen); formOpen = false }
            else { require(!formOpen); formOpen = true }
        }
        cursor = end + 1
        if (!closing && name in setOf("script", "style", "textarea", "title", "xmp", "iframe", "noembed", "noframes", "noscript", "plaintext")) {
            require(name != "plaintext")
            var candidate = cursor
            while (true) {
                candidate = raw.indexOf('<', candidate)
                require(candidate >= 0 && candidate < target)
                if (asciiAt(raw, candidate, "</$name") && raw.getOrNull(candidate + name.length + 2)?.let { it.isWhitespace() || it == '>' } == true) break
                candidate++
            }
            cursor = tagEnd(raw, candidate) + 1
            require(cursor <= target)
        }
    }
    require(!formOpen)
}

private fun nativeAttributes(raw: String, start: Int, closing: Boolean, strict: Boolean = false): Pair<Map<String, String?>, Int> {
    var cursor = start
    val attributes = mutableMapOf<String, String?>()
    while (true) {
        val separated = raw.getOrNull(cursor)?.let { if (strict) htmlSpace(it) else it.isWhitespace() } == true
        while (raw.getOrNull(cursor)?.let { if (strict) htmlSpace(it) else it.isWhitespace() } == true) cursor++
        require(cursor < raw.length)
        if (raw[cursor] == '>' || raw.startsWith("/>", cursor)) {
            cursor += if (raw[cursor] == '>') 1 else 2
            return attributes to cursor
        }
        require(!closing && (!strict || separated))
        val attrStart = cursor
        while (raw.getOrNull(cursor)?.let { if (strict) it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "-_:" else it.isLetterOrDigit() || it in "-_:" } == true) cursor++
        require(cursor > attrStart)
        val attribute = raw.substring(attrStart, cursor).lowercase(java.util.Locale.ROOT)
        require(!attributes.containsKey(attribute))
        val attributeEnd = cursor
        while (raw.getOrNull(cursor)?.let { if (strict) htmlSpace(it) else it.isWhitespace() } == true) cursor++
        var value: String? = null
        if (raw.getOrNull(cursor) == '=') {
            cursor++
            while (raw.getOrNull(cursor)?.let { if (strict) htmlSpace(it) else it.isWhitespace() } == true) cursor++
            val quote = raw.getOrNull(cursor)
            if (quote == '\'' || quote == '"') {
                val valueStart = ++cursor
                val end = raw.indexOf(quote, cursor); require(end >= 0)
                value = raw.substring(valueStart, end); cursor = end + 1
            } else {
                val valueStart = cursor
                while (raw.getOrNull(cursor)?.let { !(if (strict) htmlSpace(it) else it.isWhitespace()) && it != '>' && (strict || !raw.startsWith("/>", cursor)) } == true) cursor++
                require(cursor > valueStart)
                value = raw.substring(valueStart, cursor)
                require(value.none { it in "\"'<=`" })
            }
        } else if (strict) cursor = attributeEnd
        attributes[attribute] = value
    }
}

/** Small conservative tokenizer. No script/CSS/DOM interpretation, regex selection or copied fields. */
private fun hidden(raw: String, rule: SourcePolicyExtraction.HtmlHiddenField): String {
    val region = bounded(raw, rule.formStart, rule.formEnd)
    val start = raw.indexOf(rule.formStart)
    val end = start + rule.formStart.length + region.length
    require(asciiAt(raw, start, "<form") && raw.getOrNull(start + 5)?.let { it.isWhitespace() || it == '>' } == true)
    val opening = nativeAttributes(raw, start + 5, false)
    require(opening.second == start + rule.formStart.length && !rule.formStart.endsWith("/>"))
    require(rule.formEnd.startsWith("</") && rule.formEnd.endsWith('>') && rule.formEnd.substring(2, rule.formEnd.length - 1).trim().lowercase(java.util.Locale.ROOT) == "form")
    safeFormContext(raw, start)
    require(end == raw.indexOf(rule.formEnd))
    val name = rule.name
    var cursor = 0
    var found: String? = null
    while (cursor < region.length) {
        val start = region.indexOf('<', cursor)
        if (start < 0) break
        cursor = start + 1
        if (region.startsWith("!--", cursor)) {
            val end = region.indexOf("-->", cursor + 3); require(end >= 0); cursor = end + 3; continue
        }
        val closing = region.getOrNull(cursor) == '/'
        if (closing) cursor++
        val tagStart = cursor
        while (region.getOrNull(cursor)?.let { it.isLetterOrDigit() || it == '-' } == true) cursor++
        require(cursor > tagStart)
        val tag = region.substring(tagStart, cursor).lowercase(java.util.Locale.ROOT)
        require(tag !in setOf("script", "style", "textarea", "form"))
        val parsed = nativeAttributes(region, cursor, closing)
        val attributes = parsed.first
        cursor = parsed.second
        if (!closing && tag == "input" && attributes["name"]?.let(::entities) == name) {
            val type = attributes["type"]?.let(::entities)
            require(found == null && type != null && type.all { it.code < 128 } && type.equals("hidden", true))
            found = entities(requireNotNull(attributes["value"]))
        }
    }
    return requireNotNull(found)
}

private fun htmlSpace(char: Char): Boolean = char == ' ' || char == '\t' || char == '\r' || char == '\n' || char == '\u000C'
private val boundFormForbiddenTags = setOf("template", "noscript", "xmp", "iframe", "noembed", "noframes", "plaintext", "svg", "math",
    "object", "embed", "applet", "frameset", "frame")
private val boundFormRawTextTags = setOf("textarea", "script", "style")

/** Whole bounded raw scan: only an actual unique form and hidden input can supply a native slot. */
private fun boundHidden(raw: String, rule: SourcePolicyExtraction.HtmlBoundFormHiddenField,
    inputs: Map<SourcePolicyBindingName, String?>): String {
    val captured = requireNotNull(inputs[rule.binding])
    SourceProjectionJsonCodec.text(captured, 1024, bytes = true)
    require(captured.none { Character.isISOControl(it) })
    val formId = rule.prefix + captured + rule.suffix
    var cursor = 0
    var formOpen = false
    var selected = false
    var titleOpen = false
    var selectOpen = false
    var forms = 0
    var found: String? = null
    while (cursor < raw.length) {
        val start = raw.indexOf('<', cursor)
        if (start < 0) break
        if (raw.startsWith("<!--", start)) {
            val end = raw.indexOf("-->", start + 4)
            require(!titleOpen && end >= 0 && raw.getOrNull(start + 4) != '>' && !raw.startsWith("->", start + 4) &&
                raw.indexOf("--", start + 4) == end)
            cursor = end + 3; continue
        }
        if (asciiAt(raw, start, "<!doctype") && raw.getOrNull(start + 9)?.let(::htmlSpace) == true) {
            val end = tagEnd(raw, start)
            require(!titleOpen)
            for (offset in start + 9 until end) require(raw[offset] !in "[]")
            cursor = end + 1; continue
        }
        var index = start + 1
        val closing = raw.getOrNull(index) == '/'
        if (closing) index++
        val nameStart = index
        while (raw.getOrNull(index)?.let { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' } == true) index++
        require(index > nameStart && raw.getOrNull(index)?.let { htmlSpace(it) || it == '>' || it == '/' } == true)
        val tag = raw.substring(nameStart, index).lowercase(java.util.Locale.ROOT)
        require(tag !in boundFormForbiddenTags && (!titleOpen || closing && tag == "title"))
        require(!closing || tag !in boundFormRawTextTags && tag != "input")
        val parsed = nativeAttributes(raw, index, closing, strict = true)
        val attributes = parsed.first
        cursor = parsed.second
        val selfClosing = raw.getOrNull(cursor - 2) == '/'
        require(!closing || !selfClosing)
        if (tag == "title") {
            require(!selfClosing && titleOpen == closing)
            titleOpen = !closing
        }
        if (tag == "select") {
            require(!selfClosing && selectOpen == closing)
            selectOpen = !closing
        }
        if (tag == "form") {
            require(!selfClosing && !selectOpen)
            if (closing) {
                require(formOpen); formOpen = false; selected = false
            } else {
                require(!formOpen); formOpen = true
                selected = attributes["id"]?.let(::entities) == formId
                if (selected) { forms++; require(forms == 1) }
            }
        } else if (!closing && attributes["id"]?.let(::entities) == formId) {
            error("Ambiguous native form identity")
        }
        if (!closing && tag in boundFormRawTextTags) {
            require(!selfClosing)
            var candidate = cursor
            val terminator = "</$tag"
            while (true) {
                candidate = raw.indexOf('<', candidate)
                require(candidate >= 0)
                if (tag == "script" && asciiAt(raw, candidate, "<script") &&
                    raw.getOrNull(candidate + 7)?.let { htmlSpace(it) || it == '>' || it == '/' } == true)
                    error("Ambiguous native script raw text")
                if (asciiAt(raw, candidate, terminator) && raw.getOrNull(candidate + tag.length + 2)?.let { htmlSpace(it) || it == '>' } == true) break
                candidate++
            }
            cursor = nativeAttributes(raw, candidate + tag.length + 2, closing = true, strict = true).second
            require(raw.getOrNull(cursor - 2) != '/')
            continue
        }
        if (!closing && tag == "input") {
            require(!selectOpen)
            val association = attributes["form"]?.let(::entities)
            require(association != formId || selected)
            if (selected && attributes["name"]?.let(::entities) == rule.name) {
                val type = attributes["type"]?.let(::entities)
                require(found == null && type != null && type.all { it.code < 128 } && type.equals("hidden", true) &&
                    (association == null || association == formId))
                found = entities(requireNotNull(attributes["value"]))
            }
        }
    }
    require(!formOpen && !titleOpen && !selectOpen && forms == 1)
    return requireNotNull(found)
}
private fun entities(raw: String): String = buildString {
    var cursor = 0
    while (cursor < raw.length) {
        val c = raw[cursor++]
        if (c != '&') { append(c); continue }
        val end = raw.indexOf(';', cursor); require(end in cursor..(cursor + 32).coerceAtMost(raw.lastIndex))
        val entity = raw.substring(cursor, end)
        val value = when (entity) {
            "amp" -> 38; "lt" -> 60; "gt" -> 62; "quot" -> 34; "apos" -> 39; "nbsp" -> 160
            else -> {
                require(entity.startsWith('#'))
                val hex = entity.startsWith("#x", true)
                val digits = entity.substring(if (hex) 2 else 1)
                require(digits.isNotEmpty() && digits.all { if (hex) it in "0123456789abcdefABCDEF" else it in '0'..'9' })
                requireNotNull(digits.toIntOrNull(if (hex) 16 else 10))
            }
        }
        require(value in 1..0x10ffff && value !in 0xd800..0xdfff)
        appendCodePoint(value); cursor = end + 1
    }
}
