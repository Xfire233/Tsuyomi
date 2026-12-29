/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import org.tsuyomi.shared.backup.PortableReaderPreferences
import org.tsuyomi.shared.model.BookIdentity

data class RequestedReaderFlow(
    val flow: String,
    val overridden: Boolean,
)

class PortableReaderPreferencesRepository(private val dataStore: DataStore<Preferences>) {
    @Volatile
    private var latestValues: Preferences? = null
    private val data: Flow<Preferences> = dataStore.data
        .onEach { latestValues = it }
        .catch { error -> if (error is IOException) emit(androidx.datastore.preferences.core.emptyPreferences()) else throw error }
    val preferences: Flow<PortableReaderPreferences> = data.map(::preferencesFrom)

    fun latestValuesOrDefault(): PortableReaderPreferences =
        latestValues?.let(::preferencesFrom) ?: DEFAULT_PREFERENCES

    private fun preferencesFrom(values: Preferences): PortableReaderPreferences = PortableReaderPreferences(
        flow = values[FLOW] ?: DEFAULT_FLOW,
        fontScale = values[FONT_SCALE] ?: 1.0,
        lineHeight = values[LINE_HEIGHT] ?: 1.5,
        theme = values[THEME] ?: "paper",
        horizontalMargin = values[HORIZONTAL_MARGIN] ?: 24.0,
        paragraphSpacing = values[PARAGRAPH_SPACING] ?: 12.0,
        lockPortrait = values[LOCK_PORTRAIT] ?: false,
        progressVisible = values[PROGRESS_VISIBLE] ?: true,
        immersive = values[IMMERSIVE] ?: false,
        keepAwake = values[KEEP_AWAKE] ?: true,
        volumePaging = values[VOLUME_PAGING] ?: true,
        fontFamily = values[FONT_FAMILY] ?: DEFAULT_FONT_FAMILY,
        fontWeight = values[FONT_WEIGHT] ?: DEFAULT_FONT_WEIGHT,
        letterSpacing = values[LETTER_SPACING] ?: 0.0,
        firstLineIndent = values[FIRST_LINE_INDENT] ?: 0.0,
        verticalMargin = values[VERTICAL_MARGIN] ?: 24.0,
        textAlignment = values[TEXT_ALIGNMENT] ?: DEFAULT_TEXT_ALIGNMENT,
        foregroundColor = values[FOREGROUND_COLOR],
        backgroundColor = values[BACKGROUND_COLOR],
    )

    val lastAppliedImport: Flow<String?> = data.map { it[LAST_APPLIED_IMPORT] }
    suspend fun legacyImportOutcomeUnknown(): Boolean = dataStore.data.first()[IMPORT_LEGACY_UNKNOWN] == true

    fun requestedFlow(identity: BookIdentity, globalDefault: PortableReaderPreferences): Flow<RequestedReaderFlow> =
        data.map { values -> requestedFlowFrom(values, identity, globalDefault) }

    fun cachedRequestedFlow(identity: BookIdentity, globalDefault: PortableReaderPreferences): RequestedReaderFlow? =
        latestValues?.let { requestedFlowFrom(it, identity, globalDefault) }

    private fun requestedFlowFrom(
        values: Preferences,
        identity: BookIdentity,
        globalDefault: PortableReaderPreferences,
    ): RequestedReaderFlow {
        val default = values[FLOW]?.takeIf(::isRequestedFlow)
            ?: globalDefault.flow?.takeIf(::isRequestedFlow) ?: DEFAULT_FLOW
        val override = values[FLOW_OVERRIDES]
            .orEmpty()
            .asSequence()
            .mapNotNull(::decodeFlowOverride)
            .firstOrNull { (candidate, _) -> candidate == identity }
            ?.second
        return RequestedReaderFlow(override ?: default, override != null)
    }

    /** Local to this source-qualified book; never exported as a global Reader setting. */
    suspend fun forumReplies(identity: BookIdentity.Remote): Boolean? = data.first()[forumRepliesKey(identity)]

    suspend fun setForumReplies(identity: BookIdentity.Remote, enabled: Boolean?) {
        dataStore.edit { values ->
            val before = captureImportGuard(values)
            val key = forumRepliesKey(identity)
            if (enabled == null) values.remove(key) else values[key] = enabled
            requireImportAllowsChanges(before, values)
        }
    }

    suspend fun setFlowOverride(identity: BookIdentity, requested: String?) {
        requested?.let { require(isRequestedFlow(it)) { "Invalid reader flow override" } }
        dataStore.edit { values ->
            val before = captureImportGuard(values)
            val retained = values[FLOW_OVERRIDES]
                .orEmpty()
                .filterNot { encoded -> decodeFlowOverride(encoded)?.first == identity }
                .toMutableSet()
            requested?.let {
                retained += encodeFlowOverride(identity, it)
                values[FLOW] = it
            }
            if (retained.isEmpty()) values.remove(FLOW_OVERRIDES) else values[FLOW_OVERRIDES] = retained
            requireImportAllowsChanges(before, values)
        }
    }

    suspend fun update(preferences: PortableReaderPreferences) {
        dataStore.edit { values ->
            val before = captureImportGuard(values)
            applyReader(values, preferences, clearColorOverrides = true)
            requireImportAllowsChanges(before, values)
        }
    }

    suspend fun beginImport(
        sessionId: String,
        digest: String,
        preferences: PortableReaderPreferences?,
        forceManualEInk: Boolean,
        recovering: Boolean = false,
    ) {
        dataStore.edit { values ->
            val token = importToken(sessionId, digest)
            if (values[LAST_APPLIED_IMPORT] == token) return@edit
            check(values[IMPORT_OWNER] == null || values[IMPORT_OWNER] == token) { "Another preference import is active" }
            val patch = androidx.datastore.preferences.core.mutablePreferencesOf()
            preferences?.let { applyReader(patch, it, clearColorOverrides = false) }
            if (forceManualEInk) patch[DISPLAY_PREFERENCE] = "EINK"
            // A legacy digest cannot prove this session committed. Preserve journal and values.
            values[IMPORT_LEGACY_UNKNOWN] = patch.asMap().isNotEmpty() && recovering &&
                values[LAST_APPLIED_IMPORT_DIGEST] == digest && values[LAST_APPLIED_IMPORT] == null
            values[IMPORT_OWNER] = token
            values[IMPORT_KEYS] = patch.asMap().keys.mapTo(linkedSetOf()) { it.name }
        }
    }

    suspend fun abandonImport(sessionId: String, digest: String) {
        dataStore.edit { values ->
            if (values[IMPORT_OWNER] == importToken(sessionId, digest)) {
                values.remove(IMPORT_OWNER)
                values.remove(IMPORT_KEYS)
                values.remove(IMPORT_LEGACY_UNKNOWN)
            }
        }
    }

    /** Clears a reservation left before Room PREPARED was published, never a committed receipt. */
    suspend fun releaseOrphanedImport(activeSessionId: String?, digest: String?) {
        val active = activeSessionId?.let { importToken(it, checkNotNull(digest)) }
        val snapshot = dataStore.data.first()
        if (snapshot[IMPORT_OWNER] == active &&
            (active != null || (snapshot[IMPORT_KEYS] == null && snapshot[IMPORT_LEGACY_UNKNOWN] == null))
        ) return
        dataStore.edit { values ->
            if (values[IMPORT_OWNER] != active) {
                values.remove(IMPORT_OWNER)
                values.remove(IMPORT_KEYS)
                values.remove(IMPORT_LEGACY_UNKNOWN)
            }
        }
    }

    suspend fun applyImport(
        preferences: PortableReaderPreferences?,
        forceManualEInk: Boolean,
        sessionId: String,
        digest: String,
    ) {
        dataStore.edit { values ->
            val token = importToken(sessionId, digest)
            if (values[LAST_APPLIED_IMPORT] == token) return@edit
            check(values[IMPORT_OWNER] == null || values[IMPORT_OWNER] == token) { "Another preference import is active" }
            check(values[IMPORT_LEGACY_UNKNOWN] != true) { "Legacy preference import outcome is unknown" }
            preferences?.let { applyReader(values, it, clearColorOverrides = false) }
            if (forceManualEInk) values[DISPLAY_PREFERENCE] = "EINK"
            values[LAST_APPLIED_IMPORT] = token
            values.remove(LAST_APPLIED_IMPORT_DIGEST)
            values.remove(IMPORT_OWNER)
            values.remove(IMPORT_KEYS)
            values.remove(IMPORT_LEGACY_UNKNOWN)
        }
    }

    private fun importToken(sessionId: String, digest: String): String = "$sessionId\u0000$digest"

    private fun applyReader(
        values: androidx.datastore.preferences.core.MutablePreferences,
        preferences: PortableReaderPreferences,
        clearColorOverrides: Boolean,
    ) {
        preferences.flow?.let { require(isRequestedFlow(it)); values[FLOW] = it }
        preferences.fontScale?.let { require(it.isFinite() && it in 0.5..3.0); values[FONT_SCALE] = it }
        preferences.lineHeight?.let { require(it.isFinite() && it in 0.8..3.0); values[LINE_HEIGHT] = it }
        preferences.theme?.let { require(it in THEMES); values[THEME] = it }
        preferences.horizontalMargin?.let { require(it.isFinite() && it in 12.0..40.0); values[HORIZONTAL_MARGIN] = it }
        preferences.paragraphSpacing?.let { require(it.isFinite() && it in 0.0..32.0); values[PARAGRAPH_SPACING] = it }
        preferences.lockPortrait?.let { values[LOCK_PORTRAIT] = it }
        preferences.progressVisible?.let { values[PROGRESS_VISIBLE] = it }
        preferences.immersive?.let { values[IMMERSIVE] = it }
        preferences.keepAwake?.let { values[KEEP_AWAKE] = it }
        preferences.volumePaging?.let { values[VOLUME_PAGING] = it }
        preferences.fontFamily?.let { require(it in FONT_FAMILIES); values[FONT_FAMILY] = it }
        preferences.fontWeight?.let { require(it in FONT_WEIGHTS); values[FONT_WEIGHT] = it }
        preferences.letterSpacing?.let { require(it.isFinite() && it in -0.05..0.20); values[LETTER_SPACING] = it }
        preferences.firstLineIndent?.let { require(it.isFinite() && it in 0.0..4.0); values[FIRST_LINE_INDENT] = it }
        preferences.verticalMargin?.let { require(it.isFinite() && it in 0.0..64.0); values[VERTICAL_MARGIN] = it }
        preferences.textAlignment?.let { require(it in TEXT_ALIGNMENTS); values[TEXT_ALIGNMENT] = it }
        val foreground = preferences.foregroundColor
        if (foreground != null) {
            require(HEX_COLOR.matches(foreground))
            values[FOREGROUND_COLOR] = foreground
        } else if (clearColorOverrides) {
            values.remove(FOREGROUND_COLOR)
        }
        val background = preferences.backgroundColor
        if (background != null) {
            require(HEX_COLOR.matches(background))
            values[BACKGROUND_COLOR] = background
        } else if (clearColorOverrides) {
            values.remove(BACKGROUND_COLOR)
        }
    }


    private companion object {
        val FLOW = stringPreferencesKey("reader_flow")
        val FONT_SCALE = doublePreferencesKey("reader_font_scale")
        val LINE_HEIGHT = doublePreferencesKey("reader_line_height")
        val THEME = stringPreferencesKey("reader_theme")
        val HORIZONTAL_MARGIN = doublePreferencesKey("reader_horizontal_margin")
        val PARAGRAPH_SPACING = doublePreferencesKey("reader_paragraph_spacing")
        val LOCK_PORTRAIT = booleanPreferencesKey("reader_lock_portrait")
        val PROGRESS_VISIBLE = booleanPreferencesKey("reader_progress_visible")
        val IMMERSIVE = booleanPreferencesKey("reader_immersive")
        val KEEP_AWAKE = booleanPreferencesKey("reader_keep_awake")
        val VOLUME_PAGING = booleanPreferencesKey("reader_volume_paging")
        val FONT_FAMILY = stringPreferencesKey("reader_font_family")
        val FONT_WEIGHT = intPreferencesKey("reader_font_weight")
        val LETTER_SPACING = doublePreferencesKey("reader_letter_spacing")
        val FIRST_LINE_INDENT = doublePreferencesKey("reader_first_line_indent")
        val VERTICAL_MARGIN = doublePreferencesKey("reader_vertical_margin")
        val TEXT_ALIGNMENT = stringPreferencesKey("reader_text_alignment")
        val FOREGROUND_COLOR = stringPreferencesKey("reader_foreground_color")
        val BACKGROUND_COLOR = stringPreferencesKey("reader_background_color")
        val FLOW_OVERRIDES = stringSetPreferencesKey("reader_flow_overrides_v1")
        fun forumRepliesKey(identity: BookIdentity.Remote) = booleanPreferencesKey("reader_forum_replies:${identity.storageKey}")
        val DISPLAY_PREFERENCE = stringPreferencesKey("display_preference")
        val LAST_APPLIED_IMPORT_DIGEST = stringPreferencesKey("last_applied_import_digest")
        val LAST_APPLIED_IMPORT = stringPreferencesKey("last_applied_import_session_digest")
        val IMPORT_OWNER = stringPreferencesKey("pending_import_session_digest")
        val IMPORT_LEGACY_UNKNOWN = booleanPreferencesKey("pending_import_legacy_outcome_unknown")
        val THEMES = setOf("paper", "sepia", "warmGray", "inkGreen", "mistBlue", "blushPaper", "warmNight", "midnightBlue", "nightInk", "black", "custom")
        val FONT_FAMILIES = setOf("system", "sans", "serif", "monospace")
        val TEXT_ALIGNMENTS = setOf("start", "justify", "center", "end")
        val FONT_WEIGHTS = setOf(400, 500)
        val REQUESTED_FLOWS = setOf("scroll", "paged", "dual")
        val HEX_COLOR = Regex("^#[0-9A-F]{6}$")
        const val DEFAULT_FLOW = "scroll"
        const val DEFAULT_FONT_FAMILY = "system"
        const val DEFAULT_FONT_WEIGHT = 400
        const val DEFAULT_TEXT_ALIGNMENT = "start"
        private val DEFAULT_PREFERENCES = PortableReaderPreferences(
            flow = DEFAULT_FLOW,
            fontScale = 1.0,
            lineHeight = 1.5,
            theme = "paper",
        )

        fun isRequestedFlow(value: String): Boolean = value in REQUESTED_FLOWS

        fun encodeFlowOverride(identity: BookIdentity, flow: String): String {
            val tuple = when (identity) {
                is BookIdentity.Remote -> "${identity.sourceId}\u0000${identity.remoteBookId}"
                is BookIdentity.Local -> "\u0000${identity.publicationId}"
            }
            return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(tuple.toByteArray(StandardCharsets.UTF_8)) + "|$flow"
        }

        fun decodeFlowOverride(value: String): Pair<BookIdentity, String>? = runCatching {
            val separator = value.lastIndexOf('|')
            require(separator > 0)
            val identity = Base64.getUrlDecoder().decode(value.substring(0, separator))
                .toString(StandardCharsets.UTF_8)
                .split('\u0000', limit = 2)
            require(identity.size == 2 && isRequestedFlow(value.substring(separator + 1)))
            val book = if (identity[0].isEmpty()) BookIdentity.Local(identity[1])
                else BookIdentity.Remote(identity[0], identity[1])
            book to value.substring(separator + 1)
        }.getOrNull()
    }
}

class ImportPreferenceIsolationException : IllegalStateException("Settings are being restored by a pending import")

private val IMPORT_KEYS = stringSetPreferencesKey("pending_import_preference_keys")

internal fun captureImportGuard(values: androidx.datastore.preferences.core.MutablePreferences): Preferences? =
    if (values[IMPORT_KEYS].isNullOrEmpty()) null else values.toPreferences()

/** Called inside the same DataStore transaction as an ordinary settings mutation. */
internal fun requireImportAllowsChanges(before: Preferences?, after: Preferences) {
    if (before == null) return
    val protected = before[IMPORT_KEYS].orEmpty()
    if (protected.isEmpty()) return
    val old = before.asMap().mapKeys { it.key.name }
    val updated = after.asMap().mapKeys { it.key.name }
    if (protected.any { old[it] != updated[it] }) throw ImportPreferenceIsolationException()
}
