/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.time.OffsetDateTime
import org.tsuyomi.core.network.SourceReadTrace
import kotlinx.serialization.json.*
import org.tsuyomi.shared.sourcecontract.*
import org.tsuyomi.source.extensionmanager.SourceSearchJsonCodec.exact
import org.tsuyomi.source.extensionmanager.SourceSearchJsonCodec.string
import org.tsuyomi.source.extensionmanager.SourceSearchJsonCodec.integer
import org.tsuyomi.source.extensionmanager.SourceSearchJsonCodec.boolean
import org.tsuyomi.source.extensionmanager.SourceSearchJsonCodec.nullableString
import org.tsuyomi.source.extensionmanager.SourceSearchJsonCodec.array
import org.tsuyomi.source.extensionmanager.SourceSearchJsonCodec.shape

internal object SourceProjectionJsonCodec {
    private val json = Json { ignoreUnknownKeys = false; isLenient = false }
    private val shortId = Regex("[A-Za-z0-9._-]{1,64}")
    private val requestId = Regex("[A-Za-z0-9._:-]{1,128}")
    private val nativePositiveId = Regex("[1-9][0-9]{0,19}")
    private val nativePositiveFloor = Regex("[1-9][0-9]*")
    private val nativeNonnegativeCount = Regex("[0-9]+")
    private val nativePidAliases = arrayOf("pid", "id")
    private val nativeFloorAliases = arrayOf("number", "position", "floor")

    fun decode(raw: String, physicalPage: Boolean = false): JsonObject {
        require(raw.encodeToByteArray().size <= if (physicalPage) 4 * 1024 * 1024 else 256 * 1024)
        val root = decodeObject(raw, if (physicalPage) 398 else 16)
        if (physicalPage && root["kind"] == JsonPrimitive("error")) {
            require(raw.encodeToByteArray().size <= 256 * 1024)
            StrictJson.validate(raw, 16)
        }
        return root
    }

    private fun decodeObject(raw: String, maximum: Int, publicResponse: Boolean = false): JsonObject {
        unicode(raw)
        var depth = 0; var quoted = false; var escaped = false
        raw.forEach { c ->
            if (quoted) {
                if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') quoted = false
            } else when (c) {
                '"' -> quoted = true
                '{', '[' -> {
                    depth++
                    if (publicResponse && depth > maximum) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
                    require(depth <= maximum)
                }
                '}', ']' -> { depth--; require(depth >= 0) }
            }
        }
        require(depth == 0 && !quoted)
        StrictJson.validate(raw, maximum)
        val root = json.parseToJsonElement(raw).jsonObject
        val pending = java.util.ArrayDeque<JsonElement>()
        pending.add(root)
        while (pending.isNotEmpty()) {
            when (val value = pending.removeLast()) {
                is JsonObject -> { value.keys.forEach(::unicode); value.values.forEach { pending.add(it) } }
                is JsonArray -> value.forEach { pending.add(it) }
                is JsonPrimitive -> if (value.isString) unicode(value.content)
            }
        }
        return root
    }

    /** Only an authenticated native read declaration can select this pre-JavaScript body view. */
    fun safeView(requestContext: SourcePolicyRequest?, response: SourceNetworkResponse): SourceNetworkResponse {
        if (requestContext?.publicResponseView == null) return response
        if (response.cacheState != NetworkCacheState.BYPASSED || response.bytes != null || response.text == null) {
            throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
        }
        val media = response.headers["content-type"]?.substringBefore(';')?.trim()?.lowercase(java.util.Locale.ROOT)
        return response.copy(text = safeBody(requestContext, requireNotNull(response.text), response.status, media), bytes = null)
    }

    /** WebView supplies document text, not a native HTTP/cache response or trusted response headers. */
    fun safeCapturedBody(requestContext: SourcePolicyRequest?, raw: String): String {
        if (requestContext?.publicResponseView == null) return raw
        val media = if (raw.trimStart().let { it.startsWith('{') || it.startsWith('[') }) "application/json" else "text/html"
        return safeBody(requestContext, raw, 200, media)
    }

    private fun safeBody(requestContext: SourcePolicyRequest, raw: String, status: Int, media: String?): String {
        try {
            val view = requireNotNull(requestContext.publicResponseView)
            require(view.version == 1 && view.profile == "discuz-mobile")
            val module = requireNotNull(requestContext.destination.query.singleOrNull { it.name == "module" }?.value as? SourcePolicyValue.Literal).value
            require(module in mobileModules)
            if (module == "profile") {
                val query = requestContext.destination.query
                require(query.size == 2 && query[0].name == "module" && query[0].presence == SourcePolicyPresence.REQUIRED &&
                    query[1].name == "version" && query[1].presence == SourcePolicyPresence.REQUIRED &&
                    (query[1].value as? SourcePolicyValue.Literal)?.value == "1" &&
                    requestContext.destination.queryEncoding == SourcePolicyQueryEncoding.UTF8)
            }
            val maximum = if (module == "viewthread") 4 * 1024 * 1024 else 256 * 1024
            if (raw.encodeToByteArray().size > maximum) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
            require(media == "application/json" || media == "text/html")
            val publicBody = if (raw.trimStart().let { it.startsWith('{') || it.startsWith('[') }) {
                // Validate every original sibling, including fields that will never enter the public tree.
                val envelope = decodeObject(raw, 16, publicResponse = true)
                val failure = envelope["Message"]?.let(::mobileMessageFailure) ?: httpFailure(status)
                if (failure == SourceFailureCodeV1.MALFORMED) throw SourceProjectionException(failure)
                if (failure != null) {
                    mobileFailure(failure)
                }
                else {
                    require(media == "application/json")
                    buildJsonObject { put("Variables", mobileVariables(requireNotNull(envelope["Variables"]).jsonObject, module)) }
                }
            } else {
                unicode(raw)
                // Recognition is native-only: never return a scrubbed HTML body or a server message.
                val failure = mobileHtmlFailure(raw) ?: httpFailure(status)?.takeUnless { it == SourceFailureCodeV1.MALFORMED }
                    ?: throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
                mobileFailure(failure)
            }
            return publicBody.toString()
        } catch (_: IllegalArgumentException) {
            throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
        } catch (_: IllegalStateException) {
            throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
        }
    }

    /** Shared with the existing modern parser's HTTP failure fallback. */
    fun httpFailure(status: Int): SourceFailureCodeV1? = when (status) {
        in 200..299 -> null
        401 -> SourceFailureCodeV1.LOGIN_REQUIRED
        403 -> SourceFailureCodeV1.ACCESS_DENIED
        405 -> SourceFailureCodeV1.METHOD_REJECTED
        429 -> SourceFailureCodeV1.RATE_LIMITED
        in 500..599 -> SourceFailureCodeV1.SERVER_UNAVAILABLE
        else -> SourceFailureCodeV1.MALFORMED
    }

    private val mobileModules = setOf("forumdisplay", "myfavthread", "viewthread", "profile")
    private val mobileAccountFields = setOf("member_uid", "member_username", "member_username_encode", "username")
    private val mobileMemberFields = setOf("uid", "username", "member_username")
    private val mobileForumFields = setOf("fid", "threads")
    private val mobileHomeIdentities = setOf("tid", "fid", "replies", "views", "displayorder", "digest")
    private val mobileHomeMetadata = setOf("author", "authorid", "typeid", "lastpost", "dblastpost")
    private val mobileTitles = setOf("subject", "title")
    private val mobileFavoriteIdentities = setOf("uid")
    private val mobileFavoriteMetadata = setOf("id", "tid", "favid", "favId", "author", "authorid", "lastpost", "dateline")
    private val mobileThreadFields = setOf("tid", "authorid", "subject", "author", "replies")
    private val mobileThreadMetadata = setOf("lastpost")
    private val mobilePostIdentities = setOf("tid", "authorid")
    private val mobilePostMetadata = setOf("pid", "id", "number", "position", "floor", "author", "username", "dateline")
    private val mobilePostAvatars = setOf("avatar", "avatar_middle", "avatar_small", "authoravatar")
    private val mobilePostMessage = setOf("message")
    private val mobileAttachmentMetadata = setOf("aid", "tid", "pid", "isimage", "readperm", "price", "width", "height")
    private val mobileAttachmentPaths = setOf("url", "attachment")
    private val mobileHomePaging = setOf("page", "tpp")
    private val mobileFavoritePaging = setOf("page", "count", "perpage")
    private val mobileThreadPaging = setOf("page", "ppp", "totalpage", "totalPage", "total_page", "maxpage")
    private val mobileForumName = setOf("name")
    private val mobileTypeId = Regex("[1-9][0-9]{0,19}")

    private fun JsonObjectBuilder.mobileFields(source: JsonObject, names: Set<String>, nullable: Boolean = false,
        stringsOnly: Boolean = false) {
        for (name in names) {
            val value = source[name] ?: continue
            require(value == JsonNull && nullable || value is JsonPrimitive && value != JsonNull &&
                (value.isString || !stringsOnly && mobileInteger(value)))
            put(name, value)
        }
    }

    private fun mobileInteger(value: JsonPrimitive): Boolean {
        val number = value.content.toLongOrNull() ?: try {
            // Decimal/exponent forms must be integral before any rounding can occur.
            value.content.toBigDecimal().longValueExact()
        } catch (_: NumberFormatException) {
            return false
        } catch (_: ArithmeticException) {
            return false
        }
        return number in -9_007_199_254_740_991L..9_007_199_254_740_991L
    }

    private fun JsonObjectBuilder.mobileAccount(source: JsonObject) {
        mobileFields(source, mobileAccountFields, nullable = true)
        source["member"]?.let { value ->
            put("member", buildJsonObject { mobileFields(value.jsonObject, mobileMemberFields, nullable = true) })
        }
    }

    private fun mobileVariables(source: JsonObject, module: String): JsonObject = buildJsonObject {
        when (module) {
            "profile" -> mobileAccount(source)
            "forumdisplay" -> {
                mobileAccount(source)
                mobileFields(source, mobileHomePaging)
                source["forum"]?.let { value -> put("forum", buildJsonObject {
                    mobileFields(value.jsonObject, mobileForumFields)
                    mobileFields(value.jsonObject, mobileForumName, stringsOnly = true)
                }) }
                source["threadtypes"]?.let { value ->
                    val types = requireNotNull(value.jsonObject["types"]).jsonObject
                    put("threadtypes", buildJsonObject { put("types", buildJsonObject {
                        var count = 0
                        for ((id, label) in types) {
                            if (!mobileTypeId.matches(id)) continue
                            if (++count > 127) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
                            require(label is JsonPrimitive && label.isString)
                            put(id, label)
                        }
                    }) })
                }
                source["forum_threadlist"]?.let { value ->
                    val rows = value.jsonArray
                    if (rows.size > 100) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
                    put("forum_threadlist", JsonArray(rows.map { row -> buildJsonObject {
                        val item = row.jsonObject
                        mobileFields(item, mobileHomeIdentities)
                        mobileFields(item, mobileHomeMetadata, nullable = true)
                        mobileFields(item, mobileTitles, nullable = true, stringsOnly = true)
                    } }))
                }
            }
            "myfavthread" -> {
                mobileAccount(source)
                mobileFields(source, mobileFavoritePaging)
                source["list"]?.let { value ->
                    val rows = value.jsonArray
                    if (rows.size > 100) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
                    put("list", JsonArray(rows.map { row -> buildJsonObject {
                        val item = row.jsonObject
                        mobileFields(item, mobileFavoriteIdentities)
                        mobileFields(item, mobileFavoriteMetadata, nullable = true)
                        mobileFields(item, mobileTitles, nullable = true, stringsOnly = true)
                    } }))
                }
            }
            "viewthread" -> {
                mobileFields(source, mobileThreadPaging)
                source["thread"]?.let { value -> put("thread", buildJsonObject {
                    mobileFields(value.jsonObject, mobileThreadFields)
                    mobileFields(value.jsonObject, mobileThreadMetadata, nullable = true)
                }) }
                source["postlist"]?.let { value ->
                    val rows = value.jsonArray
                    if (rows.size > 2000) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
                    put("postlist", JsonArray(rows.map { row -> buildJsonObject {
                        val item = row.jsonObject
                        mobileFields(item, mobilePostIdentities)
                        mobileFields(item, mobilePostMetadata, nullable = true)
                        mobileFields(item, mobilePostMessage, stringsOnly = true)
                        mobileFields(item, mobilePostAvatars, nullable = true, stringsOnly = true)
                        item["attachments"]?.let { attachments ->
                            put("attachments", buildJsonArray {
                                if (attachments is JsonArray) require(attachments.isEmpty())
                                else if (attachments != JsonNull) {
                                    // JsonObject retains raw member order; JS object integer keys do not.
                                    for ((aid, attachment) in attachments.jsonObject) {
                                        if (!nativePositiveId.matches(aid)) continue
                                        val fields = attachment.jsonObject
                                        add(buildJsonObject {
                                            put("key", aid)
                                            mobileFields(fields, mobileAttachmentMetadata, nullable = true)
                                            mobileFields(fields, mobileAttachmentPaths, nullable = true, stringsOnly = true)
                                        })
                                    }
                                }
                            })
                        }
                    } }))
                }
            }
        }
    }

    private val mobileMessagePatterns = listOf(
        SourceFailureCodeV1.VERIFICATION_REQUIRED to Regex("seccode|captcha|verification|验证|驗證", RegexOption.IGNORE_CASE),
        SourceFailureCodeV1.SESSION_EXPIRED to Regex("session.*expired|会话.*过期|會話.*過期", RegexOption.IGNORE_CASE),
        SourceFailureCodeV1.LOGIN_REQUIRED to Regex("not_loggedin|login|登录|登入", RegexOption.IGNORE_CASE),
        SourceFailureCodeV1.RATE_LIMITED to Regex("rate|too.*frequent|频繁|頻繁", RegexOption.IGNORE_CASE),
        SourceFailureCodeV1.METHOD_REJECTED to Regex("method|方法", RegexOption.IGNORE_CASE),
        SourceFailureCodeV1.MAINTENANCE to Regex("maintenance|closed|维护|維護", RegexOption.IGNORE_CASE),
        SourceFailureCodeV1.ACCESS_DENIED to Regex("permission|nopermission|denied|权限|權限", RegexOption.IGNORE_CASE),
        SourceFailureCodeV1.SERVER_UNAVAILABLE to Regex("server|服务器|伺服器", RegexOption.IGNORE_CASE),
    )
    private val mobileFailureCodes = mobileMessagePatterns.map { it.first }.toSet() +
        setOf(SourceFailureCodeV1.CURSOR_EXPIRED, SourceFailureCodeV1.UNSUPPORTED)
    private val mobileCustomMissingBoard = Regex("^[A-Za-z]+:查无此区$")

    private fun mobileMessageFailure(value: JsonElement): SourceFailureCodeV1 {
        val message = value.jsonObject
        fun scalar(name: String): String {
            val field = requireNotNull(message[name])
            if (field == JsonNull) return ""
            require(field is JsonPrimitive && (field.isString || mobileInteger(field)))
            return field.content
        }
        val code = scalar("messageval")
        val description = scalar("messagestr")
        mobileFailureCodes.firstOrNull { it.wireValue == code }?.let { return it }
        if (code == "custom" && mobileCustomMissingBoard.matches(description)) return SourceFailureCodeV1.UNSUPPORTED
        val evidence = "$code $description"
        return mobileMessagePatterns.firstOrNull { it.second.containsMatchIn(evidence) }?.first
            ?: throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
    }

    private fun mobileFailure(code: SourceFailureCodeV1): JsonObject = buildJsonObject {
        put("Message", buildJsonObject { put("messageval", code.wireValue); put("messagestr", "") })
    }

    private val mobileHtmlStart = Regex("<html\\b", RegexOption.IGNORE_CASE)
    private val mobileHtmlEnd = Regex("</html>\\s*$", RegexOption.IGNORE_CASE)
    private val mobileHtmlBody = Regex("<body\\b[^>]*>([\\s\\S]*?)</body>", RegexOption.IGNORE_CASE)
    private val mobileJsdScript = Regex("""<script\b[^>]*src=["'][^"']*/cdn-cgi/challenge-platform/scripts/jsd/[^"']*["'][^>]*>[\s\S]*?</script>""", RegexOption.IGNORE_CASE)
    private val mobileNoxFlag = Regex("""window\.__noxImd\s*=\s*1\s*(?=;|(?i:</script\s*>)|$)""")
    private val mobileNoxScript = Regex("""<script\b[^>]*src=["'][^"']*/static/wb/\d+(?:\.\d+)*/nox_\d+\.js["']""", RegexOption.IGNORE_CASE)
    private val mobileGangplankScript = Regex("""<script\b[^>]*src=["'][^"']*/static/wb/\d+(?:\.\d+)*/gangplank_\d+\.js["']""", RegexOption.IGNORE_CASE)
    private val mobileChallenge = Regex("cf-chl-|challenge-platform|g-recaptcha|h-captcha|人机验证|人機驗證|安全驗證|安全验证", RegexOption.IGNORE_CASE)
    private val mobileRate = Regex("搜索间隔|搜尋間隔|两次搜索|兩次搜尋|操作太频繁|操作太頻繁|too many requests", RegexOption.IGNORE_CASE)
    private val mobileExpiredSearch = Regex("搜索(?:结果|結果).{0,12}(?:过期|過期|失效)|search.{0,12}expired", RegexOption.IGNORE_CASE)
    private val mobileExpiredSession = Regex("会话(?:已)?过期|會話(?:已)?過期|session expired", RegexOption.IGNORE_CASE)
    private val mobileLogin = Regex("请先登录|請先登入|您需要先登录|您需要先登入|登录后.{0,8}搜索|登入後.{0,8}搜尋", RegexOption.IGNORE_CASE)
    private val mobileLoginForm = Regex("""<form\b[^>]*id=["'](?:login|loginform)["']""", RegexOption.IGNORE_CASE)
    private val mobileMaintenance = Regex("maintenance|维护|維護", RegexOption.IGNORE_CASE)
    private val mobileHiddenText = Regex("""<(script|style)\b[^>]*>[\s\S]*?</\1>""", RegexOption.IGNORE_CASE)
    private val mobileTags = Regex("<[^>]*>")
    private val mobileWhitespace = Regex("[\\t\\n\\u000b\\f\\r \\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff]+")
    private val mobileNumericEntities = Regex("""&#(x[0-9a-f]+|\d+);""", RegexOption.IGNORE_CASE)
    private val mobileNamedEntities = listOf(
        Regex("&nbsp;", RegexOption.IGNORE_CASE) to " ",
        Regex("&quot;", RegexOption.IGNORE_CASE) to "\"",
        Regex("&apos;|&#39;", RegexOption.IGNORE_CASE) to "'",
        Regex("&lt;", RegexOption.IGNORE_CASE) to "<",
        Regex("&gt;", RegexOption.IGNORE_CASE) to ">",
        Regex("&amp;", RegexOption.IGNORE_CASE) to "&",
    )

    private fun mobileHtmlText(html: String): String {
        val plain = mobileTags.replace(mobileHiddenText.replace(html, " "), " ")
        var decoded = mobileNumericEntities.replace(plain) { match ->
            val numeric = match.groupValues[1]
            val point = if (numeric.startsWith('x', ignoreCase = true)) numeric.substring(1).toIntOrNull(16) else numeric.toIntOrNull()
            if (point == null || point !in 1..0x10ffff || point in 0xd800..0xdfff) "\ufffd"
            else String(Character.toChars(point))
        }
        for ((pattern, replacement) in mobileNamedEntities) decoded = pattern.replace(decoded, replacement)
        return mobileWhitespace.replace(decoded, " ").trim()
    }

    private fun mobileHtmlFailure(raw: String): SourceFailureCodeV1? {
        require(mobileHtmlStart.containsMatchIn(raw) && mobileHtmlEnd.containsMatchIn(raw))
        val body = requireNotNull(mobileHtmlBody.find(raw)).groupValues[1]
        val html = mobileJsdScript.replace(raw, "")
        if (mobileHtmlText(body).isEmpty() && mobileNoxFlag.containsMatchIn(html) &&
            mobileNoxScript.containsMatchIn(html) && mobileGangplankScript.containsMatchIn(html)) return SourceFailureCodeV1.VERIFICATION_REQUIRED
        if (mobileChallenge.containsMatchIn(html)) return SourceFailureCodeV1.VERIFICATION_REQUIRED
        val plain = mobileHtmlText(html)
        return when {
            mobileRate.containsMatchIn(plain) -> SourceFailureCodeV1.RATE_LIMITED
            mobileExpiredSearch.containsMatchIn(plain) -> SourceFailureCodeV1.CURSOR_EXPIRED
            mobileExpiredSession.containsMatchIn(plain) -> SourceFailureCodeV1.SESSION_EXPIRED
            mobileLogin.containsMatchIn(plain) || mobileLoginForm.containsMatchIn(html) -> SourceFailureCodeV1.LOGIN_REQUIRED
            mobileMaintenance.containsMatchIn(plain) -> SourceFailureCodeV1.MAINTENANCE
            else -> null
        }
    }

    fun text(value: String, maximum: Int = 1024, bytes: Boolean = false): String {
        require(value.isNotBlank() && value.none { it.code < 32 || it.code == 127 })
        require((if (bytes) value.encodeToByteArray().size else value.codePointCount(0, value.length)) <= maximum)
        unicode(value)
        return value
    }
    private fun unicode(value: String) {
        var index = 0
        while (index < value.length) {
            val c = value[index++]
            if (c.isHighSurrogate()) require(index < value.length && value[index++].isLowSurrogate())
            else require(!c.isLowSurrogate())
        }
    }
    private fun JsonObject.t(name: String, maximum: Int = 1024) = text(string(name), maximum, bytes = maximum == 1024)
    private fun JsonObject.n(name: String, maximum: Int = 1024) = nullableString(name)?.let { text(it, maximum, bytes = maximum == 1024) }
    private fun JsonObject.ni(name: String): Int? = getValue(name).let { if (it == JsonNull) null else requireNotNull((it as? JsonPrimitive)?.takeUnless { p -> p.isString }?.intOrNull) }
    private fun JsonObject.obj(name: String) = getValue(name).jsonObject
    private fun id(value: String) = text(value, 1024, bytes = true)
    private fun small(value: String) = value.also { require(shortId.matches(it)) }
    private fun page(value: Int) = value.also { require(it in 1..1_000_000_000) }
    private fun <T> unique(values: List<T>) { require(values.toSet().size == values.size) }

    fun identity(root: JsonObject, source: String, attempt: String, version: Int) {
        require(requestId.matches(attempt))
        require(root.integer("schemaVersion") == version && root.t("sourceId", 128) == source && root.t("requestId", 128) == attempt)
    }
    fun failure(root: JsonObject, source: String, attempt: String, trace: SourceReadTrace.Handle? = null) {
        trace?.begin(SourceReadTrace.Stage.RESPONSE_CLASSIFICATION)
        try {
            if (root["kind"] != JsonPrimitive("error")) {
                trace?.pass(SourceReadTrace.Stage.RESPONSE_CLASSIFICATION)
                trace?.begin(SourceReadTrace.Stage.PROJECTION_VALIDATION)
                return
            }
            root.shape(setOf("kind", "sourceId", "requestId", "code"), setOf("retryAfterMs"))
            require(root.t("sourceId", 128) == source && root.t("requestId", 128) == attempt && requestId.matches(attempt))
            val code = SourceFailureCodeV1.entries.single { it.wireValue == root.string("code") }
            val retry = root["retryAfterMs"]?.let { root.integer("retryAfterMs").also { require(code == SourceFailureCodeV1.RATE_LIMITED && it in 1..120_000) } }
            throw SourceProjectionException(code, retry)
        } catch (failure: Exception) {
            trace?.failure(if (failure is SourceProjectionException) SourceReadTrace.sourceReason(failure.code.wireValue) else SourceReadTrace.Reason.MALFORMED)
            throw failure
        }
    }
    private fun paging(root: JsonObject, previous: String?): Pair<String?, Boolean> {
        val cursor = root.n("nextCursor")?.let(::id)
        val complete = root.boolean("complete")
        require(complete == (cursor == null) && (cursor == null || cursor != previous))
        return cursor to complete
    }
    fun request(source: String, attempt: String, version: Int = 1, fields: Map<String, JsonElement> = emptyMap()): JsonObject {
        require(requestId.matches(attempt))
        return JsonObject(linkedMapOf("schemaVersion" to JsonPrimitive(version), "sourceId" to JsonPrimitive(source), "requestId" to JsonPrimitive(attempt)) + fields)
    }
    fun selection(root: JsonObject): Map<String, String> {
        require(root.size <= 16)
        return root.mapValues { (key, value) -> small(key); small(value.jsonPrimitive.also { require(it.isString) }.content) }
    }
    private fun summary(root: JsonObject, source: String, origins: Set<HttpsOrigin>, flat: Boolean = false): SourceBookSummary {
        val summary = SourceSearchJsonCodec.summary(root, origins)
        require(summary.identity.sourceId == source)
        id(summary.identity.remoteBookId); text(summary.title, 512)
        summary.author?.let { text(it, 256) }
        summary.authorReference?.let { text(it.name, 256); it.id?.let(::id) }
        if (flat) require(summary.remoteTargetId == null)
        return summary
    }
    fun account(root: JsonObject, source: String, attempt: String, trace: SourceReadTrace.Handle? = null): Triple<String, String?, String?> {
        failure(root, source, attempt, trace)
        root.exact("schemaVersion", "sourceId", "requestId", "state", "account")
        identity(root, source, attempt, 1)
        return when (root.string("state")) {
            "anonymous" -> { require(root["account"] == JsonNull); Triple("anonymous", null, null) }
            "authenticated" -> root.obj("account").also { it.exact("id", "displayName") }.let { Triple("authenticated", it.n("id")?.let(::id), it.t("displayName", 256)) }
            else -> error("Invalid account state")
        }
    }
    fun home(root: JsonObject, source: String, attempt: String, selected: Map<String, String>, cursor: String?, origins: Set<HttpsOrigin>,
        trace: SourceReadTrace.Handle? = null): SourceHomePageV2 {
        failure(root, source, attempt, trace)
        root.exact("schemaVersion", "sourceId", "requestId", "title", "filters", "selectedFilters", "sections", "features", "tagReferences", "nextCursor", "complete")
        identity(root, source, attempt, 2)
        val filters = root.array("filters").also { require(it.size <= 16) }.map { element ->
            val filter = element.jsonObject; filter.shape(setOf("id", "label", "options", "defaultValue"), setOf("resetFilters"))
            val options = filter.array("options").also { require(it.size in 1..128) }.map { option ->
                option.jsonObject.also { it.exact("value", "label") }.let { SourceHomeOptionV2(small(it.string("value")), it.t("label", 128)) }
            }
            unique(options.map { it.value })
            val default = small(filter.string("defaultValue")); require(options.any { it.value == default })
            val resets = if ("resetFilters" in filter) filter.array("resetFilters").also { require(it.size <= 15) }
                .map { small(it.jsonPrimitive.also { value -> require(value.isString) }.content) } else emptyList()
            unique(resets)
            SourceHomeFilterV2(small(filter.string("id")), filter.t("label", 128), options, default, resets)
        }
        unique(filters.map { it.id })
        val byId = filters.associateBy { it.id }
        val visiting = mutableSetOf<String>(); val visited = mutableSetOf<String>()
        fun admitDependencies(id: String) {
            if (id in visited) return
            require(visiting.add(id))
            byId.getValue(id).resetFilters.forEach { target ->
                require(target != id && target in byId)
                admitDependencies(target)
            }
            visiting.remove(id); visited.add(id)
        }
        filters.forEach { admitDependencies(it.id) }
        fun admitSelection(values: Map<String, String>) {
            values.forEach { (key, value) -> require(filters.singleOrNull { it.id == key }?.options?.any { it.value == value } == true) }
        }
        val echo = selection(root.obj("selectedFilters")); require(echo == selected); admitSelection(echo)
        var count = 0
        val sections = root.array("sections").also { require(it.size <= 16) }.map { element ->
            val section = element.jsonObject; section.exact("id", "title", "items")
            val items = section.array("items"); count += items.size; require(count <= 100)
            SourceHomeSectionV2(small(section.string("id")), section.t("title", 128), items.map { item ->
                val value = item.jsonObject; value.exact("summary", "thread")
                val book = summary(value.obj("summary"), source, origins)
                SourceHomeItemV2(book, value.getValue("thread").takeUnless { it == JsonNull }?.jsonObject?.let { thread(it, book) })
            })
        }
        unique(sections.map { it.id })
        val features = root.array("features").also { require(it.size <= 4) }.map { element ->
            element.jsonObject.also { it.exact("id", "title", "selectedFilters") }.let {
                SourceHomeFeatureV2(small(it.string("id")), it.t("title", 128), selection(it.obj("selectedFilters")).also(::admitSelection))
            }
        }
        unique(features.map { it.id })
        val tags = root.array("tagReferences").also { require(it.size <= 128) }.map { element ->
            element.jsonObject.also { it.exact("id", "name") }.let { SourceTagReferenceV1(small(it.string("id")), it.t("name", 128)) }
        }
        unique(tags.map { it.id })
        val (next, complete) = paging(root, cursor)
        return SourceHomePageV2(source, attempt, root.t("title", 512), filters, echo, sections, features, tags, next, complete)
    }
    private fun thread(root: JsonObject, summary: SourceBookSummary): SourceThreadMetadataV1 {
        root.exact("threadId", "authorReference", "boardId", "boardLabel", "typeId", "typeLabel", "replyCount", "viewCount", "lastActivity", "pinned", "digest")
        require(root.t("threadId") == summary.identity.remoteBookId)
        val author = SourceSearchJsonCodec.authorReference(root["authorReference"])
        require(author == null || author.sourceId == summary.identity.sourceId)
        require(summary.authorReference == null || author == summary.authorReference)
        author?.let { text(it.name, 256); it.id?.let(::id) }
        val typeId = root.n("typeId"); val typeLabel = root.n("typeLabel", 128); require(typeLabel == null || typeId != null)
        val replies = root.ni("replyCount"); val views = root.ni("viewCount"); require(replies == null || replies >= 0); require(views == null || views >= 0)
        val activity = root.n("lastActivity", 128)?.also { value ->
            try { OffsetDateTime.parse(value).toInstant().toEpochMilli() }
            catch (_: java.time.format.DateTimeParseException) { throw IllegalArgumentException("Invalid last activity timestamp") }
            catch (_: ArithmeticException) { throw IllegalArgumentException("Invalid last activity timestamp") }
        }
        return SourceThreadMetadataV1(root.t("threadId"), author, root.t("boardId"), root.t("boardLabel", 128), typeId, typeLabel, replies, views, activity, root.boolean("pinned"), root.boolean("digest"))
    }
    private fun listHeader(root: JsonObject, source: String, attempt: String, accountId: String?, cursor: String?): Pair<String?, Boolean> {
        identity(root, source, attempt, 1)
        val account = root.n("accountId")?.let(::id)
        require(account == null || account == accountId && accountId != null)
        return paging(root, cursor)
    }
    fun history(root: JsonObject, source: String, attempt: String, accountId: String?, cursor: String?, origins: Set<HttpsOrigin>,
        trace: SourceReadTrace.Handle? = null): SourceHistoryPageV1 {
        failure(root, source, attempt, trace)
        root.exact("schemaVersion", "sourceId", "requestId", "accountId", "items", "nextCursor", "complete")
        val (next, complete) = listHeader(root, source, attempt, accountId, cursor)
        val items = root.array("items").also { require(it.size <= 100) }.map { element ->
            val item = element.jsonObject; item.exact("summary", "chapter", "precision", "remoteReadAt")
            require(item.string("precision") == "chapter" && item["remoteReadAt"] == JsonNull)
            val book = summary(item.obj("summary"), source, origins)
            val chapter = item.obj("chapter"); chapter.exact("chapterId", "title", "canonicalUrl")
            SourceHistoryItemV1(book, SourceHistoryChapterV1(id(chapter.string("chapterId")), chapter.t("title", 512), chapter.t("canonicalUrl", 4096).also { SourceSearchJsonCodec.admitUrl(it, origins) }))
        }
        unique(items.map { it.summary.identity.remoteBookId })
        return SourceHistoryPageV1(source, attempt, root.n("accountId"), items, next, complete)
    }
    fun favorites(root: JsonObject, source: String, attempt: String, accountId: String?, cursor: String?, origins: Set<HttpsOrigin>,
        trace: SourceReadTrace.Handle? = null): SourceFavoritesPageV1 {
        failure(root, source, attempt, trace)
        root.exact("schemaVersion", "sourceId", "requestId", "accountId", "topology", "items", "nextCursor", "complete")
        require(root.string("topology") == "flat")
        val (next, complete) = listHeader(root, source, attempt, accountId, cursor)
        val items = root.array("items").also { require(it.size <= 100) }.map { element ->
            val item = element.jsonObject; item.exact("summary", "recordId", "metadataRevision")
            SourceFavoriteItemV1(summary(item.obj("summary"), source, origins, flat = true), item.n("recordId")?.let(::id), item.n("metadataRevision", 256))
        }
        unique(items.map { it.summary.identity.remoteBookId })
        unique(items.mapNotNull { it.recordId })
        return SourceFavoritesPageV1(source, attempt, root.n("accountId"), items, next, complete)
    }
    fun boundaryRequest(request: SourceForumBoundaryRequestV1): JsonObject {
        require(request.remoteBookId == request.threadId)
        return this.request(request.sourceId, request.requestId, fields = mapOf(
            "remoteBookId" to JsonPrimitive(id(request.remoteBookId)), "threadId" to JsonPrimitive(id(request.threadId)),
            "ownerId" to JsonPrimitive(id(request.ownerId)), "ownerPage" to JsonPrimitive(page(request.ownerPage))))
    }
    fun boundary(root: JsonObject, request: SourceForumBoundaryRequestV1): SourceForumOwnerEvidenceV1 {
        failure(root, request.sourceId, request.requestId)
        root.exact("schemaVersion", "sourceId", "requestId", "remoteBookId", "threadId", "ownerId", "ownerPage", "ownerPages", "lastPid", "kind")
        identity(root, request.sourceId, request.requestId, 1)
        require(root.t("remoteBookId") == request.remoteBookId && root.t("threadId") == request.threadId && root.t("ownerId") == request.ownerId)
        val ownerPage = page(root.integer("ownerPage")); val ownerPages = root.ni("ownerPages")?.let(::page)
        val kind = root.string("kind"); require(kind == "lastOwner" || kind == "explicitEnd" && ownerPage == 1)
        require(ownerPage == request.ownerPage && (ownerPages == null && kind == "explicitEnd" || ownerPages != null && ownerPage <= ownerPages))
        return SourceForumOwnerEvidenceV1(ownerPage, ownerPages, root.t("lastPid"), kind)
    }

    fun forumRequest(request: SourceForumRequestV1): JsonObject {
        id(request.remoteBookId); id(request.threadId); require(request.remoteBookId == request.threadId)
        val target = when (val target = request.target) {
            is SourceForumTargetV1.PhysicalPage -> { require(request.resolvedPhysicalPage == null); JsonObject(mapOf("kind" to JsonPrimitive("physicalPage"), "page" to JsonPrimitive(page(target.page)))) }
            is SourceForumTargetV1.Post -> { request.resolvedPhysicalPage?.let(::page); JsonObject(mapOf("kind" to JsonPrimitive("post"), "pid" to JsonPrimitive(id(target.pid)))) }
        }
        return this.request(request.sourceId, request.requestId, fields = mapOf("remoteBookId" to JsonPrimitive(request.remoteBookId), "threadId" to JsonPrimitive(request.threadId), "target" to target,
            "resolvedPhysicalPage" to (request.resolvedPhysicalPage?.let(::JsonPrimitive) ?: JsonNull)))
    }
    fun resolution(root: JsonObject, request: SourceForumRequestV1): SourceForumPostResolutionV1 {
        require(request.target is SourceForumTargetV1.Post && request.resolvedPhysicalPage == null)
        failure(root, request.sourceId, request.requestId)
        root.exact("schemaVersion", "sourceId", "requestId", "threadId", "pid", "physicalPage")
        identity(root, request.sourceId, request.requestId, 1)
        require(root.t("threadId") == request.threadId && root.t("pid") == request.target.pid)
        return SourceForumPostResolutionV1(request.sourceId, request.requestId, request.threadId, request.target.pid, page(root.integer("physicalPage")))
    }
    fun forum(root: JsonObject, request: SourceForumRequestV1, origins: Set<HttpsOrigin>, limits: SourcePolicyForumLimits,
        pageVersion: Int = 1, nativeResponse: SourceNetworkResponse? = null): SourceForumPage {
        require(pageVersion in 1..2)
        failure(root, request.sourceId, request.requestId)
        val fields = arrayOf("schemaVersion", "sourceId", "requestId", "remoteBookId", "threadId", "physicalPage", "ownerId", "pageComplete", "nextPhysicalPage", "threadEnd", "document", "navigation", "postPresentation", "candidates", "candidatesComplete", "coverEvidence")
        root.exact(*(if (pageVersion == 2) fields + "catalogueSource" else fields))
        identity(root, request.sourceId, request.requestId, pageVersion)
        require(root.t("remoteBookId") == request.remoteBookId && root.t("threadId") == request.threadId)
        val physical = page(root.integer("physicalPage"))
        val expected = when (val target = request.target) { is SourceForumTargetV1.PhysicalPage -> target.page; is SourceForumTargetV1.Post -> requireNotNull(request.resolvedPhysicalPage) }
        require(physical == expected)
        reserveReaderBlocks(root)
        val documentRoot = root.obj("document"); require(documentRoot.integer("version") == 2 && documentRoot.string("kind") == "threadPage")
        requireReaderJsonNesting(documentRoot.toString())
        val contentId = documentRoot.obj("identity").t("contentId")
        val document = ReaderDocumentJsonCodec.decodeRemote(documentRoot, request.sourceId, request.remoteBookId, contentId)
        val posts = document.blocks.filterIsInstance<ReaderBlock.Post>()
        require(posts.isNotEmpty() && posts.all { it.authorId != null })
        if (posts.size > limits.maxPostsPerOperation) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
        unique(posts.map { it.postId })
        if (request.target is SourceForumTargetV1.Post) require(posts.any { it.postId == request.target.pid })
        val owner = root.t("ownerId")
        val complete = root.boolean("pageComplete"); val end = root.boolean("threadEnd"); val next = root.ni("nextPhysicalPage")?.let(::page)
        require(!end || complete && next == null)
        require(!complete || end || next != null && next > physical)
        require(next == null || next > physical)
        val navigation = navigation(root.obj("navigation"), request, physical, contentId)
        val allBlocks = document.blocks.flatMap { it.nestedBlocks() }.toMutableList()
        val presentations = root.array("postPresentation").also { require(it.size <= 2000) }.map { element ->
            val item = element.jsonObject; item.exact("postId", "avatarUrl", "signature")
            val pid = item.t("postId"); require(posts.any { it.postId == pid })
            val signature = item.getValue("signature").takeUnless { it == JsonNull }?.jsonArray?.let { blocks ->
                require(blocks.size in 1..96)
                val wrapper = JsonObject(documentRoot + ("blocks" to blocks) + ("anchors" to JsonArray(emptyList())))
                requireReaderJsonNesting(wrapper.toString())
                ReaderDocumentJsonCodec.decodeRemote(wrapper, request.sourceId, request.remoteBookId, contentId).blocks.also { decoded ->
                    require(decoded.flatMap { it.nestedBlocks() }.none { it is ReaderBlock.Post })
                    allBlocks.addAll(decoded.flatMap { it.nestedBlocks() })
                }
            }
            SourceForumPresentationV1(pid, item.n("avatarUrl", 4096)?.also { SourceSearchJsonCodec.admitUrl(it, origins) }, signature)
        }
        unique(presentations.map { it.postId }); unique(allBlocks.map { it.blockId })
        require(allBlocks.size <= MAX_READER_NESTED_BLOCKS)
        unique(allBlocks.mapNotNull { it.anchorId })
        allBlocks.flatMap { it.inlineSpans() }.forEach { span ->
            val link = span.kind as? ReaderInlineKind.Link
            val target = link?.target as? ReaderLinkTarget.ExternalHttps
            target?.let { SourceSearchJsonCodec.admitUrl(it.url, origins) }
        }
        allBlocks.filterIsInstance<ReaderBlock.Image>().forEach { image -> SourceSearchJsonCodec.admitUrl((image.resource as ReaderResourceRef.RemoteHttps).url, origins) }
        val native = if (pageVersion == 2 && (complete || root.array("candidates").isNotEmpty()))
            nativeForumResponse(request, physical, owner, nativeResponse) else null
        if (pageVersion == 2 && complete) nativeCoverage(requireNotNull(native), posts, physical, owner, end, next)
        val catalogueSource = if (pageVersion == 2) catalogueSource(root, physical, owner, native) else null
        val candidates = root.array("candidates").also {
            require(it.size <= 256)
            if (it.size > limits.maxCandidates) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
        }.map { element ->
            val candidate = element.jsonObject; candidate.exact("entryId", "label", "startPid", "provenancePostId", "displayOrder")
            val provenance = candidate.t("provenancePostId")
            if (pageVersion == 1) require(
                posts.getOrNull(0)?.let { it.postId == provenance && it.authorId == owner } == true ||
                    posts.getOrNull(1)?.let { it.postId == provenance && it.authorId == owner } == true)
            else require(provenance == requireNotNull(catalogueSource).postId)
            SourceForumCandidateV1(candidate.t("entryId"), candidate.t("label", 512), candidate.t("startPid"), provenance, candidate.integer("displayOrder").also { require(it in 0..1_000_000_000) })
        }
        unique(candidates.map { it.entryId }); unique(candidates.map { it.startPid }); unique(candidates.map { it.displayOrder })
        val candidatesComplete = root.boolean("candidatesComplete")
        val cover = root.obj("coverEvidence").let {
            when (it.string("state")) {
                "present" -> { it.exact("state", "url", "postId"); val pid = it.t("postId"); require(posts.any { post -> post.postId == pid }); SourceForumCoverV1.Present(it.t("url", 4096).also { url -> SourceSearchJsonCodec.admitUrl(url, origins) }, pid) }
                "absent" -> { it.exact("state"); require(complete); SourceForumCoverV1.Absent }
                "unresolved" -> { it.exact("state"); SourceForumCoverV1.Unresolved }
                else -> error("Invalid cover evidence")
            }
        }
        val bytes = root.toString().encodeToByteArray().size; require(bytes <= limits.maxNormalizedBytesPerOperation)
        return SourceForumPage(request.sourceId, request.requestId, request.remoteBookId, request.threadId, physical, owner, complete, next, end, document, navigation, presentations, candidates, candidatesComplete, catalogueSource, cover, bytes)
    }

    private data class NativeForumPost(val pid: String, val author: String, val physicalFloor: Int?,
        val declaredFloor: Int?, val noDeclaration: Boolean)
    private data class NativeForumResponse(val variables: JsonObject, val thread: JsonObject, val rows: List<NativeForumPost>)

    /** Called only while the exact GET response is live; no raw tree/body escapes this admission. */
    private fun nativeForumResponse(request: SourceForumRequestV1, physical: Int, owner: String,
        response: SourceNetworkResponse?): NativeForumResponse {
        val native = requireNotNull(response)
        require(native.status in 200..299 && native.status != 206 && native.cacheState == NetworkCacheState.BYPASSED && native.bytes == null)
        val raw = requireNotNull(native.text)
        if (raw.encodeToByteArray().size > 4 * 1024 * 1024) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
        val variables = requireNotNull(decodeObject(raw, 16, publicResponse = true)["Variables"]).jsonObject
        val thread = requireNotNull(variables["thread"]).jsonObject
        require(nativeId(requireNotNull(thread["tid"])) == request.threadId && nativeId(requireNotNull(thread["authorid"])) == owner)
        variables["page"]?.let { require(nativeFloor(it) == physical) }
        val rows = requireNotNull(variables["postlist"]).jsonArray
        if (rows.size > 2000) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
        require(rows.isNotEmpty())
        val seen = HashSet<String>(rows.size)
        val posts = rows.map { element ->
            val row = element.jsonObject
            nativeAliases(row, nativePidAliases)
            val pid = nativeId(requireNotNull(row["pid"].takeUnless { it == JsonNull } ?: row["id"]))
            val author = nativeId(requireNotNull(row["authorid"]))
            require(seen.add(pid))
            row["tid"]?.let { require(nativeId(it) == request.threadId) }
            require(row["message"] is JsonPrimitive && row.getValue("message").jsonPrimitive.isString)
            nativeAliases(row, nativeFloorAliases)
            var physicalFloor: Int? = null
            for (name in nativeFloorAliases) {
                val alias = row[name] ?: continue
                if (alias == JsonNull || nativeScalar(alias).isEmpty()) continue
                val number = nativeFloor(alias)
                if (physicalFloor == null) physicalFloor = number
            }
            require(physicalFloor != 1 || author == owner)
            // Position aliases bind physical content but cannot invent declared catalogue roles.
            val declaration = row["number"].takeUnless { it == JsonNull } ?: row["floor"]
            val floor = declaration?.takeUnless { it == JsonNull || nativeScalar(it).isEmpty() }?.let(::nativeFloor)
            NativeForumPost(pid, author, physicalFloor, floor, nativeBlank(row["number"]) && nativeBlank(row["floor"]))
        }
        return NativeForumResponse(variables, thread, posts)
    }

    private fun nativeCoverage(native: NativeForumResponse, posts: List<ReaderBlock.Post>, physical: Int,
        owner: String, end: Boolean, next: Int?) {
        val perPage = nativeFloor(requireNotNull(native.variables["ppp"])).also { require(it <= 2000) }
        val replies = nativeScalar(requireNotNull(native.thread["replies"]))
        require(nativeNonnegativeCount.matches(replies))
        val total = requireNotNull(replies.toLongOrNull()).also { require(it <= 9_007_199_254_740_991L) } + 1
        val pages = (total + perPage - 1) / perPage
        if (pages > 256) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
        require(physical.toLong() <= pages)
        for (name in arrayOf("totalpage", "totalPage", "total_page", "maxpage")) {
            native.variables[name]?.let { require(nativeFloor(it).toLong() == pages) }
        }
        require(end == (physical.toLong() == pages) && next == if (end) null else physical + 1)
        val listed = native.rows
        var canonical = listed
        if (physical == 1) {
            val laterMin = IntArray(listed.size)
            var minimum = Int.MAX_VALUE
            for (index in listed.indices.reversed()) {
                laterMin[index] = minimum
                listed[index].physicalFloor?.let { minimum = minOf(minimum, it) }
            }
            val displaced = BooleanArray(listed.size) { index -> listed[index].physicalFloor?.let { it > laterMin[index] } == true }
            var inOrderMax = 0
            listed.forEachIndexed { index, post ->
                if (!displaced[index]) post.physicalFloor?.let { inOrderMax = maxOf(inOrderMax, it) }
            }
            canonical = listed.filterIndexed { index, post -> !displaced[index] || requireNotNull(post.physicalFloor) <= inOrderMax }
            // The same precise insertion proof as the producer: a proved original,
            // contiguous raw floorless prefix and every ordinary floor in order.
            if (listed[0].physicalFloor == 1 && listed.getOrNull(1)?.physicalFloor == null) {
                var prefixEnd = 1
                while (prefixEnd < listed.size && listed[prefixEnd].physicalFloor == null) prefixEnd++
                val expected = minOf(perPage.toLong(), total).toInt()
                if (canonical.size - prefixEnd + 1 == expected && canonical.withIndex().all { (index, post) ->
                    index < prefixEnd || post.physicalFloor == index - prefixEnd + 2
                }) canonical = canonical.filterIndexed { index, _ -> index == 0 || index >= prefixEnd }
            }
        }
        val capacity = minOf(perPage.toLong(), total - (physical - 1L) * perPage)
        require(canonical.isNotEmpty() && canonical.size.toLong() <= capacity)
        if (physical == 1) require(canonical.first().let { it.author == owner && (it.physicalFloor == null || it.physicalFloor == 1) })
        if ("page" !in native.variables) {
            val sparseWindow = canonical.size.toLong() < capacity && !(physical == 1 && total <= perPage)
            if (sparseWindow || physical > 1) {
                var knownFloor = false
                canonical.forEach { post ->
                    val floor = post.physicalFloor
                    if (floor == null) require(!sparseWindow) else {
                        knownFloor = true
                        require(floor > (physical - 1L) * perPage && floor <= physical.toLong() * perPage)
                    }
                }
                require(knownFloor)
            }
        }
        var previousFloor = 0
        canonical.forEachIndexed { index, post ->
            post.physicalFloor?.let { floor ->
                require(floor > previousFloor)
                previousFloor = floor
                if (canonical.size.toLong() < capacity) {
                    require(floor > (physical - 1L) * perPage && floor <= physical.toLong() * perPage)
                    if (physical == 1) require(floor >= index + 1)
                }
            }
        }
        // Nominal slots bound topology/capacity, not the cardinality of source-visible rows.
        require(posts.size == canonical.size)
        posts.forEachIndexed { index, post ->
            val source = canonical[index]
            require(post.postId == source.pid && post.authorId == source.author && post.floor == source.physicalFloor)
        }
    }

    private fun catalogueSource(root: JsonObject, physical: Int, owner: String, native: NativeForumResponse?): ForumCatalogueSource? {
        val value = root.getValue("catalogueSource")
        if (root.array("candidates").isEmpty() || physical != 1) {
            require(value == JsonNull && root.array("candidates").isEmpty())
            return null
        }
        val proof = value.jsonObject
        proof.exact("kind", "postId", "authorId", "listedIndex", "floor")
        val selected = ForumCatalogueSource(requireNotNull(ForumCatalogueSourceKind.entries.singleOrNull { it.wireValue == proof.string("kind") }),
            proof.t("postId"), proof.t("authorId"), proof.integer("listedIndex"), proof.ni("floor"))
        require(selected.authorId == owner)
        val rows = requireNotNull(native).rows
        require(selected.listedIndex in rows.indices)
        val source = rows[selected.listedIndex]
        require(selected.postId == source.pid && selected.authorId == source.author && selected.floor == source.declaredFloor)
        val firstQualified = rows.first().let { it.author == owner && (it.noDeclaration || it.declaredFloor == 1) }
        require(when (selected.kind) {
            ForumCatalogueSourceKind.FIRST -> firstQualified
            ForumCatalogueSourceKind.LISTED_SECOND -> firstQualified && source.declaredFloor != 2
            ForumCatalogueSourceKind.DECLARED_FLOOR_TWO -> source.declaredFloor == 2 && rows.count { it.author == owner && it.declaredFloor == 2 } == 1
        })
        return selected
    }

    private fun nativeScalar(value: JsonElement): String {
        require(value is JsonPrimitive && value != JsonNull)
        if (value.isString) return value.content
        require(mobileInteger(value))
        return value.content.toLongOrNull()?.toString() ?: value.content.toBigDecimal().longValueExact().toString()
    }
    private fun nativeId(value: JsonElement): String = nativeScalar(value).also {
        require(nativePositiveId.matches(it))
    }
    private fun nativeFloor(value: JsonElement): Int {
        val scalar = nativeScalar(value)
        require(nativePositiveFloor.matches(scalar))
        return requireNotNull(scalar.toIntOrNull()).also { require(it in 1..1_000_000_000) }
    }
    private fun nativeBlank(value: JsonElement?): Boolean = value == null || value == JsonNull || nativeScalar(value).isBlank()
    private fun nativeAliases(row: JsonObject, names: Array<String>) {
        var expected: String? = null
        for (name in names) {
            val value = row[name] ?: continue
            if (value == JsonNull) continue
            val scalar = nativeScalar(value)
            if (scalar.isEmpty()) continue
            require(expected == null || expected == scalar)
            expected = scalar
        }
    }
    private fun reserveReaderBlocks(root: JsonObject) {
        var count = 0
        val pending = java.util.ArrayDeque<JsonElement>()
        pending.add(root.getValue("document"))
        pending.add(root.getValue("postPresentation"))
        while (pending.isNotEmpty()) {
            when (val value = pending.removeLast()) {
                is JsonObject -> {
                    if ("kind" in value && "id" in value) {
                        count++; require(count <= MAX_READER_NESTED_BLOCKS)
                    }
                    value.values.forEach { pending.add(it) }
                }
                is JsonArray -> value.forEach { pending.add(it) }
                is JsonPrimitive -> Unit
            }
        }
    }

    private fun navigation(root: JsonObject, request: SourceForumRequestV1, physical: Int, contentId: String): SourceForumNavigationV1 {
        root.exact("kind", "identity", "revision", "catalogueEntries"); require(root.string("kind") == "forumThreadNavigation")
        val identity = root.obj("identity"); identity.exact("sourceId", "remoteBookId", "threadId")
        require(identity.t("sourceId") == request.sourceId && identity.t("remoteBookId") == request.remoteBookId && identity.t("threadId") == request.threadId)
        val entries = root.array("catalogueEntries").also { require(it.size in 1..100_000) }.map { element ->
            val entry = element.jsonObject; entry.shape(setOf("entryId", "label", "contentId", "physicalPage", "order", "selectionRole"), setOf("postId"))
            SourceForumNavigationEntryV1(entry.t("entryId"), entry.t("label", 4096), entry.t("contentId"), page(entry.integer("physicalPage")), entry.integer("order").also { require(it in 0..1_000_000_000) }, entry.string("selectionRole").also { require(it == "canonical" || it == "alias") }, entry["postId"]?.let { entry.t("postId") })
        }
        unique(entries.map { it.entryId })
        entries.groupBy { it.physicalPage }.values.forEach { aliases -> require(aliases.count { it.selectionRole == "canonical" } <= 1 && aliases.map { it.contentId }.toSet().size == 1) }
        require(entries.any { it.physicalPage == physical && it.contentId == contentId })
        require(entries.filter { it.physicalPage == physical }.all { it.contentId == contentId })
        return SourceForumNavigationV1(request.sourceId, request.remoteBookId, request.threadId, root.t("revision", 256), entries)
    }
}

