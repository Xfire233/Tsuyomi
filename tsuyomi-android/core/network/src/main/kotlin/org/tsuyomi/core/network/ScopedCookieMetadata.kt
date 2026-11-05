/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.network

import java.net.URI
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.Locale
import org.tsuyomi.shared.sourcecontract.HttpsOrigin

/** Validated canonical WebView cookie information for one declared-origin root capture. */
class ScopedCookieMetadata private constructor(internal val records: List<ScopedCookieRecord>) {
    /** Host-only canonical domains must not become Domain attributes when replayed. */
    val restoreHeaders: List<String> = records.map { record ->
        buildString {
            append(record.name).append('=').append(record.value)
            if (!record.hostOnly) append("; Domain=.").append(record.domain)
            append("; Path=").append(record.path)
            record.expiresAtMillis?.let { expiry ->
                append("; Expires=").append(EXPIRES.format(LocalDateTime.ofEpochSecond(expiry / 1000, 0, ZoneOffset.UTC)))
            }
            if (record.secure) append("; Secure")
            if (record.httpOnly) append("; HttpOnly")
            record.sameSite?.let { append("; SameSite=").append(it) }
        }
    }

    override fun toString(): String = "ScopedCookieMetadata(redacted)"

    companion object {
        private const val MAX_BYTES = 512 * 1024
        private const val MAX_RECORDS = 1024
        private const val MAX_RECORD_BYTES = 16 * 1024
        private val NAME = Regex("^[!#$%&'*+.^_`|~0-9A-Za-z-]{1,128}$")
        private val DOMAIN = Regex("^[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?$")
        private val EXPIRES = DateTimeFormatter.ofPattern("EEE, dd MMM uuuu HH:mm:ss 'GMT'", Locale.US)
            .withResolverStyle(ResolverStyle.STRICT)

        /** Returns null, without secret diagnostics, if the complete capture cannot be represented. */
        fun parse(origin: HttpsOrigin, requestCookies: String, cookieInfo: List<String>): ScopedCookieMetadata? {
            if (requestCookies.isEmpty() || requestCookies.length > MAX_BYTES || cookieInfo.size !in 1..MAX_RECORDS) return null
            if (requestCookies.any { it.code !in 0x20..0x7e }) return null
            val host = URI(origin.canonical).host.lowercase(Locale.ROOT)
            var total = 0
            val identities = HashSet<ScopedCookieIdentity>(cookieInfo.size)
            val records = ArrayList<ScopedCookieRecord>(cookieInfo.size)
            val rendered = StringBuilder(requestCookies.length)
            for (line in cookieInfo) {
                if (line.isEmpty() || line.length > MAX_RECORD_BYTES || line.any { it.code !in 0x20..0x7e }) return null
                total += line.length
                if (total > MAX_BYTES) return null
                val record = parseRecord(line, host) ?: return null
                if (!identities.add(record.identity)) return null
                records += record
                if (rendered.isNotEmpty()) rendered.append("; ")
                rendered.append(record.name).append('=').append(record.value)
                if (rendered.length > requestCookies.length) return null
            }
            if (rendered.toString() != requestCookies) return null
            return ScopedCookieMetadata(records)
        }

        private fun parseRecord(line: String, host: String): ScopedCookieRecord? {
            val parts = line.split(';')
            val pair = parts.first()
            val equals = pair.indexOf('=')
            if (equals <= 0) return null
            val name = pair.substring(0, equals)
            val value = pair.substring(equals + 1)
            val unquoted = if (value.length >= 2 && value.first() == '"' && value.last() == '"') value.substring(1, value.length - 1) else value
            if (!NAME.matches(name) || unquoted.any { !isCookieOctet(it) }) return null
            var domain: String? = null
            var hostOnly = false
            var path: String? = null
            var expires: Long? = null
            var secure = false
            var httpOnly = false
            var sameSite: String? = null
            val seen = HashSet<String>()
            for (part in parts.drop(1)) {
                val attribute = part.trim()
                val separator = attribute.indexOf('=')
                val key = (if (separator < 0) attribute else attribute.substring(0, separator)).lowercase(Locale.ROOT)
                val argument = if (separator < 0) null else attribute.substring(separator + 1)
                if (!seen.add(key)) return null
                when (key) {
                    "domain" -> {
                        val raw = argument ?: return null
                        hostOnly = !raw.startsWith('.')
                        val candidate = if (hostOnly) raw else raw.substring(1)
                        if (candidate.length > 253 || !DOMAIN.matches(candidate) || candidate.contains("..")) return null
                        if (hostOnly && candidate != host || !hostOnly && host != candidate && !host.endsWith(".$candidate")) return null
                        domain = candidate
                    }
                    // Only the declared-origin root is captured, never arbitrary private paths.
                    "path" -> path = argument?.takeIf { it == "/" } ?: return null
                    "expires" -> {
                        val raw = argument ?: return null
                        expires = try { LocalDateTime.parse(raw, EXPIRES).toInstant(ZoneOffset.UTC).toEpochMilli() }
                        catch (_: DateTimeParseException) { return null }
                        catch (_: ArithmeticException) { return null }
                    }
                    "secure" -> { if (argument != null) return null; secure = true }
                    "httponly" -> { if (argument != null) return null; httpOnly = true }
                    "samesite" -> sameSite = when (argument?.lowercase(Locale.ROOT)) {
                        "none" -> "None"
                        "lax" -> "Lax"
                        "strict" -> "Strict"
                        else -> return null
                    }
                    // Includes Partitioned, Max-Age and unknown attributes: never invent scope.
                    else -> return null
                }
            }
            val checkedDomain = domain ?: return null
            val checkedPath = path ?: return null
            if (sameSite == "None" && !secure) return null
            if (name.startsWith("__Secure-") && !secure) return null
            if (name.startsWith("__Host-") && (!secure || !hostOnly || checkedPath != "/")) return null
            return ScopedCookieRecord(name, value, checkedDomain, hostOnly, checkedPath, secure, httpOnly, expires, sameSite)
        }

        private fun isCookieOctet(value: Char): Boolean = value == '!' || value in '#'..'+' || value in '-'..':' ||
            value in '<'..'[' || value in ']'..'~'
    }
}

internal data class ScopedCookieIdentity(val name: String, val domain: String, val hostOnly: Boolean, val path: String)

internal data class ScopedCookieRecord(
    val name: String,
    val value: String,
    val domain: String,
    val hostOnly: Boolean,
    val path: String,
    val secure: Boolean = false,
    val httpOnly: Boolean = false,
    val expiresAtMillis: Long? = null,
    val sameSite: String? = null,
) {
    val identity = ScopedCookieIdentity(name, domain, hostOnly, path)
    fun isExpired(now: Long): Boolean = expiresAtMillis?.let { it <= now } == true
    fun matches(host: String, requestPath: String): Boolean {
        val domainMatches = if (hostOnly) host == domain else host == domain || host.endsWith(".$domain")
        val pathMatches = requestPath == path ||
            requestPath.startsWith(path) && (path.endsWith('/') || requestPath.getOrNull(path.length) == '/')
        return domainMatches && pathMatches
    }
}
