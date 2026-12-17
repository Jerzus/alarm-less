package io.github.jerzus.alarmless

import org.json.JSONArray
import org.json.JSONObject

/** The Dismiss Challenge of an Alarm. Stored lowercase; a missing or unknown
 * value reads as TAP, so old data and Malarm backups keep working. */
enum class ChallengeKind {
    TAP, HOLD, TYPE, MATH;

    companion object {
        fun parse(value: String?): ChallengeKind =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: TAP
    }
}

data class Alarm(
    val id: Long,
    val hour: Int,
    val minute: Int,
    val label: String = "",
    val repeatDays: Set<Int> = emptySet(),
    val enabled: Boolean = true,
    val ringtone: String = "",
    val dateMillis: Long? = null,
    val monthlyDay: Int? = null,
    val challenge: ChallengeKind = ChallengeKind.TAP,
    /** The trigger the user chose to Skip. Only honoured while it is ahead,
     * so a Skip expires by itself (see [AlarmScheduler.nextTrigger]). */
    val skippedTrigger: Long? = null,
    /** After the Dismiss Challenge, check that the user is still awake (see [WakeCheck]). */
    val wakeCheck: Boolean = false,
) {
    val isRepeating: Boolean get() = repeatDays.isNotEmpty() || monthlyDay != null

    fun isSkipped(now: Long): Boolean = skippedTrigger != null && skippedTrigger > now

    /** Enabling an Alarm or changing when it rings drops its Skip, so a Skip
     * never lands on an Occurrence the user did not choose. */
    fun dropSkipIfRescheduled(old: Alarm?): Alarm {
        val same = old != null && (old.enabled || !enabled) &&
            old.hour == hour && old.minute == minute && old.repeatDays == repeatDays &&
            old.monthlyDay == monthlyDay && old.dateMillis == dateMillis
        return if (same) this else copy(skippedTrigger = null)
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("hour", hour)
        put("minute", minute)
        put("label", label)
        put("days", JSONArray().apply { repeatDays.forEach { put(it) } })
        put("enabled", enabled)
        put("ringtone", ringtone)
        dateMillis?.let { put("date", it) }
        monthlyDay?.let { put("monthDay", it) }
        put("challenge", challenge.name.lowercase())
        skippedTrigger?.let { put("skip", it) }
        if (wakeCheck) put("wakeCheck", true)
    }

    companion object {
        fun fromJson(o: JSONObject): Alarm {
            val daysArr = o.optJSONArray("days") ?: JSONArray()
            val days = buildSet {
                for (i in 0 until daysArr.length()) add(daysArr.getInt(i))
            }
            val date = if (o.has("date")) o.getLong("date") else null
            val monthDay = if (o.has("monthDay")) o.getInt("monthDay") else null
            // Date wins over repeat: a combined payload (hostile import file,
            // dirty prefs from older builds) normalizes to a one-shot date
            // alarm instead of an immortal repeating one. Matches nextTrigger
            // (date branch) and AlarmFormatter (date branch).
            return Alarm(
                id = o.getLong("id"),
                hour = o.getInt("hour"),
                minute = o.getInt("minute"),
                label = o.optString("label"),
                repeatDays = if (date != null) emptySet() else days,
                enabled = o.optBoolean("enabled", true),
                ringtone = o.optString("ringtone"),
                dateMillis = date,
                monthlyDay = if (date != null) null else monthDay,
                challenge = ChallengeKind.parse(o.optString("challenge")),
                skippedTrigger = if (o.has("skip")) o.getLong("skip") else null,
                wakeCheck = o.optBoolean("wakeCheck", false),
            )
        }
    }
}
