package com.hulkdx.core5x5.performance

import android.os.Build
import androidx.benchmark.macro.BaselineProfileMode
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt
import java.util.regex.Pattern

@RunWith(AndroidJUnit4::class)
class HistorySwipeBenchmark {
    @get:Rule
    val benchmark = MacrobenchmarkRule()

    @Test
    fun revealDelete() {
        var rowTag = ""
        var closedRight = 0
        val density = InstrumentationRegistry.getInstrumentation().context.resources.displayMetrics.density
        benchmark.measureRepeated(
            packageName = PACKAGE,
            metrics = listOf(FrameTimingMetric()),
            compilationMode = CompilationMode.Partial(
                baselineProfileMode = BaselineProfileMode.Disable,
                warmupIterations = 3,
            ),
            iterations = 10,
            setupBlock = {
                if (Build.VERSION.SDK_INT >= 33) {
                    device.executeShellCommand("pm grant $PACKAGE android.permission.POST_NOTIFICATIONS")
                }
                startActivityAndWait()
                // A fresh install can show the precise-timing explanation after notification access.
                device.wait(Until.findObject(By.text("Not now")), 2_000)?.click()
                val row = prepareHistory(device)
                rowTag = checkNotNull(row.resourceName)
                val delete = deleteSelector(rowTag)
                if (device.findObject(delete)?.isEnabled == true) {
                    row.click()
                    Thread.sleep(SETTLE_MS)
                }
                assertTrue("Delete must be closed before measurement", device.findObject(delete)?.isEnabled != true)
                closedRight = required(device, By.res(rowTag)).visibleBounds.right
            },
            measureBlock = {
                val row = required(device, By.res(rowTag))
                val bounds = row.visibleBounds
                val travel = (70 * density).roundToInt()
                // Shorter than the 88 dp action width: leave the spring some work after release.
                assertTrue(bounds.width() / 2 > travel)
                assertTrue(device.swipe(bounds.centerX(), bounds.centerY(), bounds.centerX() - travel, bounds.centerY(), 20))
                Thread.sleep(SETTLE_MS)
                val delete = required(device, deleteSelector(rowTag))
                assertTrue("Swipe did not reveal Delete", delete.isEnabled)
                val openedRight = required(device, By.res(rowTag)).visibleBounds.right
                assertTrue("Card did not settle open", closedRight - openedRight >= (80 * density).roundToInt())
            },
        )
    }

    private fun prepareHistory(device: UiDevice): UiObject2 {
        required(device, By.res("tab:HISTORY")).click()
        required(device, By.res("history-list"))
        val row = By.res(Pattern.compile("history-workout:[0-9]+"))
        val empty = By.text("No completed workouts yet. Finish a workout to see it here.")
        // The benchmark app has its own sandbox. Seed one saved workout through the real UI.
        if (device.wait(Until.hasObject(empty), 2_000)) {
            required(device, By.res("tab:TODAY")).click()
            val resume = device.wait(Until.findObject(By.res("resume-workout")), 1_000)
            (resume ?: required(device, By.res("start-workout"))).click()
            scrollTo(device, By.res("finish-workout")).click()
            scrollTo(device, By.res("back-to-today")).click()
            required(device, By.res("tab:HISTORY")).click()
            required(device, By.res("history-list"))
        }
        return scrollTo(device, row)
    }

    private fun scrollTo(device: UiDevice, selector: BySelector): UiObject2 {
        repeat(8) {
            device.wait(Until.findObject(selector), 1_000)?.let { node ->
                if (node.visibleBounds.height() >= 48 * InstrumentationRegistry.getInstrumentation().context.resources.displayMetrics.density) {
                    return node
                }
            }
            device.swipe(device.displayWidth / 2, device.displayHeight * 3 / 4,
                device.displayWidth / 2, device.displayHeight / 3, 30)
            device.waitForIdle()
        }
        return required(device, selector)
    }

    private fun required(device: UiDevice, selector: BySelector): UiObject2 =
        checkNotNull(device.wait(Until.findObject(selector), 10_000)) { "Missing element: $selector" }

    private fun deleteSelector(rowTag: String): BySelector =
        By.res(rowTag.replace("history-workout:", "history-swipe-delete:"))

    private companion object {
        const val PACKAGE = "com.hulkdx.core5x5.performance"
        const val SETTLE_MS = 750L
    }
}
