package com.shilapi.xcertplay

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.shilapi.xcertplay.host.R
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.util.ReflectionHelpers

/** Compact and expanded previews of the wired backend setting at large text size. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WiredBackendSettingsScreenshotsTest {
    @Test fun settingCardFitsCompactAndExpandedLayoutsAtLargeFont() {
        val activity = Robolectric.buildActivity(DiPlayActivity::class.java).get()
        try {
            activity.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE).edit()
                .putString("wired_backend_success_version", "obsolete")
                .putString("wired_backend_success_abi", "arm64-v8a").commit()
            for ((name, widthDp, language) in listOf(
                Triple("compact-ja", 320, "ja-JP"),
                Triple("compact-zh", 320, "zh-CN"),
                Triple("full-ru", 960, "ru-RU"),
                Triple("compact-zh-hdpi", 320, "zh-CN"),
                Triple("full-en", 960, "en-US"),
                Triple("compact-ar-rtl", 320, "ar-SA"),
            )) {
                val locale = Locale.forLanguageTag(language)
                val config = Configuration(activity.resources.configuration).apply {
                    fontScale = 1.5f
                    densityDpi = if (name.endsWith("hdpi")) 320 else 160
                    setLocale(locale)
                    setLayoutDirection(locale)
                }
                @Suppress("DEPRECATION")
                activity.resources.updateConfiguration(config, activity.resources.displayMetrics)
                val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                ReflectionHelpers.setField(activity, "settingsSectionFilter", setOf(SettingsSection.EXPERIMENTAL_NETWORK))
                DiPlayActivity::class.java.getDeclaredMethod("allSettingsSections", LinearLayout::class.java)
                    .apply { isAccessible = true }.invoke(activity, content)
                assertTrue(descendants(content).filterIsInstance<TextView>().any {
                    it.text == activity.getString(R.string.settings_wired_backend_title)
                })

                assertTrue("Only the backend and NCM timeout settings should appear",
                    descendants(content).filterIsInstance<Button>().count() == 2)
                val width = (widthDp * activity.resources.displayMetrics.density).toInt()
                content.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                content.layout(0, 0, width, content.measuredHeight)
                val selector = descendants(content).filterIsInstance<TextView>().single {
                    it.text.toString().startsWith("${activity.getString(R.string.settings_wired_backend_mode)} · ")
                }
                assertTrue("Backend selector wraps at $name", selector.layout.lineCount <= 1)
                val timeout = descendants(content).filterIsInstance<TextView>().single {
                    it.text.toString().startsWith("${activity.getString(R.string.settings_ncm_status_read_timeout)} · ")
                }
                assertTrue("NCM status timeout text clips at $name",
                    timeout.layout.height <= timeout.height - timeout.compoundPaddingTop - timeout.compoundPaddingBottom)
                writeScreenshot(content, name)
                if (name in setOf("compact-zh-hdpi", "full-en", "compact-ar-rtl")) {
                    timeout.performClick()
                    val dialog = ShadowAlertDialog.getLatestAlertDialog()
                    try {
                        shadowOf(Looper.getMainLooper()).idle()
                        val decor = dialog.window!!.decorView
                        val widthSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
                        val heightSpec = View.MeasureSpec.makeMeasureSpec(
                            (560 * activity.resources.displayMetrics.density).toInt(), View.MeasureSpec.AT_MOST)
                        repeat(2) {
                            decor.requestLayout()
                            decor.measure(widthSpec, heightSpec)
                            decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
                        }
                        val input = descendants(decor).filterIsInstance<EditText>().single()
                        val slider = descendants(decor).filterIsInstance<SeekBar>().single()
                        assertTrue("NCM dialog exceeds available width at $name", decor.width <= width)
                        assertTrue("Numeric input clips at $name",
                            input.layout.height <= input.height - input.compoundPaddingTop - input.compoundPaddingBottom)
                        assertTrue("NCM slider has no space at $name", slider.width > 0 && slider.height > 0)
                        writeScreenshot(decor, "ncm-timeout-$name")
                        for (id in listOf(android.R.id.button1, android.R.id.button2, android.R.id.button3)) {
                            val button = decor.findViewById<View>(id)
                            val bounds = Rect(0, 0, button.width, button.height)
                            (decor as ViewGroup).offsetDescendantRectToMyCoords(button, bounds)
                            assertTrue("NCM button $id at $name is outside the dialog: $bounds of ${decor.width}×${decor.height}",
                                !bounds.isEmpty && Rect(0, 0, decor.width, decor.height).contains(bounds))
                        }
                    } finally {
                        dialog.dismiss()
                        shadowOf(Looper.getMainLooper()).idle()
                    }
                }
            }
        } finally {
            activity.getSharedPreferences("xcertplay_airplay", Context.MODE_PRIVATE).edit().clear().commit()
            activity.finish()
        }
    }

    private fun writeScreenshot(view: View, name: String) {
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        try {
            view.draw(Canvas(bitmap))
            val folder = File("build/reports/lwip-settings-ui").apply { mkdirs() }
            FileOutputStream(File(folder, "$name.png")).use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }
}
