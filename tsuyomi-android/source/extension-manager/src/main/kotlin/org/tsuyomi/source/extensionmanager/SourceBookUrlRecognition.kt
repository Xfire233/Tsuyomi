/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.net.URI

/** Syntax admission only. A real source-qualified BOOK_URL lookup still establishes book evidence. */
data class SourceRecognizedBookUrlV1(val sourceId: String, val remoteBookId: String, val canonicalUrl: String)

internal object SourceBookUrlRecognition {
    private val bookIdPattern = Regex("[1-9][0-9]{0,19}")

    /** No response, credential, log, JavaScript or transport participates in this host-only gate. */
    fun recognize(policy: SourcePolicyV1?, url: String): SourceRecognizedBookUrlV1? {
        val routes = policy?.recognizedBookUrls?.routes ?: return null
        if (url.length !in 1..4096 || url.any { it.isWhitespace() || it.code < 32 || it.code == 127 || it == '%' || it == '\\' }) return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        if (uri.scheme != "https" || uri.userInfo != null || uri.fragment != null || uri.host == null || !uri.rawPath.startsWith('/')) return null
        val segments = uri.rawPath.substring(1).split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
        val pairs = uri.rawQuery?.split('&').orEmpty()
        val query = pairs.map { pair ->
            val separator = pair.indexOf('=')
            if (separator <= 0 || pair.indexOf('=', separator + 1) != -1) return null
            pair.substring(0, separator) to pair.substring(separator + 1)
        }
        if (query.map { it.first }.toSet().size != query.size) return null
        var result: SourceRecognizedBookUrlV1? = null
        for (route in routes) {
            if (!url.startsWith(route.origin.canonical + "/") || route.path.size != segments.size || route.query.size != query.size) continue
            var bookId: String? = null
            fun match(value: SourcePolicyBookUrlValue, actual: String): Boolean = when (value) {
                is SourcePolicyBookUrlValue.Literal -> actual == value.value
                is SourcePolicyBookUrlValue.BookId -> {
                    if (bookId != null || actual.length <= value.prefix.length + value.suffix.length ||
                        !actual.startsWith(value.prefix) || !actual.endsWith(value.suffix)) false
                    else {
                        val id = actual.substring(value.prefix.length, actual.length - value.suffix.length)
                        if (!bookIdPattern.matches(id)) false else { bookId = id; true }
                    }
                }
            }
            if (!route.path.zip(segments).all { (value, actual) -> match(value, actual) }) continue
            if (!route.query.zip(query).all { (field, actual) -> field.name == actual.first && match(field.value, actual.second) }) continue
            val id = bookId ?: continue
            fun expand(value: SourcePolicyBookUrlValue): String = when (value) {
                is SourcePolicyBookUrlValue.Literal -> value.value
                is SourcePolicyBookUrlValue.BookId -> value.prefix + id + value.suffix
            }
            val canonical = route.origin.canonical + "/" + route.path.joinToString("/") { expand(it) } +
                if (route.query.isEmpty()) "" else "?" + route.query.joinToString("&") { "${it.name}=${expand(it.value)}" }
            if (canonical != url) continue
            if (result != null) return null // Overlapping interpretations are never a guessed book.
            result = SourceRecognizedBookUrlV1(policy.sourceId.value, id, canonical)
        }
        return result
    }
}
