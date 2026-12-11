/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.tsuyomi.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppNavigationTest {
    @Test
    fun nestedRoutesMapToTheirStableRoot() {
        mapOf(
            Routes.NewCollection to Routes.Library,
            Routes.CollectionBookPicker to Routes.Library,
            Routes.CollectionRule to Routes.Library,
            Routes.LibrarySearch to Routes.Library,
            Routes.LibraryMirror to Routes.Library,
            Routes.LibraryMirrorFolder to Routes.Library,
            Routes.Reader to Routes.Browse,
            Routes.Transfer to Routes.More,
            Routes.Library to Routes.Library,
        ).forEach { (route, expectedRoot) ->
            assertEquals(route, expectedRoot, rootRouteFor(route))
        }
    }

    @Test
    fun sourceOwnershipIncludesBrowseAndEveryNestedSourceRoute() {
        listOf(
            Routes.Browse,
            Routes.SourceHome,
            Routes.Search,
            Routes.Detail,
            Routes.Reader,
            Routes.Verification,
        ).forEach { route -> assertTrue(route, routeOwnsSourceFlow(route)) }
        listOf(
            Routes.Library,
            Routes.LibrarySearch,
            Routes.LibraryMirror,
            Routes.LibraryMirrorFolder,
            Routes.Transfer,
        ).forEach { route ->
            assertFalse(route, routeOwnsSourceFlow(route))
        }
    }

    @Test
    fun restorationTargetsRemainSemanticAndRouteSpecific() {
        mapOf(
            Routes.Detail to SourceRestorationTarget.DETAIL,
            Routes.Reader to SourceRestorationTarget.READER,
            Routes.LibraryMirror to SourceRestorationTarget.SESSION,
            Routes.LibraryMirrorFolder to SourceRestorationTarget.SESSION,
        ).forEach { (route, expectedTarget) ->
            assertEquals(route, expectedTarget, restorationTargetForRoute(route))
        }
        listOf(Routes.Search, Routes.Browse, Routes.Library, Routes.LibrarySearch).forEach { route ->
            assertNull(route, restorationTargetForRoute(route))
        }
    }
}
