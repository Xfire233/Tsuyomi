/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewTreeObserver
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.Composable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.navigation.NavHostController
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.tsuyomi.core.ui.components.TsuyomiTopBar

@Composable
internal fun MirrorDetailBar() {
    val dispatcher = requireNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
    TsuyomiTopBar(routeTitle(Routes.Detail), onNavigateUp = dispatcher::onBackPressed)
}

private fun SemanticsNode.findBook(tag: String): SemanticsNode? {
    if (config.getOrNull(SemanticsProperties.TestTag) == tag) return this
    return children.firstNotNullOfOrNull { it.findBook(tag) }
}

/** A synchronized performClick would miss a retiring destination intercepting the first touch. */
internal fun checkMirrorReturn(
    rule: ComposeTestRule,
    nav: NavHostController,
    firstTag: String,
    bookTag: String,
    bookIndex: Int,
    label: String,
    verifyOpenedBook: () -> Unit,
) {
    val inst = InstrumentationRegistry.getInstrumentation()
    val caller = rule.runOnIdle { requireNotNull(nav.currentBackStackEntry) }
    val window = rule.runOnIdle {
        ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).single().window
    }
    val surface = rule.onNodeWithTag("library-book-surface")
    val book = rule.onNodeWithTag(bookTag)
    fun scroll(dy: Float) = surface.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, dy) }
    rule.onNodeWithTag(firstTag).assertIsDisplayed()
    surface.performScrollToIndex(bookIndex + 1) // Full-span header precedes the books.
    scroll(-143f)
    rule.onNodeWithTag(firstTag).assertIsNotDisplayed()
    val original = book.assertIsDisplayed().fetchSemanticsNode()
    val root = requireNotNull(original.root)
    val top = original.positionInRoot.y
    val point = original.positionOnScreen + (original.boundsInRoot.center - original.positionInRoot)
    val left = original.positionInRoot.x
    fun backToFirstFrame() {
        book.performTouchInput { click() }
        verifyOpenedBook()
        val first = AtomicReference<Offset>()
        val observer = window.decorView.viewTreeObserver
        val draw = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (nav.currentBackStackEntry !== caller) return true
                val tree = root.semanticsOwner.unmergedRootSemanticsNode
                val list = tree.findBook("library-book-surface")
                // Back can update the stack while the outgoing Detail is still the sole composition.
                // Never wait for a matching card: a blank frame or wrong row must fail immediately.
                val detailVisible = tree.findBook("detail-identity-module") != null
                if (list == null && detailVisible) return true
                val position = list?.findBook(bookTag)?.takeUnless { detailVisible || it.boundsInWindow.isEmpty }?.positionInRoot
                    ?: Offset.Unspecified
                observer.removeOnPreDrawListener(this)
                observer.registerFrameCommitCallback { first.set(position) }
                return true
            }
        }
        inst.runOnMainSync { observer.addOnPreDrawListener(draw) }
        try {
            inst.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            rule.waitUntil(5_000) { first.get() != null }
            val position = first.get()
            assertTrue("$label missing on first return frame", position != Offset.Unspecified)
            assertEquals("$label first column", left, position.x, 1f)
            assertEquals("$label first row", top, position.y, 1f)
        } finally {
            inst.runOnMainSync { observer.removeOnPreDrawListener(draw) }
        }
    }

    fun touch(drag: Boolean, start: Float = top): Float {
        var middle = start
        val down = SystemClock.uptimeMillis()
        fun send(kind: Int, distance: Float) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), kind, point.x, point.y + distance, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { inst.sendPointerSync(event) } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN, 0f)
        if (drag) {
            for (step in 1..6) {
                SystemClock.sleep(16)
                send(MotionEvent.ACTION_MOVE, step * 24f)
                if (step == 4) {
                    rule.mainClock.advanceTimeByFrame()
                    inst.runOnMainSync {
                        middle = requireNotNull(root.semanticsOwner.unmergedRootSemanticsNode.findBook(bookTag)).positionInRoot.y
                    }
                }
            }
            rule.mainClock.advanceTimeByFrame()
            SystemClock.sleep(56)
            send(MotionEvent.ACTION_MOVE, 144f)
        }
        send(MotionEvent.ACTION_UP, if (drag) 144f else 0f)
        if (!drag) return start
        val after = book.fetchSemanticsNode().positionInRoot.y
        assertTrue("$label drag lost or restored: $start -> $middle -> $after", middle > start + 10 && after > middle)
        return after
    }

    backToFirstFrame()
    touch(drag = false)
    verifyOpenedBook()
    assertTrue("$label single push", rule.runOnIdle { nav.previousBackStackEntry === caller })
    rule.onNodeWithContentDescription("返回").performTouchInput { click() }
    assertEquals(top, book.fetchSemanticsNode().positionInRoot.y, 1f)
    backToFirstFrame()
    val after = touch(drag = true)
    touch(drag = true, start = after)
    assertTrue(rule.runOnIdle { nav.currentBackStackEntry === caller })
    surface.performScrollToIndex(0)
    rule.waitForIdle()
}
