/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.tsuyomi.shared.sourcecontract.*

class SourceFavoriteNativePolicyTest {
    private val inputs = mapOf(SourcePolicyBindingName.BOOK_ID to "book", SourcePolicyBindingName.ACTION to "add")
    @Test fun signedMutationAuthorityContainsOnlyDeclaredOriginAndMethod() {
        val policy = requireNotNull(projectionPackage().sourcePolicy)
        val native = SourceFavoriteNativePolicy(policy)
        assertTrue(native.mutationRules.all { it.origin == HttpsOrigin("https://source.example") && it.method == NetworkMethod.POST })
        assertTrue(native.grantedRules.all { !it.mutation })
    }
    @Test fun preflightBodyIsBuiltFromCapturedFieldsWithoutNativeSiteExtraction() {
        val request = requireNotNull(projectionPackage().sourcePolicy?.favorites?.add?.preflight).request.expandNative(inputs)
        assertEquals(NetworkMethod.POST, request.method)
        assertEquals(NetworkCacheMode.NETWORK_ONLY, request.cache)
        val type = requireNotNull(request.headers["Content-Type"])
        assertTrue(type.startsWith("multipart/form-data; boundary="))
        val body = requireNotNull(request.utf8Body)
        assertTrue(body.contains("name=\"book\"\r\n\r\nbook\r\n"))
        assertTrue(body.contains("name=\"action\"\r\n\r\nadd\r\n"))
        assertTrue(body.endsWith("--${type.substringAfter("boundary=")}--\r\n"))
    }
    @Test fun staticUtf8AndLegacyFormEncodingsKeepExactPayloadSemantics() {
        val template = requireNotNull(projectionPackage().sourcePolicy?.favorites?.add?.preflight).request
        fun request(encoding: SourcePolicyBodyEncoding) = SourcePolicyRequest(template.destination, NetworkMethod.POST,
            SourcePolicyBody(encoding, listOf(SourcePolicyBodyField("title", SourcePolicyValue.Literal("中文 +")))),
            emptyList(), DecodeMode.UTF8, null, emptyList()).expandNative(emptyMap())
        assertEquals(mapOf("title" to "中文 +"), request(SourcePolicyBodyEncoding.URLENCODED_UTF8).form)
        for (encoding in listOf(SourcePolicyBodyEncoding.URLENCODED_GB18030, SourcePolicyBodyEncoding.URLENCODED_BIG5_HKSCS)) {
            val built = request(encoding)
            assertTrue(requireNotNull(built.utf8Body).all { it.code < 128 })
            assertTrue(requireNotNull(built.headers["Content-Type"]).startsWith("application/x-www-form-urlencoded; charset="))
        }
    }
    @Test fun absentCapturedBindingCannotBecomeEmptyOrBorrowAnotherInput() {
        val request = requireNotNull(projectionPackage().sourcePolicy?.favorites?.add?.preflight).request
        assertThrows(IllegalArgumentException::class.java) { request.expandNative(emptyMap()) }
    }
    @Test fun bodyControlCharactersAreRejectedBeforeNativeHandoff() {
        val request = requireNotNull(projectionPackage().sourcePolicy?.favorites?.add?.preflight).request
        assertThrows(IllegalArgumentException::class.java) { request.expandNative(inputs + (SourcePolicyBindingName.BOOK_ID to "book\r\nInjected")) }
    }
}
