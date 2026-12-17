package io.github.jerzus.alarmless

import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.widget.ScrollView
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h480dp")
class SettingsTest {

    @Test
    fun theLastRowScrollsIntoViewOnAShortScreen() {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        val version = activity.findViewById<View>(R.id.versionValue)
        assertFalse(version.getGlobalVisibleRect(Rect()))

        val scroll = activity.findViewById<ScrollView>(R.id.settingsScroll)
        scroll.scrollTo(0, scroll.getChildAt(0).height)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(version.getGlobalVisibleRect(Rect()))
    }
}
