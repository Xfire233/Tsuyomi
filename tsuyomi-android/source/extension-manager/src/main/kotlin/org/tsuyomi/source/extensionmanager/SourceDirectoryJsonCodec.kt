/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull

private const val UNAVAILABLE_CHAPTER_RANGES = "unavailableChapterRanges"

/** Preserve valid observations without letting a bad optional member reject usable chapters. */
fun JsonObject.decodeUnavailableChapterRanges(): List<IntRange> =
    (this[UNAVAILABLE_CHAPTER_RANGES] as? JsonArray)?.mapNotNull { element ->
        val bounds = element as? JsonObject ?: return@mapNotNull null
        val start = (bounds["start"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        val end = (bounds["end"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        if (start != null && end != null && start > 0 && end >= start) start..end else null
    }.orEmpty()

fun JsonObjectBuilder.putUnavailableChapterRanges(ranges: List<IntRange>) {
    if (ranges.isEmpty()) return
    put(UNAVAILABLE_CHAPTER_RANGES, buildJsonArray {
        for (range in ranges) {
            add(buildJsonObject {
                put("start", JsonPrimitive(range.first))
                put("end", JsonPrimitive(range.last))
            })
        }
    })
}
