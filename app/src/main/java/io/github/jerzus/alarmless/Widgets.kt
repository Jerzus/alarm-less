package io.github.jerzus.alarmless

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.view.View
import android.widget.RemoteViews
import java.util.Calendar

/** One upcoming ring: an Alarm's next trigger, or a snoozed Occurrence's re-ring. */
data class NextAlarm(val time: Long, val label: String)

/** Home-screen widget: the next ring, its label above the time and weekday. */
class SmallWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = Widgets.refresh(context)
}

/** Home-screen widget: the next three rings, each with its label. */
class LargeWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = Widgets.refresh(context)
}

object Widgets {

    /** Up to [count] upcoming rings, soonest first: each enabled Alarm's next
     * trigger (so a Skip is honoured) and each snoozed Occurrence's re-ring. */
    fun nextAlarms(alarms: List<Alarm>, occurrences: Map<Long, Occurrence>, now: Long, count: Int): List<NextAlarm> {
        val cal = Calendar.getInstance().apply { timeInMillis = now }
        return alarms.flatMap { alarm ->
            listOfNotNull(
                occurrences[alarm.id]?.snoozedUntil,
                if (alarm.enabled) AlarmScheduler.nextTrigger(alarm, cal) else null,
            ).map { NextAlarm(it, alarm.label) }
        }.sortedBy { it.time }.take(count)
    }

    /** Redraws both widgets from the store. Called on every write of Alarms
     * or Occurrences (see [AlarmStore]) and on boot and clock changes. It can
     * never break the caller: before the first unlock, or on a device without
     * widgets, it just does nothing. */
    fun refresh(context: Context) {
        runCatching {
            val store = AlarmStore(context)
            val next = nextAlarms(store.all(), store.occurrences(), System.currentTimeMillis(), 3)
            val manager = AppWidgetManager.getInstance(context)
            fun update(provider: Class<*>, views: RemoteViews) =
                manager.updateAppWidget(manager.getAppWidgetIds(ComponentName(context, provider)), views)
            // The Widget Accent. The layout's colours resolve in this app's
            // package even inside the launcher, so on One UI 9 they get the
            // third-party palette (cyan-blue on a monochrome phone); SYSTEM
            // reads the phone's theme like the app does.
            // MONOCHROME, and SYSTEM on a monochrome phone: black on white in
            // light mode, white on black in dark (the launcher picks). A colour,
            // chosen or the phone's palette: the text, one colour for both.
            val accent = store.widgetAccent()
            val phone = if (accent == Accent.SYSTEM) PhoneTheme.read(context) else null
            val monochrome = accent == Accent.MONOCHROME || phone?.monochrome == true
            val color = accent.color ?: phone?.palette
            fun RemoteViews.tint(vararg texts: Int) = apply {
                for (id in texts) when {
                    monochrome -> setColorInt(id, "setTextColor", Color.BLACK, Color.WHITE)
                    color != null -> setTextColor(id, color)
                }
                if (monochrome) setColorInt(R.id.widget_background, "setColorFilter", Color.WHITE, Color.BLACK)
            }
            update(SmallWidget::class.java, views(context, store, R.layout.widget_small, smallText(context, next)).apply {
                val label = next.firstOrNull()?.label.orEmpty()
                setTextViewText(R.id.widget_label, label)
                setViewVisibility(R.id.widget_label, if (label.isBlank()) View.GONE else View.VISIBLE)
            }.tint(R.id.widget_text, R.id.widget_label))
            update(LargeWidget::class.java, views(context, store, R.layout.widget_large, largeText(context, next)).tint(R.id.widget_text))
        }
    }

    internal fun smallText(context: Context, next: List<NextAlarm>): String =
        next.firstOrNull()?.let { AlarmFormatter.day(context, it.time) } ?: context.getString(R.string.no_alarms)

    internal fun largeText(context: Context, next: List<NextAlarm>): String =
        if (next.isEmpty()) {
            context.getString(R.string.no_alarms)
        } else {
            next.joinToString("\n") { "${AlarmFormatter.day(context, it.time)}  ${it.label}".trimEnd() }
        }

    /** Theme colours come from the layout's resources, which the launcher
     * re-resolves on wallpaper and dark-mode changes; the Widget Opacity is
     * set here, the Widget Accent in [refresh]. */
    private fun views(context: Context, store: AlarmStore, layout: Int, text: String) = RemoteViews(context.packageName, layout).apply {
        setTextViewText(R.id.widget_text, text)
        setInt(R.id.widget_background, "setImageAlpha", store.widgetOpacity() * 255 / 100)
        setOnClickPendingIntent(
            R.id.widget_root,
            PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
        )
    }
}
