/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.shared.sourcecontract

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ForumReaderContractsTest {
    @Test
    fun singleEntryCatalogueBudgetIsValidButZeroIsNot() {
        assertEquals(1, ForumReaderLimits(candidateStarts = 1).candidateStarts)
        assertEquals(256, ForumReaderLimits(candidateStarts = 256).candidateStarts)
        assertThrows(IllegalArgumentException::class.java) { ForumReaderLimits(candidateStarts = 0) }
        assertThrows(IllegalArgumentException::class.java) { ForumReaderLimits(candidateStarts = 257) }
    }
}
