package io.github.jerzus.alarmless

import android.app.AlarmManager
import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ListView
import android.widget.NumberPicker
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.util.Calendar

/** Both widgets render the next rings, redraw on every change,
 * and take the Widget Accent and Widget Opacity. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WidgetsTest {

    private lateinit var context: Application
    private lateinit var store: AlarmStore
    private lateinit var scheduler: AlarmScheduler
    private var small = 0
    private var large = 0

    private val alarmManager
        get() = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val widgets get() = shadowOf(AppWidgetManager.getInstance(context))

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        store = AlarmStore(context)
        scheduler = AlarmScheduler(context)
        AlarmReceiver.resetForTest()
        context.createDeviceProtectedStorageContext().getSharedPreferences("alarmless", Context.MODE_PRIVATE).edit().clear().commit()
        runBlocking { EventLog.clear(context) }
        shadowOf(alarmManager).scheduledAlarms.toList().forEach { alarmManager.cancel(it.operation!!) }
        small = widgets.createWidget(SmallWidget::class.java, R.layout.widget_small)
        large = widgets.createWidget(LargeWidget::class.java, R.layout.widget_large)
    }

    private fun text(id: Int) = widgets.getViewFor(id).findViewById<TextView>(R.id.widget_text).text.toString()

    /** The small widget's label line, or null when it is hidden. */
    private fun smallLabel() = widgets.getViewFor(small).findViewById<TextView>(R.id.widget_label)
        .takeIf { it.visibility == View.VISIBLE }?.text?.toString()

    private fun idle() = repeat(5) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }

    private fun alarm(id: Long, hour: Int, label: String) =
        Alarm(id, hour, 0, label, repeatDays = AlarmFormatter.DAY_NAMES.toSet(), ringtone = RingtoneService.RINGTONE_SILENT)

    private fun save(alarm: Alarm) {
        store.save(alarm)
        scheduler.schedule(alarm)
    }

    private fun day(alarm: Alarm) = AlarmFormatter.day(context, scheduler.nextTrigger(alarm)!!)

    @Test
    fun zeroAlarms() {
        assertEquals("No alarms", text(small))
        assertEquals("No alarms", text(large))
        assertEquals(null, smallLabel())
    }

    @Test
    fun oneAlarm() {
        val gym = alarm(1, 7, "Gym")
        save(gym)
        assertEquals(day(gym), text(small))
        assertEquals("Gym", smallLabel())
        assertEquals("${day(gym)}  Gym", text(large))
    }

    @Test
    fun smallWidgetHidesABlankLabel() {
        save(alarm(1, 7, ""))
        assertEquals(null, smallLabel())
    }

    @Test
    fun threeAlarms() {
        // Hours chosen so their order does not depend on the time of day: all
        // three ring within the next 24 h at least an hour apart from "now".
        val base = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val alarms = listOf(alarm(1, (base + 3) % 24, "A"), alarm(2, (base + 5) % 24, ""), alarm(3, (base + 7) % 24, "C"),
            alarm(4, (base + 9) % 24, "D"))
        alarms.forEach(::save)
        assertEquals(day(alarms[0]), text(small))
        assertEquals("${day(alarms[0])}  A\n${day(alarms[1])}\n${day(alarms[2])}  C", text(large))
    }

    @Test
    fun aNewWidgetDrawsTheCurrentState() {
        val gym = alarm(1, 7, "Gym")
        save(gym)
        val another = widgets.createWidget(SmallWidget::class.java, R.layout.widget_small)
        assertEquals(day(gym), text(another))
    }

    private fun row(activity: MainActivity) = activity.findViewById<RecyclerView>(R.id.recycler).run {
        measure(0, 0)
        layout(0, 0, 1000, 2000)
        findViewHolderForAdapterPosition(0)!!.itemView
    }

    @Test
    fun savingTogglingSkippingSnoozingAndDismissingRedraw() {
        val gym = alarm(1, 7, "Gym")
        save(gym)
        val first = day(gym)
        assertEquals(first, text(small))

        val activity = Robolectric.buildActivity(MainActivity::class.java, Intent()).setup().get()
        idle()
        row(activity).findViewById<View>(R.id.enabled).performClick()
        idle()
        assertEquals("Toggle off", "No alarms", text(small))
        row(activity).findViewById<View>(R.id.enabled).performClick()
        idle()
        assertEquals("Toggle on", first, text(small))

        scheduler.skip(gym.id)
        val following = day(store.get(gym.id)!!)
        assertEquals("Skip", following, text(small))
        scheduler.undoSkip(gym.id)
        assertEquals("Undo skip", first, text(small))

        Occurrences.ring(context, gym, isSnooze = false)
        Occurrences.snooze(context, gym.id)
        val until = store.occurrence(gym.id)!!.snoozedUntil!!
        assertEquals("Snooze", AlarmFormatter.day(context, until), text(small))
        Occurrences.dismiss(context, gym.id)
        assertEquals("Dismiss", first, text(small))

        store.delete(gym.id)
        assertEquals("Delete", "No alarms", text(small))
    }

    @Test
    fun tappingOpensTheApp() {
        widgets.getViewFor(small).findViewById<View>(R.id.widget_root).performClick()
        assertEquals(MainActivity::class.java.name, shadowOf(shadowOf(context).nextStartedActivity).intentClass.name)
    }

    // --- Widget Accent and Widget Opacity ---

    private fun background(id: Int) = widgets.getViewFor(id).findViewById<ImageView>(R.id.widget_background)
    private fun textColor(id: Int) = widgets.getViewFor(id).findViewById<TextView>(R.id.widget_text).currentTextColor

    @Test
    fun defaultsAreOpaqueWithTheLayoutTextColour() {
        Widgets.refresh(context)
        for (id in listOf(small, large)) {
            assertEquals(255, background(id).imageAlpha)
            assertEquals(context.getColor(R.color.widget_text), textColor(id))
        }
    }

    @Test
    fun opacityFadesOnlyTheBackground() {
        store.setWidgetOpacity(50)
        for (id in listOf(small, large)) {
            assertEquals(127, background(id).imageAlpha)
            assertEquals(255, Color.alpha(textColor(id)))
        }
    }

    private fun assertMonochrome(text: Int, background: Int) {
        for (id in listOf(small, large)) {
            assertEquals(text, textColor(id))
            assertEquals(PorterDuffColorFilter(background, PorterDuff.Mode.SRC_ATOP), background(id).colorFilter)
        }
        assertEquals(text, widgets.getViewFor(small).findViewById<TextView>(R.id.widget_label).currentTextColor)
    }

    private fun setPhoneTheme(json: String) {
        Settings.Secure.putString(context.contentResolver, PhoneTheme.SETTING, json)
        Widgets.refresh(context)
    }

    @Test
    fun monochromeIsBlackOnWhiteInLightMode() {
        store.setWidgetAccent(Accent.MONOCHROME)
        assertMonochrome(Color.BLACK, Color.WHITE)
    }

    @Test
    @Config(qualifiers = "night")
    fun monochromeIsWhiteOnBlackInDarkMode() {
        store.setWidgetAccent(Accent.MONOCHROME)
        assertMonochrome(Color.WHITE, Color.BLACK)
    }

    @Test
    @Config(qualifiers = "night")
    fun systemOnAMonochromePhoneIsMonochrome() {
        // One UI leaves the layout's colours stock blue.
        setPhoneTheme("""{"android.theme.customization.system_palette":"ff5e5e5e","android.theme.customization.theme_style":"MONOCHROMATIC"}""")
        assertMonochrome(Color.WHITE, Color.BLACK)
    }

    @Test
    fun systemTakesThePhonesPaletteColour() {
        setPhoneTheme("""{"android.theme.customization.system_palette":"FF8A1C","android.theme.customization.theme_style":"TONAL_SPOT"}""")
        assertEquals(0xFFFF8A1C.toInt(), textColor(small))
        assertEquals(0xFFFF8A1C.toInt(), textColor(large))
        assertEquals(null, background(small).colorFilter)
    }

    @Test
    fun aChosenAccentColoursTheText() {
        store.setWidgetAccent(Accent.TEAL)
        assertEquals(Accent.TEAL.color, textColor(small))
        assertEquals(Accent.TEAL.color, widgets.getViewFor(small).findViewById<TextView>(R.id.widget_label).currentTextColor)
        assertEquals(Accent.TEAL.color, textColor(large))
    }

    @Test
    fun settingsRowsStoreAndRedraw() {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        activity.findViewById<View>(R.id.widgetAccentRow).performClick()
        idle()
        val list = ShadowDialog.getLatestDialog()!!.findViewById<ListView>(androidx.appcompat.R.id.select_dialog_listview)
        shadowOf(list).performItemClick(Accent.RED.ordinal)
        idle()
        assertEquals(Accent.RED, store.widgetAccent())
        assertEquals("Red", activity.findViewById<TextView>(R.id.widgetAccentValue).text.toString())
        assertEquals(Accent.RED.color, textColor(small))

        activity.findViewById<View>(R.id.widgetOpacityRow).performClick()
        idle()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        fun picker(view: View): NumberPicker? = when (view) {
            is NumberPicker -> view
            is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { picker(view.getChildAt(it)) }
            else -> null
        }
        picker(dialog.window!!.decorView)!!.value = 3
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals(30, store.widgetOpacity())
        assertEquals("30%", activity.findViewById<TextView>(R.id.widgetOpacityValue).text.toString())
        assertEquals(30 * 255 / 100, background(small).imageAlpha)
    }
}
