package io.github.jerzus.alarmless

import android.content.Context
import android.provider.Settings
import androidx.annotation.MainThread
import org.json.JSONObject

class AlarmStore(private val context: Context) {
    // Device-protected: readable before the first unlock after a reboot (Direct Boot).
    private val prefs = context.createDeviceProtectedStorageContext()
        .getSharedPreferences("alarmless", Context.MODE_PRIVATE)

    fun all(): List<Alarm> {
        val obj = read() ?: return emptyList()
        return buildList {
            val keys = obj.keys()
            while (keys.hasNext()) {
                val parsed = runCatching { Alarm.fromJson(obj.getJSONObject(keys.next())) }.getOrNull()
                if (parsed != null) add(parsed)
            }
        }.sortedBy { it.hour * 60 + it.minute }
    }

    fun get(id: Long): Alarm? {
        if (id == Timer.ID) return timerAlarm()
        val obj = read() ?: return null
        val alarmJson = obj.optJSONObject(id.toString()) ?: return null
        return runCatching { Alarm.fromJson(alarmJson) }.getOrNull()
    }

    @MainThread
    fun save(alarm: Alarm) {
        // Date wins over repeat: never persist a combined
        // payload — it would become an immortal repeating alarm.
        val clean = if (alarm.dateMillis != null) {
            alarm.copy(repeatDays = emptySet(), monthlyDay = null)
        } else {
            alarm
        }
        val obj = read() ?: JSONObject()
        obj.put(clean.id.toString(), clean.toJson())
        persist(obj)
    }

    @MainThread
    fun delete(id: Long) {
        val obj = read() ?: return
        if (obj.remove(id.toString()) != null) {
            persist(obj)
        }
    }

    @MainThread
    fun deleteAll(ids: Set<Long>) {
        val obj = read() ?: return
        var changed = false
        for (id in ids) {
            if (obj.remove(id.toString()) != null) {
                changed = true
            }
        }
        if (changed) {
            persist(obj)
        }
    }

    @MainThread
    fun importAll(alarms: List<Alarm>): List<Alarm> {
        val renumbered = alarms.map { it.copy(id = nextId()) }
        val obj = JSONObject()
        renumbered.forEach { obj.put(it.id.toString(), it.toJson()) }
        persist(obj)
        return renumbered
    }

    @MainThread
    fun nextId(): Long {
        var id = prefs.getLong(KEY_NEXT_ID, 1L)
        val used = all().mapTo(mutableSetOf()) { it.id }
        while (id in used) {
            id++
        }
        prefs.edit().putLong(KEY_NEXT_ID, id + 1).apply()
        return id
    }

    fun snoozeMinutes(): Int = prefs.getInt(KEY_SNOOZE_MINUTES, DEFAULT_SNOOZE_MINUTES)

    fun setSnoozeMinutes(minutes: Int) {
        prefs.edit().putInt(KEY_SNOOZE_MINUTES, minutes).apply()
    }

    /** Snoozes the user may request per Occurrence; 0 means no Snooze at all. */
    fun snoozeLimit(): Int = prefs.getInt(KEY_SNOOZE_LIMIT, DEFAULT_SNOOZE_LIMIT)

    fun setSnoozeLimit(limit: Int) {
        prefs.edit().putInt(KEY_SNOOZE_LIMIT, limit).apply()
    }

    /** Minutes from a solved Dismiss Challenge to the Wake Check. */
    fun wakeCheckDelayMinutes(): Int = prefs.getInt(KEY_WAKE_CHECK_DELAY, DEFAULT_WAKE_CHECK_DELAY)

    fun setWakeCheckDelayMinutes(minutes: Int) {
        prefs.edit().putInt(KEY_WAKE_CHECK_DELAY, minutes).apply()
    }

    /** Minutes the Wake Check waits for "I'm awake" before the Alarm rings again. */
    fun wakeCheckAnswerMinutes(): Int = prefs.getInt(KEY_WAKE_CHECK_ANSWER, DEFAULT_WAKE_CHECK_ANSWER)

    fun setWakeCheckAnswerMinutes(minutes: Int) {
        prefs.edit().putInt(KEY_WAKE_CHECK_ANSWER, minutes).apply()
    }

    fun challengeDifficulty(): ChallengeDifficulty =
        ChallengeDifficulty.entries.firstOrNull { it.name == prefs.getString(KEY_CHALLENGE_DIFFICULTY, null) }
            ?: ChallengeDifficulty.MEDIUM

    fun setChallengeDifficulty(difficulty: ChallengeDifficulty) {
        prefs.edit().putString(KEY_CHALLENGE_DIFFICULTY, difficulty.name).apply()
    }

    fun appAccent(): Accent =
        Accent.entries.firstOrNull { it.name == prefs.getString(KEY_APP_ACCENT, null) } ?: Accent.SYSTEM

    fun setAppAccent(accent: Accent) {
        prefs.edit().putString(KEY_APP_ACCENT, accent.name).apply()
    }

    fun widgetAccent(): Accent =
        Accent.entries.firstOrNull { it.name == prefs.getString(KEY_WIDGET_ACCENT, null) } ?: Accent.SYSTEM

    fun setWidgetAccent(accent: Accent) {
        prefs.edit().putString(KEY_WIDGET_ACCENT, accent.name).apply()
        Widgets.refresh(context)
    }

    /** Widget Opacity in percent, 0 (text only) to 100. */
    fun widgetOpacity(): Int = prefs.getInt(KEY_WIDGET_OPACITY, 100).coerceIn(0, 100)

    fun setWidgetOpacity(percent: Int) {
        prefs.edit().putInt(KEY_WIDGET_OPACITY, percent).apply()
        Widgets.refresh(context)
    }

    fun timeZoneId(): String? = prefs.getString(KEY_TIME_ZONE_ID, null)

    fun setTimeZoneId(id: String) {
        prefs.edit().putString(KEY_TIME_ZONE_ID, id).apply()
    }

    fun clockCalibration(): Pair<Long, Long>? {
        val elapsed = prefs.getLong(KEY_CALIB_ELAPSED, -1L)
        val wall = prefs.getLong(KEY_CALIB_WALL, -1L)
        return if (elapsed >= 0 && wall >= 0) elapsed to wall else null
    }

    fun setClockCalibration(elapsedRealtime: Long, wallClockMillis: Long) {
        prefs.edit()
            .putLong(KEY_CALIB_ELAPSED, elapsedRealtime)
            .putLong(KEY_CALIB_WALL, wallClockMillis)
            .apply()
    }

    /** `Settings.Global.BOOT_COUNT` of the last boot [BootReceiver] handled, or -1. */
    fun handledBoot(): Int = prefs.getInt(KEY_HANDLED_BOOT, -1)

    fun setHandledBoot(bootCount: Int) {
        prefs.edit().putInt(KEY_HANDLED_BOOT, bootCount).apply()
    }

    /** The Stopwatch; one stored during an earlier boot reads as reset. */
    fun stopwatch(): Stopwatch = Stopwatch.fromJson(
        prefs.getString(KEY_STOPWATCH, null)?.let { runCatching { JSONObject(it) }.getOrNull() },
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1),
    )

    fun setStopwatch(stopwatch: Stopwatch) {
        prefs.edit().putString(KEY_STOPWATCH, stopwatch.toJson().toString()).apply()
    }

    /** End (wall clock) of the counting Timer, or null when none counts. */
    fun timerEnd(): Long? = prefs.getLong(KEY_TIMER_END, -1L).takeIf { it >= 0 }

    fun setTimerEnd(end: Long?) {
        prefs.edit().apply { if (end == null) remove(KEY_TIMER_END) else putLong(KEY_TIMER_END, end) }.apply()
    }

    /** The last duration started, to preset the Timer screen. */
    fun timerDuration(): Long = prefs.getLong(KEY_TIMER_DURATION, 5 * 60_000L)

    fun setTimerDuration(ms: Long) {
        prefs.edit().putLong(KEY_TIMER_DURATION, ms).apply()
    }

    /** The Timer's sound; blank means the system default alarm sound. */
    fun timerSound(): String = prefs.getString(KEY_TIMER_SOUND, null).orEmpty()

    fun setTimerSound(uri: String) {
        prefs.edit().putString(KEY_TIMER_SOUND, uri).apply()
    }

    /** The Timer as the ringing path sees it: an Alarm that is never stored,
     * so the list, widgets, export and scheduling loops never meet it. It is
     * enabled while it counts; its fire clears the end, like a one-shot
     * Alarm that disables itself, so Dismiss re-arms nothing. Always Tap. */
    // Shows the end time while counting and the current time after; store the fire time if the alarm screen should show when it ended.
    private fun timerAlarm(): Alarm {
        val end = timerEnd()
        val at = java.util.Calendar.getInstance().apply { timeInMillis = end ?: System.currentTimeMillis() }
        return Alarm(
            id = Timer.ID,
            hour = at.get(java.util.Calendar.HOUR_OF_DAY),
            minute = at.get(java.util.Calendar.MINUTE),
            label = context.getString(R.string.timer),
            enabled = end != null,
            ringtone = timerSound(),
            challenge = ChallengeKind.TAP,
        )
    }

    private fun read(): JSONObject? {
        val raw = prefs.getString(KEY_ALARMS, null) ?: return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }

    private fun persist(obj: JSONObject) {
        prefs.edit().putString(KEY_ALARMS, obj.toString()).apply()
        // Every change to Alarms or Occurrences can change "when does it ring
        // next", so the widgets redraw here, after the write.
        Widgets.refresh(context)
    }

    /** Last armed wall-clock trigger per alarm id, for the missed-fire
     * watchdog. Written on every schedule, cleared on cancel; the watchdog
     * drops entries for missing/disabled alarms itself. */
    fun setExpectedTrigger(alarmId: Long, triggerMillis: Long) {
        val obj = readTriggers()
        obj.put(alarmId.toString(), triggerMillis)
        prefs.edit().putString(KEY_TRIGGERS, obj.toString()).apply()
    }

    fun expectedTriggers(): Map<Long, Long> {
        val obj = readTriggers()
        val out = mutableMapOf<Long, Long>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val id = key.toLongOrNull() ?: continue
            out[id] = obj.optLong(key, -1L).takeIf { it >= 0 } ?: continue
        }
        return out
    }

    fun clearExpectedTrigger(alarmId: Long) {
        val obj = readTriggers()
        if (obj.remove(alarmId.toString()) != null) {
            prefs.edit().putString(KEY_TRIGGERS, obj.toString()).apply()
        }
    }

    private fun readTriggers(): JSONObject = readMap(KEY_TRIGGERS)

    /** Occurrence in progress per alarm id (see [Occurrences]). */
    fun occurrences(): Map<Long, Occurrence> {
        val obj = readMap(KEY_OCCURRENCES)
        val out = mutableMapOf<Long, Occurrence>()
        for (key in obj.keys()) {
            val id = key.toLongOrNull() ?: continue
            val json = obj.optJSONObject(key) ?: continue
            out[id] = Occurrence(
                snoozedUntil = json.optLong("snoozedUntil", -1L).takeIf { it >= 0 },
                snoozes = json.optInt("snoozes", 0),
                autoSnoozes = json.optInt("autoSnoozes", 0),
                wakeCheck = WakeCheck.entries.firstOrNull { it.name == json.optString("wakeCheck") },
            )
        }
        return out
    }

    fun occurrence(alarmId: Long): Occurrence? = occurrences()[alarmId]

    fun setOccurrence(alarmId: Long, occurrence: Occurrence) {
        val json = JSONObject()
            .put("snoozes", occurrence.snoozes)
            .put("autoSnoozes", occurrence.autoSnoozes)
        occurrence.snoozedUntil?.let { json.put("snoozedUntil", it) }
        occurrence.wakeCheck?.let { json.put("wakeCheck", it.name) }
        val obj = readMap(KEY_OCCURRENCES).put(alarmId.toString(), json)
        prefs.edit().putString(KEY_OCCURRENCES, obj.toString()).apply()
        Widgets.refresh(context)
    }

    fun removeOccurrence(alarmId: Long) {
        val obj = readMap(KEY_OCCURRENCES)
        if (obj.remove(alarmId.toString()) != null) {
            prefs.edit().putString(KEY_OCCURRENCES, obj.toString()).apply()
            Widgets.refresh(context)
        }
    }

    private fun readMap(key: String): JSONObject =
        runCatching { JSONObject(prefs.getString(key, null) ?: "{}") }
            .getOrDefault(JSONObject())

    companion object {
        private const val KEY_ALARMS = "alarms"
        private const val KEY_TRIGGERS = "expectedTriggers"
        private const val KEY_OCCURRENCES = "occurrences"
        private const val KEY_NEXT_ID = "nextId"
        private const val KEY_SNOOZE_MINUTES = "snoozeMinutes"
        private const val KEY_TIME_ZONE_ID = "timeZoneId"
        private const val KEY_CALIB_ELAPSED = "calibElapsed"
        private const val KEY_CALIB_WALL = "calibWall"
        private const val KEY_HANDLED_BOOT = "handledBoot"
        const val DEFAULT_SNOOZE_MINUTES = 5
        private const val KEY_SNOOZE_LIMIT = "snoozeLimit"
        const val DEFAULT_SNOOZE_LIMIT = 3
        private const val KEY_WAKE_CHECK_DELAY = "wakeCheckDelay"
        const val DEFAULT_WAKE_CHECK_DELAY = 2
        private const val KEY_WAKE_CHECK_ANSWER = "wakeCheckAnswer"
        const val DEFAULT_WAKE_CHECK_ANSWER = 3
        private const val KEY_CHALLENGE_DIFFICULTY = "challengeDifficulty"
        private const val KEY_APP_ACCENT = "appAccent"
        private const val KEY_WIDGET_ACCENT = "widgetAccent"
        private const val KEY_WIDGET_OPACITY = "widgetOpacity"
        private const val KEY_STOPWATCH = "stopwatch"
        private const val KEY_TIMER_END = "timerEnd"
        private const val KEY_TIMER_DURATION = "timerDuration"
        private const val KEY_TIMER_SOUND = "timerSound"
    }
}
