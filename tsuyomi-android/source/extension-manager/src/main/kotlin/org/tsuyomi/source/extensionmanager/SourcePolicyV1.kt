/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import org.tsuyomi.shared.sourcecontract.DecodeMode
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.NetworkMethod
import org.tsuyomi.shared.sourcecontract.SourceId
import org.tsuyomi.shared.sourcecontract.SourceSearchKind

/** Authenticated companion declaration, not execution or website-write authorization. */
class SourcePolicyV1 internal constructor(
    val sourceId: SourceId,
    val home: SourcePolicyHome?,
    val account: SourcePolicyRead?,
    val history: SourcePolicyRead?,
    val favorites: SourcePolicyFavorites?,
    val forum: SourcePolicyForum?,
    internal val canonicalJson: String,
    val nativeReads: SourcePolicyNativeReads? = null,
    val recognizedBookUrls: SourcePolicyRecognizedBookUrls? = null,
) {
    val schemaVersion: Int get() = 1
    val effectiveCapabilities: Set<String> = java.util.Collections.unmodifiableSet(buildSet {
        if (home != null) add("source-home:read")
        if (account != null) add("source-account:read")
        if (history != null) add("source-history:read")
        if (favorites != null) {
            add("remote-library:read:flat")
            if (favorites.add != null) add("remote-library:write:add")
            if (favorites.remove != null) add("remote-library:write:remove")
        }
        if (forum != null) {
            add("source-forum:read")
            forum.modes.forEach { add("source-forum:mode:${it.wireValue}") }
            if (forum.ownerCatalogueCandidates) add("source-forum:catalogue-discovery")
        }
    })
    /** The SDK activation owner must check these without legacy fallback before execution. */
    val requiredExports: Set<String> = java.util.Collections.unmodifiableSet(buildSet {
        if (home != null) addAll(listOf("buildHomeRequestV2", "parseHomeV2"))
        if (account != null) add("parseAccountV1")
        if (history != null) addAll(listOf("parseReadHistoryPageV1", "parseAccountV1"))
        if (favorites != null) {
            add("parseAccountV1")
            add("parseFavoritesPageV1")
            if (favorites.add != null || favorites.remove != null) addAll(listOf("parseFavoriteStateV1", "buildFavoriteMutationV1"))
        }
        if (forum != null) addAll(listOf("buildForumPageRequestV1", "parseForumPostResolutionV1", "parseForumPageV${forum.pageVersion}"))
        nativeReads?.routes?.forEach { route ->
            when (route.operation) {
                SourcePolicyNativeReadOperation.SEARCH, SourcePolicyNativeReadOperation.SEARCH_AUTHOR -> add("classifyPage")
                SourcePolicyNativeReadOperation.DETAIL -> addAll(listOf("buildDetailRequest", "parseDetail", "classifyPage"))
                SourcePolicyNativeReadOperation.DIRECTORY -> addAll(listOf("buildDirectoryRequest", "parseDirectory", "classifyPage"))
                SourcePolicyNativeReadOperation.UPDATE_CHECK -> addAll(listOf("buildUpdateCheckV2Request", "parseUpdateCheckV2", "classifyPage"))
                SourcePolicyNativeReadOperation.CHAPTER -> addAll(listOf("buildChapterRequest", "parseChapter", "classifyPage"))
                SourcePolicyNativeReadOperation.FORUM_BOUNDARY -> addAll(listOf("buildForumBoundaryRequestV1", "parseForumBoundaryV1"))
                else -> Unit // Home and forum exports are declared by their required capability above.
            }
        }
    })

    companion object {
        const val ASSET_PATH = "assets/source-policy-v1.json"
        const val MAX_BYTES = 256 * 1024
    }
}

/** Host-only public book URL recognition; it grants no request, JavaScript call or origin. */
class SourcePolicyRecognizedBookUrls internal constructor(val routes: List<SourcePolicyBookUrlRule>) {
    val version: Int get() = 1
}
class SourcePolicyBookUrlRule internal constructor(
    val origin: HttpsOrigin,
    val path: List<SourcePolicyBookUrlValue>,
    val query: List<SourcePolicyBookUrlQueryField>,
)
class SourcePolicyBookUrlQueryField internal constructor(val name: String, val value: SourcePolicyBookUrlValue)
sealed interface SourcePolicyBookUrlValue {
    class Literal internal constructor(val value: String) : SourcePolicyBookUrlValue
    class BookId internal constructor(val prefix: String, val suffix: String) : SourcePolicyBookUrlValue
}

/** Closed SDK operation identities, never names supplied by JavaScript. */
enum class SourcePolicyNativeReadOperation(val wireValue: String) {
    HOME("home.read"), DETAIL("detail.read"), DIRECTORY("directory.read"), CHAPTER("chapter.read"),
    FORUM_PAGE("forum.page"), FORUM_RESOLVE("forum.resolve"), FORUM_BOUNDARY("forum.boundary"),
    SEARCH("search.read"), SEARCH_AUTHOR("search.author"), UPDATE_CHECK("update.check"),
}
class SourcePolicyNativeReads internal constructor(val routes: List<SourcePolicyNativeReadRoute>) {
    val version: Int get() = 1
}
class SourcePolicyNativeReadRoute internal constructor(
    val operation: SourcePolicyNativeReadOperation,
    val read: SourcePolicyRequest,
    val filters: List<SourcePolicyFilterConstraint>,
    val searchKinds: List<SourceSearchKind> = emptyList(),
    /** Exact finite safe literal whose Home family collides with this native keyword/TAG query. */
    val searchValue: String? = null,
)
class SourcePolicyFilterConstraint internal constructor(val id: String, val value: String, val defaultValue: String)

class SourcePolicyHome internal constructor() { val version: Int get() = 2 }
class SourcePolicyRead internal constructor(val read: SourcePolicyRequest) { val version: Int get() = 1 }
class SourcePolicyFavorites internal constructor(
    val read: SourcePolicyRequest,
    val add: SourcePolicyFavoriteSequence?,
    val remove: SourcePolicyFavoriteSequence?,
    val nativeRouting: SourcePolicyFavoriteNativeRouting? = null,
    val writeIdentity: SourcePolicyFavoriteWriteIdentity? = null,
) {
    val version: Int get() = 1
    val topology: String get() = "flat"
}
class SourcePolicyFavoriteNativeRouting internal constructor() { val version: Int get() = 1 }
class SourcePolicyFavoriteWriteIdentity internal constructor() {
    val version: Int get() = 1
    val mode: String get() = "credential-bound"
}
class SourcePolicyForum internal constructor(
    val modes: List<SourcePolicyForumMode>,
    val ownerCatalogueCandidates: Boolean,
    val limits: SourcePolicyForumLimits,
    /** Exact negotiated page/parser version: 1, 2, or Host API 1.6 producer-ordered 3. */
    val pageVersion: Int,
) {
    val version: Int get() = 1
    val navigationVersion: Int get() = 1
}
enum class SourcePolicyForumMode(val wireValue: String) { OWNER("owner"), REPLIES("replies") }
class SourcePolicyForumLimits internal constructor(
    val maxCandidates: Int,
    val maxDistinctPagesPerBuild: Int,
    val maxPhysicalPagesPerSpan: Int,
    val maxPostsPerOperation: Int,
    val maxNormalizedBytesPerOperation: Int,
    val deadlineMs: Int,
)
enum class SourcePolicyBindingName(val wireValue: String) {
    BOOK_ID("bookId"), RECORD_ID("recordId"), ACCOUNT_ID("accountId"), AUTHOR_ID("authorId"), CURSOR("cursor"),
    PAGE("page"), THREAD_ID("threadId"), OWNER_ID("ownerId"), PID("pid"), ACTION("action"), CHAPTER_ID("chapterId"),
}
enum class SourcePolicyBindingType(val wireValue: String) {
    ID("id"), POSITIVE_INTEGER("positiveInteger"), CURSOR("cursor"), ACTION("action"),
}
sealed interface SourcePolicyValue {
    class Literal internal constructor(val value: String) : SourcePolicyValue
    class Binding internal constructor(val name: SourcePolicyBindingName, val type: SourcePolicyBindingType) : SourcePolicyValue
    class FilterValue internal constructor(val id: String, val defaultValue: String) : SourcePolicyValue
    class Template internal constructor(val parts: List<SourcePolicyValue>) : SourcePolicyValue
}
enum class SourcePolicyQueryEncoding(val wireValue: String) { UTF8("utf-8"), GB18030("gb18030"), BIG5_HKSCS("big5-hkscs") }
enum class SourcePolicyBodyEncoding(val wireValue: String) {
    URLENCODED_UTF8("urlencoded-utf8"), URLENCODED_GB18030("urlencoded-gb18030"),
    URLENCODED_BIG5_HKSCS("urlencoded-big5-hkscs"), MULTIPART_UTF8("multipart-utf8"),
}
enum class SourcePolicyPresence(val wireValue: String) { REQUIRED("required"), WHEN_PRESENT("when-present") }
class SourcePolicyQueryField internal constructor(val name: String, val value: SourcePolicyValue, val presence: SourcePolicyPresence)
class SourcePolicyBodyField internal constructor(val name: String, val value: SourcePolicyValue)
class SourcePolicyUri internal constructor(
    val origin: HttpsOrigin,
    val path: List<SourcePolicyValue>,
    val query: List<SourcePolicyQueryField>,
    val queryEncoding: SourcePolicyQueryEncoding,
)
class SourcePolicyBody internal constructor(val encoding: SourcePolicyBodyEncoding, val fields: List<SourcePolicyBodyField>)
class SourcePolicyRequest internal constructor(
    val destination: SourcePolicyUri,
    val method: NetworkMethod,
    val body: SourcePolicyBody?,
    val headers: List<Nothing>,
    val decode: DecodeMode,
    val referrer: SourcePolicyUri?,
    /** Every entry is the next exact GET destination; order is authenticated. */
    val redirects: List<SourcePolicyUri>,
    /** Optional exact non-secret Accept value; never an arbitrary read header map. */
    val accept: String? = null,
) { val cache: String get() = "network-only" }
class SourcePolicyPreflight internal constructor(val request: SourcePolicyRequest) {
    val nonMutating: Boolean get() = true
}
class SourcePolicyMutation internal constructor(val origin: HttpsOrigin, val method: NetworkMethod)
class SourcePolicyFavoriteSequence internal constructor(
    val stateRead: SourcePolicyRequest, val verifyRead: SourcePolicyRequest,
    val preflight: SourcePolicyPreflight?, val mutate: SourcePolicyMutation,
) { val maxMutations: Int get() = 1 }
