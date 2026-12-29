/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.tsuyomi.android

import org.junit.Assert.assertEquals
import org.junit.Test
import org.tsuyomi.shared.sourcecontract.RemoteTarget

class RemoteMirrorMembershipTest {
    @Test
    fun menuProposesOnlyOneUnambiguousLabelRegardlessOfOrder() {
        val ordinary = listOf(RemoteTarget("a", "其他分组"), RemoteTarget("b", "主书架"), RemoteTarget("c", "非默认"))
        assertEquals(null, proposedWebsiteTarget(ordinary))
        val named = RemoteTarget("d", "默认书架")
        assertEquals(named, proposedWebsiteTarget(ordinary + named))
        assertEquals(null, proposedWebsiteTarget(ordinary + named + RemoteTarget("another", "默认")))
    }

}
