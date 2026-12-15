package com.rnzhy.powerview

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PowerOverlayViewTest {
    @Test fun numberChangesOnlyRedrawWithoutRelayout() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            for (plug in listOf(false, true)) {
                val initial = OverlayReading("--.-", true, plug)
                val view = PowerOverlayView(instrumentation.targetContext, initial)
                val width = view.windowWidth
                val height = view.windowHeight
                val right = 1080
                view.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
                )
                view.layout(right - width, 0, right, height)
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                for (value in listOf("9.9", "10.0", "100.0", "--.-", "9999.9", "0.0", "0.0")) {
                    view.render(initial.copy(text = value, charging = plug || value != "9.9"))
                    view.draw(canvas)
                    assertFalse(view.isLayoutRequested)
                    assertEquals(width, view.windowWidth)
                    assertEquals(height, view.windowHeight)
                    assertEquals(right, view.right)
                    assertEquals(right - width, view.left)
                }
                bitmap.recycle()
            }
        }
    }
}
