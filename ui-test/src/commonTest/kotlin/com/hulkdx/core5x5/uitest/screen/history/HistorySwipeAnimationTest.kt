@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.hulkdx.core5x5.uitest.screen.history

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import com.hulkdx.core5x5.uitest.AppUiTest
import com.hulkdx.core5x5.uitest.runAppUiTest
import com.hulkdx.core5x5.uitest.screen.workout.launchWorkoutScreen
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HistorySwipeAnimationTest {
    @Test
    fun grabbingASettlingCardImmediatelyTracksSmallReverseMovement() = runAppUiTest {
        prepareHistoryRow()
        val row = ui.onNodeWithTag("history-workout:1")
        val closedLeft = row.fetchSemanticsNode().positionInRoot.x
        var touching = false
        ui.mainClock.autoAdvance = false
        try {
            row.performTouchInput {
                down(center)
                moveBy(Offset(-width * 0.18f, 0f), delayMillis = 200)
                up()
            }
            ui.mainClock.advanceTimeByFrame()
            val settlingLeft = row.fetchSemanticsNode().positionInRoot.x
            assertTrue(settlingLeft < closedLeft, "The first swipe must move the card")

            // Two pixels is deliberately below touch slop. An active animation must be
            // interrupted by contact, rather than continuing underneath a second gesture.
            row.performTouchInput { down(center) }
            touching = true
            ui.mainClock.advanceTimeByFrame()
            val grabbedLeft = row.fetchSemanticsNode().positionInRoot.x
            row.performTouchInput { moveBy(Offset(2f, 0f), delayMillis = 16) }
            ui.mainClock.advanceTimeByFrame()
            val movedLeft = row.fetchSemanticsNode().positionInRoot.x
            assertEquals(2f, movedLeft - grabbedLeft, absoluteTolerance = 1f)
            row.performTouchInput { up() }
            touching = false
        } finally {
            if (touching) row.performTouchInput { cancel() }
            ui.mainClock.autoAdvance = true
        }
        ui.waitForIdle()
    }

    @Test
    fun releaseBelowHalfTheActionWidthReturnsClosedWithoutDeleting() = runAppUiTest {
        prepareHistoryRow()
        val row = ui.onNodeWithTag("history-workout:1")
        val closedLeft = row.fetchSemanticsNode().positionInRoot.x
        // A fast, short drag must still use the distance threshold, not fling open.
        row.performTouchInput {
            down(center)
            moveBy(Offset(-width * 0.08f, 0f), delayMillis = 32)
            up()
        }
        ui.waitForIdle()
        assertEquals(closedLeft, row.fetchSemanticsNode().positionInRoot.x, absoluteTolerance = 1f)
        HistoryScreenRobot(this).verify { deleteRevealState(1, revealed = false) }
    }

    private fun AppUiTest.prepareHistoryRow() {
        launchWorkoutScreen(this) {
            pressFinish()
            returnToToday()
        }
        launchHistoryScreen(this) {}
        scrollToNode("history-list", hasTestTag("history-workout:1"))
    }
}
