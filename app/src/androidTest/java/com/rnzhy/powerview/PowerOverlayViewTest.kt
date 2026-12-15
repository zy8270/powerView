package com.rnzhy.powerview

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PowerOverlayViewTest {
    @Test fun widthFollowsDisplayedDigitsForBothSources() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val widths = mutableListOf<List<Int>>()
            for (plug in listOf(false, true)) {
                val initial = OverlayReading("0.0", true, plug)
                val view = PowerOverlayView(instrumentation.targetContext, initial)
                val height = view.windowHeight
                val values = listOf("0.0", "9.9", "10.0", "11.1", "99.9", "100.0", "9999.9", "--.-", "1.0")
                val sizes = values.map { value ->
                    view.render(initial.copy(text = value, charging = plug || value != "9.9"))
                    assertEquals(height, view.windowHeight)
                    view.windowWidth
                }
                assertEquals(sizes[0], sizes[1])
                assertTrue(sizes[1] < sizes[2])
                assertEquals(sizes[2], sizes[3])
                assertEquals(sizes[2], sizes[4])
                assertTrue(sizes[4] < sizes[5])
                assertTrue(sizes[5] < sizes[6])
                assertEquals(sizes[0], sizes.last())
                widths.add(sizes)
            }
            assertEquals(widths[0], widths[1])
        }
    }

    @Test fun sameDigitChangesOnlyRedrawWithoutRelayout() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val initial = OverlayReading("0.0", true, false)
            val view = PowerOverlayView(instrumentation.targetContext, initial)
            val width = view.windowWidth
            val height = view.windowHeight
            view.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, width, height)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            for (value in listOf("9.9", "1.1", "8.8", "0.0", "0.0")) {
                view.render(initial.copy(text = value, charging = value != "9.9"))
                view.draw(canvas)
                assertFalse(view.isLayoutRequested)
                assertEquals(width, view.windowWidth)
                assertEquals(height, view.windowHeight)
            }
            bitmap.recycle()
        }
    }
}
