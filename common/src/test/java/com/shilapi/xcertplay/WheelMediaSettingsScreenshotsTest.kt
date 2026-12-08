package com.shilapi.xcertplay

import android.app.AlertDialog
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.shilapi.xcertplay.host.R
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog

/** Compact/full and RTL screenshots of the optional media-key setting at 1.5x text size. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WheelMediaSettingsScreenshotsTest {
    @Test fun detectionOnlySavesOnConfirmationAndIgnoresRepeats() {
        val activity = Robolectric.buildActivity(DiPlayActivity::class.java).get()
        activity.setTheme(android.R.style.Theme_Material_NoActionBar)
        val role = WheelZoomSettings.Role.MEDIA_NEXT
        val code = KeyEvent.KEYCODE_F9
        DiPlayActivity::class.java.getDeclaredMethod("showTrackKeyDetection", WheelZoomSettings.Role::class.java)
            .apply { isAccessible = true }.invoke(activity, role)
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        val bind = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        fun press(action: Int, repeat: Int = 0) {
            assertTrue(dialog.dispatchKeyEvent(KeyEvent(0, 0, action, code, repeat)))
        }
        try {
            press(KeyEvent.ACTION_DOWN)
            press(KeyEvent.ACTION_DOWN, repeat = 1)
            press(KeyEvent.ACTION_UP)
            press(KeyEvent.ACTION_DOWN)
            press(KeyEvent.ACTION_UP)
            assertFalse(bind.isEnabled)
            press(KeyEvent.ACTION_DOWN)
            press(KeyEvent.ACTION_UP)
            assertTrue(bind.isEnabled)
            assertNull(WheelZoomSettings.key(activity, role))
            bind.performClick()
            assertEquals(code, WheelZoomSettings.key(activity, role)?.code)
        } finally {
            dialog.dismiss()
            activity.finish()
        }
    }

    @Test fun mediaKeyControlsRenderAtLargeFontsInThreeLayouts() {
        val activity = Robolectric.buildActivity(DiPlayActivity::class.java).get()
        activity.setTheme(android.R.style.Theme_Material_NoActionBar)
        WheelZoomSettings.assignTrackKey(activity, WheelZoomSettings.Role.MEDIA_NEXT, WheelKey(62, 57, "test"))
        try {
            for ((filename, widthDp, language) in listOf(
                Triple("compact-ja", 320, "ja-JP"),
                Triple("full-en", 960, "en-US"),
                Triple("compact-ar-rtl", 320, "ar-SA"),
            )) {
                val locale = Locale.forLanguageTag(language)
                val config = Configuration(activity.resources.configuration).apply {
                    fontScale = 1.5f
                    densityDpi = 320
                    setLocale(locale)
                    setLayoutDirection(locale)
                }
                @Suppress("DEPRECATION")
                activity.resources.updateConfiguration(config, activity.resources.displayMetrics)
                val row = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                DiPlayActivity::class.java.getDeclaredMethod("wheelKeysSettings", LinearLayout::class.java)
                    .apply { isAccessible = true }.invoke(activity, row)
                DiPlayActivity::class.java.getDeclaredMethod(
                    "normalizeSpacing", LinearLayout::class.java, Boolean::class.javaPrimitiveType,
                ).apply { isAccessible = true }.invoke(activity, row, true)
                assertTrue(allViews(row).filterIsInstance<TextView>().any {
                    it.text.toString() == activity.getString(R.string.wheel_media_play_pause)
                })
                val labels = allViews(row).filterIsInstance<TextView>().toList()
                val previousTitle = activity.getString(R.string.wheel_track_key_previous)
                val defaultKey = activity.getString(R.string.settings_music_track_key_default)
                val previous = labels.first { it.text.toString() == "$previousTitle · $defaultKey" }
                val next = labels.first {
                    it.text.toString() == activity.getString(R.string.wheel_track_key_next) + " · 62/57"
                }
                val heading = labels.first {
                    it.text.toString() == activity.getString(R.string.settings_music_track_switching)
                }
                assertTrue(labels.indexOf(heading) < labels.indexOf(previous) && labels.indexOf(previous) < labels.indexOf(next))
                assertFalse(labels.any { it.text.toString() == activity.getString(R.string.wheel_keys_open_settings) })
                val width = (widthDp * activity.resources.displayMetrics.density).toInt()
                row.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                row.layout(0, 0, width, row.measuredHeight)
                for (control in listOf(previous, next)) {
                    assertTrue(control.layout.height + control.totalPaddingTop + control.totalPaddingBottom <=
                        control.height)
                }
                val bitmap = Bitmap.createBitmap(width, row.measuredHeight, Bitmap.Config.ARGB_8888)
                try {
                    row.draw(Canvas(bitmap))
                    val directory = File("build/reports/wheel-media-ui").apply { mkdirs() }
                    FileOutputStream(File(directory, "$filename.png")).use { output ->
                        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                    }
                } finally {
                    bitmap.recycle()
                }
            }
        } finally {
            activity.finish()
        }
    }

    private fun allViews(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(allViews(view.getChildAt(i)))
    }
}
