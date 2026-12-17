package io.github.jerzus.alarmless

import android.app.Activity
import android.app.Application
import android.content.Context
import android.graphics.Color
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import com.google.android.material.color.MaterialColors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** The App Accent tints every screen and can never cost the alarm screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AccentTest {

    private lateinit var context: Application
    private lateinit var store: AlarmStore

    private val prefs
        get() = context.createDeviceProtectedStorageContext().getSharedPreferences("alarmless", Context.MODE_PRIVATE)

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        store = AlarmStore(context)
        AlarmReceiver.resetForTest()
        prefs.edit().clear().commit()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test
    fun choosingAnAccentStoresItAndShowsItsTitle() {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        assertEquals("System", activity.findViewById<TextView>(R.id.appAccentValue).text.toString())
        activity.findViewById<View>(R.id.appAccentRow).performClick()
        idle()
        val list = ShadowDialog.getLatestDialog()!!.findViewById<ListView>(androidx.appcompat.R.id.select_dialog_listview)
        shadowOf(list).performItemClick(Accent.BLUE.ordinal)
        // No idle() here: it would run the recreate(), and Robolectric cannot
        // draw a chosen Accent.
        assertEquals(Accent.BLUE, store.appAccent())
        assertEquals("Blue", activity.findViewById<TextView>(R.id.appAccentValue).text.toString())
    }

    // --- System follows a One UI phone's theme; Monochrome ---

    private val monochromePhone =
        """{"android.theme.customization.system_palette":"ff5e5e5e","android.theme.customization.theme_style":"MONOCHROMATIC"}"""

    private fun colour(activity: Activity, attr: Int) = MaterialColors.getColor(activity, attr, 0)

    @Test
    fun phoneThemeReadsPaletteAndStyle() {
        assertEquals(PhoneTheme(0xFF5E5E5E.toInt(), true), PhoneTheme.parse(monochromePhone))
        assertEquals(
            PhoneTheme(0xFFFF8A1C.toInt(), false),
            PhoneTheme.parse("""{"android.theme.customization.system_palette":"FF8A1C","android.theme.customization.theme_style":"TONAL_SPOT"}"""),
        )
        assertEquals(PhoneTheme(null, false), PhoneTheme.parse("{}"))
        assertNull(PhoneTheme.parse(null))
        assertNull(PhoneTheme.parse("not json"))
    }

    @Test
    fun systemOnAMonochromePhoneIsBlackOnWhite() {
        Settings.Secure.putString(context.contentResolver, PhoneTheme.SETTING, monochromePhone)
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        assertEquals(Color.BLACK, colour(activity, androidx.appcompat.R.attr.colorPrimary))
        assertEquals(Color.BLACK, colour(activity, android.R.attr.textColorPrimary))
        assertEquals(Color.WHITE, colour(activity, android.R.attr.colorBackground))
    }

    @Test
    @Config(qualifiers = "night")
    fun monochromeIsWhiteOnBlackInDarkMode() {
        store.setAppAccent(Accent.MONOCHROME)
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        assertEquals(Color.WHITE, colour(activity, android.R.attr.textColorPrimary))
        assertEquals(Color.WHITE, colour(activity, com.google.android.material.R.attr.colorOnSurface))
        assertEquals(Color.BLACK, colour(activity, android.R.attr.colorBackground))
        // The row values are drawn in colorPrimary.
        assertEquals(Color.WHITE, activity.findViewById<TextView>(R.id.appAccentValue).currentTextColor)
    }

    @Test
    fun alarmScreenShowsItsChallengeInMonochrome() {
        store.setAppAccent(Accent.MONOCHROME)
        val alarm = Alarm(1, 8, 0, ringtone = RingtoneService.RINGTONE_SILENT, challenge = ChallengeKind.HOLD)
        store.save(alarm)
        Occurrences.ring(context, alarm, isSnooze = false)
        idle()
        val activity = Robolectric.buildActivity(AlarmActivity::class.java, AlarmActivity.intent(context, 1L)).setup().get()
        assertEquals(View.VISIBLE, activity.findViewById<Button>(R.id.dismiss).visibility)
        assertEquals(Color.BLACK, colour(activity, androidx.appcompat.R.attr.colorPrimary))
    }

    @Test
    fun monochromeIsListedAfterSystem() {
        assertEquals(listOf(Accent.SYSTEM, Accent.MONOCHROME), Accent.entries.take(2))
        assertEquals("Monochrome", Accent.MONOCHROME.title)
    }

    @Test
    fun choosingMonochromeStoresIt() {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        activity.findViewById<View>(R.id.appAccentRow).performClick()
        idle()
        val list = ShadowDialog.getLatestDialog()!!.findViewById<ListView>(androidx.appcompat.R.id.select_dialog_listview)
        assertEquals("Monochrome", list.adapter.getItem(1).toString())
        shadowOf(list).performItemClick(Accent.MONOCHROME.ordinal)
        assertEquals(Accent.MONOCHROME, store.appAccent())
        assertEquals("Monochrome", activity.findViewById<TextView>(R.id.appAccentValue).text.toString())
    }

    @Test
    fun alarmScreenShowsItsChallengeWhenTheAccentFails() {
        // Not a string: reading the Accent throws inside the helper.
        prefs.edit().putInt("appAccent", 1).commit()
        val alarm = Alarm(1, 8, 0, ringtone = RingtoneService.RINGTONE_SILENT, challenge = ChallengeKind.HOLD)
        store.save(alarm)
        Occurrences.ring(context, alarm, isSnooze = false)
        idle()
        val activity = Robolectric.buildActivity(AlarmActivity::class.java, AlarmActivity.intent(context, 1L)).setup().get()
        assertFalse(activity.isFinishing)
        val button = activity.findViewById<Button>(R.id.dismiss)
        assertEquals(View.VISIBLE, button.visibility)
        assertEquals(context.getString(R.string.hold_to_dismiss), button.text.toString())
    }
}
