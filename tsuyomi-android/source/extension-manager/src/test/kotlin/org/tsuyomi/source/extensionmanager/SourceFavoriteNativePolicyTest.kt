/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import org.junit.Assert.*
import org.junit.Test
import org.tsuyomi.shared.sourcecontract.*

class SourceFavoriteNativePolicyTest {
    private val lease = SourceFavoriteWriteLease(projectionSource, "book", "account", true, "a".repeat(64), "1.0.0", "grant", 1, 1, "authority")
    private val inputs = mapOf(SourcePolicyBindingName.BOOK_ID to "book", SourcePolicyBindingName.ACCOUNT_ID to "account", SourcePolicyBindingName.ACTION to "add")

    @Test fun jsonSlotsAreSingleUseExpiringAndBoundToExactOperationIdentity() {
        var now = 0L
        val rule = rule(SourcePolicyExtraction.JsonStringField(listOf("token")), "application/json",
            SourcePolicyExtraction.JsonStringField(listOf("account")))
        val secrets = NativeFavoriteSecrets.extract(rule, response("""{"token":"secret","account":"account"}""", "application/json"), lease, inputs) { now }
        assertEquals("secret", secrets.value("csrf", lease))
        val other = SourceFavoriteWriteLease(projectionSource, "book", "account", true, "a".repeat(64), "1.0.0", "grant", 1, 1, "authority")
        rejected { secrets.value("csrf", other) }
        now = 1_000_000L
        rejected { secrets.value("csrf", lease) }
        secrets.destroy()
        rejected { secrets.value("csrf", lease) }
        val consumed = NativeFavoriteSecrets.extract(rule, response("""{"token":"secret","account":"account"}""", "application/json"), lease, inputs) { 0L }
        consumed.consume(); rejected { consumed.value("csrf", lease) }
    }
    @Test fun credentialTokenCannotBorrowAnotherBookEvenUnderSameNullAccountAuthority() {
        val rule = requireNotNull(projectionPackage(projectionPolicy("native-credential-favorite-toggle")).sourcePolicy?.favorites?.add?.preflight).response
        val owner = SourceFavoriteWriteLease(projectionSource, "123.html", null, true, "a".repeat(64), "1.0.0", "grant", 1, 1, "authority")
        val otherBook = SourceFavoriteWriteLease(projectionSource, "123", null, true, "a".repeat(64), "1.0.0", "grant", 1, 1, "authority")
        val secrets = NativeFavoriteSecrets.extract(rule, response("<JinJing>opaque-token</JinJing>", "text/html"), owner,
            mapOf(SourcePolicyBindingName.BOOK_ID to "123.html", SourcePolicyBindingName.ACCOUNT_ID to null)) { 0L }
        try {
            assertEquals("opaque-token", secrets.value("authToken", owner))
            rejected { secrets.value("authToken", otherBook) }
        } finally { secrets.destroy() }
        rejected { NativeFavoriteSecrets.extract(rule, response("<JinJing>a</JinJing><JinJing>b</JinJing>", "text/html"), owner, emptyMap()) { 0L } }
    }

    @Test fun duplicateMissingNonStringArrayAndControlJsonFieldsRetirePreflight() {
        val rule = rule(SourcePolicyExtraction.JsonStringField(listOf("token")), "application/json",
            SourcePolicyExtraction.JsonStringField(listOf("account")))
        listOf(
            """{"token":"a","token":"b","account":"account"}""",
            """{"token":3,"account":"account"}""",
            """{"token":["a"],"account":"account"}""",
            """{"token":"","account":"account"}""",
            """{"token":"a\n","account":"account"}""",
            """{"token":"a","account":"wrong"}""",
            """{"account":"account"}""",
        ).forEach { raw -> rejected { NativeFavoriteSecrets.extract(rule, response(raw, "application/json"), lease, inputs) { 0L } } }
    }
    @Test fun literalMarkersRequireUniqueOrderedDelimitersWithoutTrimming() {
        val rule = rule(SourcePolicyExtraction.LiteralMarkers("TOKEN[", "]TOKEN"), "text/plain", SourcePolicyExtraction.LiteralMarkers("ACCOUNT[", "]ACCOUNT"))
        val good = NativeFavoriteSecrets.extract(rule, response("TOKEN[ secret ]TOKEN ACCOUNT[account]ACCOUNT", "text/plain"), lease, inputs) { 0L }
        assertEquals(" secret ", good.value("csrf", lease)); good.destroy()
        listOf("TOKEN[a]TOKEN TOKEN[b]TOKEN ACCOUNT[account]ACCOUNT", "TOKEN[a]TOKEN ]TOKEN ACCOUNT[account]ACCOUNT", "]TOKEN TOKEN[a ACCOUNT[account]ACCOUNT")
            .forEach { raw -> rejected { NativeFavoriteSecrets.extract(rule, response(raw, "text/plain"), lease, inputs) { 0L } } }
    }
    @Test fun literalMarkerJsonDoesNotRequireAnObjectMemberDecoder() {
        val rule = rule(SourcePolicyExtraction.LiteralMarkers("TOKEN[", "]TOKEN"), "application/json", SourcePolicyExtraction.LiteralMarkers("ACCOUNT[", "]ACCOUNT"))
        val secrets = NativeFavoriteSecrets.extract(rule, response("[\"TOKEN[secret]TOKEN\",\"ACCOUNT[account]ACCOUNT\"]", "application/json"), lease, inputs) { 0L }
        assertEquals("secret", secrets.value("csrf", lease)); secrets.destroy()
    }
    @Test fun hiddenFormMarkersInsideInertTextOrNestedFormsNeverBecomeSecretSlots() {
        val rule = rule(SourcePolicyExtraction.HtmlHiddenField("csrf", "<form id='csrf'>", "</form>"), "text/html", SourcePolicyExtraction.LiteralMarkers("ACCOUNT[", "]ACCOUNT"))
        val form = "<form id='csrf'><input type='hidden' name='csrf' value='secret'></form>"
        listOf("<!--$form-->", "<script>var s=\"$form\";</script>", "<textarea>$form</textarea>", "<title>$form</title>", "<div data-x=\"$form\"></div>", "<form id='outer'>$form</form>")
            .forEach { raw -> rejected { NativeFavoriteSecrets.extract(rule, response(raw + "ACCOUNT[account]ACCOUNT", "text/html"), lease, inputs) { 0L } } }
    }
    @Test fun hiddenInputsDecodeReferencesExactlyOnceAndRejectAmbiguity() {
        val extraction = SourcePolicyExtraction.HtmlHiddenField("csrf", "<form id='csrf'>", "</form>")
        val assertion = SourcePolicyExtraction.LiteralMarkers("ACCOUNT[", "]ACCOUNT")
        val rule = rule(extraction, "text/html", assertion)
        val raw = "<form id='csrf'><input type='hidden' name='csrf' value='a&amp;amp;&#x21;'/></form>ACCOUNT[account]ACCOUNT"
        val secrets = NativeFavoriteSecrets.extract(rule, response(raw, "text/html"), lease, inputs) { 0L }
        assertEquals("a&amp;!", secrets.value("csrf", lease)); secrets.destroy()
        listOf(
            "<input type='hidden' name='csrf' value='a' VALUE='b'>",
            "<input type='hidden' name='csrf' value='a'><input type='hidden' name='csrf' value='b'>",
            "<input type='text' name='csrf' value='a'>",
            "<input type='hidden' name='csrf' value='a>",
            "<script><input type='hidden' name='csrf' value='a'></script>",
            "<input type='hidden' name='csrf' value='&#xD800;'>",
        ).forEach { input -> rejected { NativeFavoriteSecrets.extract(rule, response("<form id='csrf'>$input</form>ACCOUNT[account]ACCOUNT", "text/html"), lease, inputs) { 0L } } }
    }
    @Test fun missingNativeAccountAssertionCannotBeReplacedWithReceiptSyntax() {
        val rule = SourcePolicyResponse(listOf(200), "text/plain", 4096, 2,
            listOf(SourcePolicySlot("csrf", SourcePolicyExtraction.LiteralMarkers("[", "]"), 128, 1)), emptyList())
        rejected { NativeFavoriteSecrets.extract(rule, response("[secret]", "text/plain"), lease, inputs) { 0L } }
    }
    @Test fun responseMediaStatusSizeAndFieldBudgetsAreEnforcedBeforeExtraction() {
        val base = rule(SourcePolicyExtraction.LiteralMarkers("[", "]"), "text/plain", SourcePolicyExtraction.LiteralMarkers("ACCOUNT[", "]ACCOUNT"))
        rejected { NativeFavoriteSecrets.extract(base, response("[secret]ACCOUNT[account]ACCOUNT", "text/html"), lease, inputs) { 0L } }
        rejected { NativeFavoriteSecrets.extract(base, response("[secret]ACCOUNT[account]ACCOUNT", "text/plain", 500), lease, inputs) { 0L } }
        rejected { NativeFavoriteSecrets.extract(base, response("x".repeat(4097), "text/plain"), lease, inputs) { 0L } }
        val fields = SourcePolicyResponse(base.statuses, base.mediaType, base.maxBytes, 1, base.slots, base.identityAssertions)
        rejected { NativeFavoriteSecrets.extract(fields, response("[secret]ACCOUNT[account]ACCOUNT", "text/plain"), lease, inputs) { 0L } }
    }
    private fun rule(slot: SourcePolicyExtraction, media: String, account: SourcePolicyExtraction) = SourcePolicyResponse(listOf(200), media, 4096, 2,
        listOf(SourcePolicySlot("csrf", slot, 128, 1)), listOf(SourcePolicyIdentityAssertion(SourcePolicyBindingName.ACCOUNT_ID, account, 1024)))
    private fun response(raw: String, media: String, status: Int = 200) = SourceNetworkResponse(status, "https://source.example/preflight",
        mapOf("content-type" to "$media; charset=utf-8"), raw, null, DecodeMode.UTF8, NetworkCacheState.BYPASSED, "fixture-preflight")
    private fun rejected(block: () -> Unit) {
        try { block(); fail("Ambiguous preflight admitted") } catch (_: IllegalArgumentException) { } catch (_: IllegalStateException) { }
    }
}
