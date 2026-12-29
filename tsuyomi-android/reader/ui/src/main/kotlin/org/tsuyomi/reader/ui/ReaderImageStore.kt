/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.reader.ui

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.IntSize
import org.tsuyomi.core.media.api.CoverUiState

@Stable
class ReaderImageStore {
    private val slots = HashMap<String, MutableState<CoverUiState?>>()
    private val activeIds = HashSet<String>()

    /** Decoded pixel sizes; changes only when a block's decoded size changes. Survives hide. */
    var sizes: Map<String, IntSize> by mutableStateOf(emptyMap())
        private set

    operator fun get(blockId: String): CoverUiState? = slot(blockId).value

    private fun slot(id: String): MutableState<CoverUiState?> =
        slots.getOrPut(id) { mutableStateOf(null, referentialEqualityPolicy()) }

    fun put(blockId: String, state: CoverUiState) {
        val s = slot(blockId)
        if (s.value !== state) s.value = state
        activeIds.add(blockId)
        val size = readySize(state) ?: return
        if (sizes[blockId] != size) sizes = sizes + (blockId to size)
    }

    fun remove(blockId: String) {
        if (activeIds.remove(blockId)) slots[blockId]?.value = null
    }

    fun replaceAll(states: Map<String, CoverUiState>) {
        val iterator = activeIds.iterator()
        while (iterator.hasNext()) {
            val id = iterator.next()
            if (id !in states) {
                slots[id]?.value = null
                iterator.remove()
            }
        }
        var learned: MutableMap<String, IntSize>? = null
        for ((id, state) in states) {
            val s = slot(id)
            if (s.value !== state) s.value = state
            activeIds.add(id)
            val size = readySize(state) ?: continue
            if (sizes[id] != size) (learned ?: sizes.toMutableMap().also { learned = it })[id] = size
        }
        learned?.let { sizes = it }
    }

    fun clear() {
        slots.values.forEach { it.value = null }
        slots.clear()
        activeIds.clear()
        sizes = emptyMap()
    }

    private fun readySize(state: CoverUiState): IntSize? {
        val bitmap = (state as? CoverUiState.Ready)?.bitmap
            ?: (state as? CoverUiState.StaleReady)?.bitmap
            ?: return null
        return IntSize(bitmap.width, bitmap.height)
    }
}
