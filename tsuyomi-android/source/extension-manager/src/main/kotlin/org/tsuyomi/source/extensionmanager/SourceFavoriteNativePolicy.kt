/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.net.URI
import java.net.URLEncoder
import java.nio.charset.Charset
import java.util.UUID
import org.tsuyomi.core.network.ProtectedSourceMutationRule
import org.tsuyomi.core.network.ProtectedSourceNativeRule
import org.tsuyomi.core.network.ProtectedSourceTransaction
import org.tsuyomi.shared.sourcecontract.*

/** Signed origin/method authority plus exact, one-operation requests. Site syntax stays in the producer. */
internal class SourceFavoriteNativePolicy(policy: SourcePolicyV1?) {
    private val rules = java.util.IdentityHashMap<SourcePolicyRequest, ProtectedSourceNativeRule>()
    private val mutations = listOfNotNull(policy?.favorites?.add, policy?.favorites?.remove).map { it.mutate }
    init {
        listOfNotNull(policy?.favorites?.add, policy?.favorites?.remove).forEach { sequence ->
            (listOf(sequence.stateRead, sequence.verifyRead) + listOfNotNull(sequence.preflight?.request)).forEach { request ->
                rules[request] = ProtectedSourceNativeRule(request.destination.surface(), request.method, request.referrer?.surface(),
                    request.redirects.map { it.surface() }, if (request.accept == null) emptySet() else setOf("accept"), false)
            }
        }
    }
    val grantedRules: List<ProtectedSourceNativeRule> get() = rules.values.toList()
    val mutationRules: List<ProtectedSourceMutationRule> = mutations.map { ProtectedSourceMutationRule(it.origin, it.method) }.distinct()

    suspend fun request(session: ProtectedSourceTransaction, request: SourcePolicyRequest, lease: SourceFavoriteWriteLease,
        inputs: Map<SourcePolicyBindingName, String?>, admission: suspend () -> Unit): SourceNetworkResponse {
        val built = request.expandNative(inputs)
        return transientRead(built, admission = admission) {
            execute(session, requireNotNull(rules[request]), built, request.redirects.map { it.expand(inputs) }, admission)
        }
    }

    suspend fun mutate(session: ProtectedSourceTransaction, declaration: SourcePolicyMutation, built: SourceNetworkRequest,
        admission: suspend () -> Unit, acceptance: suspend () -> Unit): SourceNetworkResponse {
        admission()
        require(mutations.any { it === declaration } && built.method == declaration.method)
        require(built.cache == NetworkCacheMode.NETWORK_ONLY && built.semanticCacheKey == null)
        SourceSearchJsonCodec.admitUrl(built.url, setOf(declaration.origin))
        built.referrerUrl?.let { SourceSearchJsonCodec.admitUrl(it, setOf(declaration.origin)) }
        val headers = built.headers.keys.filterNot { it.equals("Content-Type", true) }.toSet()
        val rule = ProtectedSourceNativeRule(exactSurface(URI(built.url)), built.method,
            built.referrerUrl?.let { exactSurface(URI(it)) }, emptyList(), headers, true)
        return execute(session, rule, built, emptyList(), admission, acceptance)
    }

    private suspend fun execute(session: ProtectedSourceTransaction, rule: ProtectedSourceNativeRule, built: SourceNetworkRequest,
        redirects: List<String>, admission: suspend () -> Unit, acceptance: suspend () -> Unit = {}): SourceNetworkResponse {
        admission()
        val headers = built.headers.filterKeys { !it.equals("Content-Type", true) }.toMutableMap()
        val suppliedType = built.headers.entries.singleOrNull { it.key.equals("Content-Type", true) }?.value
        val contentType = if (built.form != null) "application/x-www-form-urlencoded; charset=UTF-8" else suppliedType
        val body = built.form?.entries?.joinToString("&") { (key, value) -> "${encode(key, Charsets.UTF_8)}=${encode(value, Charsets.UTF_8)}" }
            ?.encodeToByteArray() ?: built.utf8Body?.encodeToByteArray()
        try {
            require((body?.size ?: 0) + headers.entries.sumOf { it.key.encodeToByteArray().size + it.value.encodeToByteArray().size } +
                (URI(built.url).rawQuery?.encodeToByteArray()?.size ?: 0) <= 65536)
            return session.request(rule, built.url, headers, body, contentType, built.decode, built.referrerUrl, redirects) {
                admission()
                acceptance()
                admission()
            }.also { admission() }
        } finally { body?.fill(0); headers.clear() }
    }
}

/** Existing finite signed read grammar, shared by read and favorite transaction owners. */
internal fun SourcePolicyRequest.expandNative(inputs: Map<SourcePolicyBindingName, String?>,
    selections: Map<String, String> = emptyMap(), multipartBoundary: String? = null): SourceNetworkRequest {
    val fields = body?.fields?.map { it.name to it.value.nativeValue(inputs, selections) }
    val headers = linkedMapOf<String, String>()
    accept?.let { headers["Accept"] = it }
    var form: Map<String, String>? = null
    var textBody: String? = null
    if (fields != null) {
        when (requireNotNull(body).encoding) {
            SourcePolicyBodyEncoding.URLENCODED_UTF8 -> form = fields.toMap()
            SourcePolicyBodyEncoding.MULTIPART_UTF8 -> {
                val boundary = multipartBoundary ?: ("tsuyomi-" + UUID.randomUUID().toString())
                require(boundary.matches(MULTIPART_BOUNDARY))
                headers["Content-Type"] = "multipart/form-data; boundary=$boundary"
                textBody = buildString {
                    fields.forEach { (name, value) ->
                        require(name.none { it in "\"\\\r\n" } && !value.contains(boundary))
                        append("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n")
                    }
                    append("--$boundary--\r\n")
                }
            }
            else -> {
                val charset = Charset.forName(if (body.encoding == SourcePolicyBodyEncoding.URLENCODED_GB18030) "GB18030" else "Big5-HKSCS")
                headers["Content-Type"] = "application/x-www-form-urlencoded; charset=${charset.name()}"
                textBody = fields.joinToString("&") { (key, value) -> "${encode(key, charset)}=${encode(value, charset)}" }
            }
        }
    }
    return SourceNetworkRequest(destination.expand(inputs, selections), method, headers, form, textBody, decode,
        NetworkCacheMode.NETWORK_ONLY, referrerUrl = referrer?.expand(inputs, selections))
}

private val MULTIPART_BOUNDARY = Regex("[A-Za-z0-9'()+_,./:=?-]{1,70}")

private fun SourcePolicyValue.nativeValue(inputs: Map<SourcePolicyBindingName, String?>, selections: Map<String, String>): String = when (this) {
    is SourcePolicyValue.Literal -> value
    is SourcePolicyValue.Binding -> requireNotNull(inputs[name])
    is SourcePolicyValue.FilterValue -> selections[id] ?: defaultValue
    is SourcePolicyValue.Template -> parts.joinToString("") { it.nativeValue(inputs, selections) }
}.also { require(it.none { char -> Character.isISOControl(char) }); require(it.encodeToByteArray().size <= 65536) }

private fun SourcePolicyUri.surface() = org.tsuyomi.core.network.ProtectedSourceSurface(origin, path.map { (it as? SourcePolicyValue.Literal)?.value })
private fun encode(value: String, charset: Charset) = URLEncoder.encode(value, charset.name()).replace("+", "%20")
