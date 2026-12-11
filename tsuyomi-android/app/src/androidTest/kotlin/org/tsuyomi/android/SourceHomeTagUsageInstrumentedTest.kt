/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.source.extensionmanager.SourceHomeFilterV2
import org.tsuyomi.source.extensionmanager.SourceHomeOptionV2
import org.tsuyomi.source.extensionmanager.SourceTagReferenceV1

@RunWith(AndroidJUnit4::class)
class SourceHomeTagUsageInstrumentedTest {
    @Test
    fun explicit_usage_ranks_advertised_tags_with_stable_ties_and_restores_per_source() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = context.getSharedPreferences("tag-usage-test-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val source = "org.tsuyomi.test.first"
        val sibling = "org.tsuyomi.test.second"
        val tags = listOf(SourceTagReferenceV1("opaque-a", "甲"), SourceTagReferenceV1("opaque-b", "乙"), SourceTagReferenceV1("opaque-c", "丙"))
        val filter = SourceHomeFilterV2("tag", "标签", listOf(SourceHomeOptionV2("all", "全部")) +
            tags.map { SourceHomeOptionV2(it.id, it.name) }, "all")
        val savedSelection = "{\"tag\":\"opaque-c\",\"sort\":\"rating\"}"
        try {
            assertTrue(preferences.edit().putString(source, savedSelection).commit())
            val usage = SourceHomeTagUsage(preferences)
            val untouched = preferences.all
            repeat(3) {
                assertEquals(filter.options, usage.orderedOptions(source, filter))
                assertEquals(tags, usage.orderedReferences(source, tags))
            }
            usage.recordSelection(source, "")
            usage.recordSelection(source, "  ")
            usage.recordSelection(source, "all")
            assertEquals(untouched, preferences.all)
            assertEquals(0L, usage.revision)

            usage.recordSelection(source, "乙")
            usage.recordSelection(source, "丙")
            assertEquals(listOf("all", "opaque-b", "opaque-c", "opaque-a"), usage.orderedOptions(source, filter).map { it.value })
            assertEquals(listOf("opaque-b", "opaque-c", "opaque-a"), usage.orderedReferences(source, tags).map { it.id })
            usage.recordSelection(source, "丙")
            assertEquals(listOf("all", "opaque-c", "opaque-b", "opaque-a"), usage.orderedOptions(source, filter).map { it.value })
            usage.recordSelection(sibling, "甲")
            usage.recordSelection(sibling, "甲")
            assertTrue(preferences.edit().commit()) // Drain queued apply writes before recreating the owner.

            val restored = SourceHomeTagUsage(preferences)
            assertEquals(listOf("opaque-c", "opaque-b", "opaque-a"), restored.orderedReferences(source, tags).map { it.id })
            assertEquals(tags, restored.orderedReferences(sibling, tags))
            assertEquals(filter.options, restored.orderedOptions("org.tsuyomi.test.unused", filter))
            assertEquals(savedSelection, preferences.getString(source, null))
            assertEquals(listOf("all", "opaque-a", "opaque-b", "opaque-c"), filter.options.map { it.value })
            for (id in listOf("type", "sort")) {
                val other = filter.copy(id = id)
                assertSame(other.options, restored.orderedOptions(source, other))
            }
            val beforePresentation = preferences.all
            repeat(3) { restored.orderedOptions(source, filter); restored.orderedReferences(source, tags) }
            assertEquals(beforePresentation, preferences.all)
            assertEquals(0L, restored.revision)
        } finally {
            preferences.edit().clear().commit()
        }
    }
}
