package io.github.jerzus.alarmless

import android.Manifest
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.media.AudioManager
import android.media.RingtoneManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.format.DateFormat
import android.widget.CheckBox
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import io.github.jerzus.alarmless.BuildConfig
import io.github.jerzus.alarmless.databinding.ActivityMainBinding
import io.github.jerzus.alarmless.databinding.DialogAlarmBinding
import java.util.Calendar

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var store: AlarmStore
    private lateinit var scheduler: AlarmScheduler
    private lateinit var adapter: AlarmAdapter

    private var dialog: androidx.appcompat.app.AlertDialog? = null
    private var dialogBinding: DialogAlarmBinding? = null
    private var editing: Alarm? = null
    private var isNewAlarm: Boolean = false
    private lateinit var accent: Accent

    private val ringtoneLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val uri = result.data?.getParcelableExtra(
                RingtoneManager.EXTRA_RINGTONE_PICKED_URI,
                Uri::class.java,
            )
            editing = editing?.copy(
                ringtone = uri?.toString() ?: RingtoneService.RINGTONE_SILENT,
            )
            dialogBinding?.dialogRingtone?.text = ringtoneLabel()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        requestFullScreenIntentPermissionIfNeeded()
        updatePermissionGate()
        if (!granted) {
            Snackbar.make(binding.root, R.string.notifications_permission_denied, Snackbar.LENGTH_LONG).show()
        }
    }

    private val fullScreenPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) {
            Snackbar.make(binding.root, R.string.full_screen_permission_denied, Snackbar.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyAppAccent()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        store = AlarmStore(this)
        scheduler = AlarmScheduler(this)
        accent = store.appAccent()

        adapter = AlarmAdapter(object : AlarmAdapter.Listener {
            override fun onToggle(alarm: Alarm, enabled: Boolean) {
                if (openIfInOccurrence(alarm.id)) return
                val updated = alarm.copy(enabled = enabled).dropSkipIfRescheduled(alarm)
                store.save(updated)
                if (enabled) {
                    if (scheduler.isExpiredDateAlarm(updated)) {
                        val disabled = updated.copy(enabled = false)
                        store.save(disabled)
                        EventLog.log(this@MainActivity, EventType.DISABLED, alarm.id, alarm.label, "Will never ring")
                        Toast.makeText(this@MainActivity, R.string.alarm_will_never_ring, Toast.LENGTH_LONG).show()
                    } else {
                        scheduler.schedule(updated)
                        EventLog.log(this@MainActivity, EventType.ENABLED, alarm.id, alarm.label)
                        warnIfAlarmVolumeZero()
                    }
                } else {
                    Occurrences.end(this@MainActivity, alarm.id)
                    scheduler.cancel(updated)
                    EventLog.log(this@MainActivity, EventType.DISABLED, alarm.id, alarm.label)
                }
                refreshList()
            }

            override fun onClick(alarm: Alarm) {
                if (!openIfInOccurrence(alarm.id)) showAlarmDialog(alarm)
            }

            override fun onDelete(alarm: Alarm) {
                if (openIfInOccurrence(alarm.id)) return
                Occurrences.end(this@MainActivity, alarm.id)
                scheduler.cancel(alarm)
                store.delete(alarm.id)
                EventLog.log(this@MainActivity, EventType.DELETED, alarm.id, alarm.label)
                refreshList()
            }

            override fun onSkip(alarm: Alarm, skip: Boolean) {
                if (openIfInOccurrence(alarm.id)) return
                if (skip) scheduler.skip(alarm.id) else scheduler.undoSkip(alarm.id)
                refreshList()
            }
        })

        binding.recycler.layoutManager = LinearLayoutManager(this)
        binding.recycler.adapter = adapter
        binding.fab.setOnClickListener { showAlarmDialog(null) }
        binding.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_settings -> startActivity(Intent(this, SettingsActivity::class.java))
                R.id.action_stopwatch -> startActivity(Intent(this, StopwatchActivity::class.java))
                R.id.action_timer -> startActivity(Intent(this, TimerActivity::class.java))
                else -> return@setOnMenuItemClickListener false
            }
            true
        }
        binding.permissionAllow.setOnClickListener {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        binding.permissionSettings.setOnClickListener {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName),
            )
        }

        warnIfExactAlarmsUnavailable()

        requestNotificationPermissionIfNeeded()
        updatePermissionGate()

        store.setClockCalibration(SystemClock.elapsedRealtime(), System.currentTimeMillis())
        scheduler.schedulePeriodicReschedule()
        // A force-stop cancels all PendingIntents and nothing re-arms them until
        // the next reboot, so re-schedule enabled alarms quietly on every start.
        // schedule() is idempotent (same PendingIntent is overwritten) and skips
        // expired one-shots via nextTrigger(); past date alarms are disabled
        // here too so they never linger as dead enabled alarms.
        // Snapshot armed expectations before the quiet re-arm overwrites them:
        // the watchdog turns a past-due expectation with no FIRED into MISSED.
        val triggerSnapshot = MissedAlarmWatchdog.snapshot(this)
        MissedAlarmWatchdog.checkAsync(this, triggerSnapshot)
        val pastDue = triggerSnapshot.values.count { it <= System.currentTimeMillis() }
        var rearmed = 0
        store.all().filter { it.enabled }.forEach {
            if (scheduler.isExpiredDateAlarm(it)) {
                store.save(it.copy(enabled = false))
                EventLog.log(this, EventType.DISABLED, it.id, it.label, "Will never ring")
            } else {
                scheduler.schedule(it, log = false)
                rearmed++
            }
        }
        // The same force-stop left every Occurrence and the Timer without its
        // wake-up: a waiting Wake Check stayed locked for good, a snooze never
        // rang again. Re-arm them as boot does; their state is kept.
        Occurrences.rearm(this, boot = false)
        Timers.rearm(this)
        // Marker for missed-alarm diagnosis: the quiet re-arm above leaves no
        // per-alarm trace by design, so record that it ran. A missed alarm with
        // an APP_START after its time means the app was opened late and the
        // instance rolled forward; a miss with no APP_START points at the OS.
        // Guarded by savedInstanceState so rotations don't spam the log.
        if (savedInstanceState == null && pastDue > 0) {
            val noun = if (rearmed == 1) "alarm" else "alarms"
            EventLog.log(this, EventType.APP_START, details = "Re-armed $rearmed $noun")
        }
        // Last: a sub-minute debug alarm uses exact-millis scheduling that the
        // loop above would overwrite via the minute-precision path (rolling to
        // tomorrow), so it must be armed after the re-arm loop.
        handleDebugIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // App accent changed in Settings while this screen was in the back stack.
        if (store.appAccent() != accent) {
            recreate()
            return
        }
        updatePermissionGate()
        refreshList()
        // Opening the app during a ring always lands on the alarm screen.
        Occurrences.ringing(this)?.let { startActivity(AlarmActivity.intent(this, it)) }
    }

    private fun refreshList() {
        val occurrences = store.occurrences()
        adapter.submitList(store.all().map { it to occurrences[it.id] })
    }

    /** From Ringing until Dismissed the only way out is the alarm screen: no
     * Disable, edit or delete. Checked at click time, so a row or dialog
     * shown before the Alarm started Ringing cannot get past it. */
    private fun openIfInOccurrence(alarmId: Long): Boolean {
        if (store.occurrence(alarmId) == null) return false
        startActivity(AlarmActivity.intent(this, alarmId))
        refreshList()
        return true
    }

    private fun updatePermissionGate() {
        val required = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS,
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        binding.permissionGate.visibility =
            if (required) android.view.View.VISIBLE else android.view.View.GONE
    }

    /** Every sound plays on the alarm stream; at volume 0 the alarm is silent.
     * Tell the user, never change the volume for them. */
    private fun warnIfAlarmVolumeZero() {
        val audio = getSystemService(AUDIO_SERVICE) as AudioManager
        if (audio.getStreamVolume(AudioManager.STREAM_ALARM) == 0) {
            Toast.makeText(this, R.string.alarm_volume_zero, Toast.LENGTH_LONG).show()
        }
    }

    private fun warnIfExactAlarmsUnavailable() {
        if (scheduler.canScheduleExact()) return
        Snackbar.make(
            binding.root,
            R.string.exact_alarm_permission_required,
            Snackbar.LENGTH_LONG,
        ).setAction(R.string.allow) {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                    "package:$packageName".toUri(),
                ),
            )
        }.show()
    }

    private fun handleDebugIntent(intent: Intent) {
        if (!BuildConfig.DEBUG) return
        if (!intent.getBooleanExtra("debug_schedule", false)) return
        // Optional sub-minute delay for faster manual QA (default 60 s).
        // Under 60 s intentionally bypasses nextTrigger(): the alarm model has
        // minute precision, so a sub-minute delay through the production path
        // would truncate to second 0, read as past, and roll to tomorrow.
        val delaySecs = intent.getIntExtra("debug_schedule_secs", 60).coerceIn(10, 3600)
        val fireAt = System.currentTimeMillis() + delaySecs * 1000L
        val cal = Calendar.getInstance().apply { timeInMillis = fireAt }
        val alarm = Alarm(
            id = store.nextId(),
            hour = cal.get(Calendar.HOUR_OF_DAY),
            minute = cal.get(Calendar.MINUTE),
            label = "Debug alarm",
            enabled = true,
            // TAP unless --es debug_challenge hold (or another kind) is given.
            challenge = ChallengeKind.parse(intent.getStringExtra("debug_challenge")),
            wakeCheck = intent.getBooleanExtra("debug_wake_check", false),
        )
        store.save(alarm)
        if (delaySecs >= 60) {
            scheduler.schedule(alarm)
        } else {
            scheduler.scheduleAt(alarm, fireAt)
        }
        Toast.makeText(this, "Debug alarm scheduled in $delaySecs s", Toast.LENGTH_LONG).show()
    }

    private fun requestNotificationPermissionIfNeeded() {
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.POST_NOTIFICATIONS,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!granted) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        requestFullScreenIntentPermissionIfNeeded()
    }

    private fun requestFullScreenIntentPermissionIfNeeded() {
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.USE_FULL_SCREEN_INTENT,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!granted) {
            fullScreenPermissionLauncher.launch(Manifest.permission.USE_FULL_SCREEN_INTENT)
        }
    }

    private fun showAlarmDialog(alarm: Alarm?) {
        isNewAlarm = alarm == null
        val initial = alarm ?: run {
            val (hour, minute) = nextTopOfHour(System.currentTimeMillis())
            Alarm(id = 0, hour = hour, minute = minute, challenge = ChallengeKind.HOLD)
        }
        editing = initial
        val db = DialogAlarmBinding.inflate(layoutInflater)
        dialogBinding = db

        db.dialogTime.text = AlarmFormatter.time(initial)
        db.dialogLabel.setText(initial.label)
        db.dialogDate.text = dateLabel(initial)
        db.dialogRepeat.text = AlarmFormatter.repeat(this, initial)
        db.dialogRingtone.text = getString(R.string.ringtone_format, getString(R.string.ringtone), AlarmFormatter.ringtoneTitle(this, initial.ringtone))
        db.dialogChallenge.text = challengeLabel(initial)
        db.dialogEnabled.isChecked = initial.enabled
        db.dialogDelete.visibility = if (alarm == null) android.view.View.GONE else android.view.View.VISIBLE

        db.dialogTime.setOnClickListener {
            val current = editing ?: return@setOnClickListener
            TimePickerDialog(
                this,
                { _, hour, minute ->
                    editing = current.copy(hour = hour, minute = minute)
                    db.dialogTime.text = AlarmFormatter.time(editing!!)
                },
                current.hour,
                current.minute,
                DateFormat.is24HourFormat(this),
            ).show()
        }

        mapOf(
            db.dialogMinus15 to -15,
            db.dialogMinus10 to -10,
            db.dialogMinus5 to -5,
            db.dialogPlus5 to 5,
            db.dialogPlus10 to 10,
            db.dialogPlus15 to 15,
        ).forEach { (button, minutes) ->
            button.setOnClickListener {
                val current = editing ?: return@setOnClickListener
                val cal = Calendar.getInstance().apply {
                    set(Calendar.HOUR_OF_DAY, current.hour)
                    set(Calendar.MINUTE, current.minute)
                    add(Calendar.MINUTE, minutes)
                }
                editing = current.copy(
                    hour = cal.get(Calendar.HOUR_OF_DAY),
                    minute = cal.get(Calendar.MINUTE),
                )
                db.dialogTime.text = AlarmFormatter.time(editing!!)
            }
        }

        db.dialogDate.setOnClickListener {
            val current = editing ?: return@setOnClickListener
            val cal = Calendar.getInstance().apply {
                current.dateMillis?.let { timeInMillis = it }
            }
            DatePickerDialog(
                this,
                { _, year, month, day ->
                    val midnight = Calendar.getInstance().apply {
                        set(year, month, day, 0, 0, 0)
                        set(Calendar.MILLISECOND, 0)
                    }.timeInMillis
                    editing = current.copy(dateMillis = midnight, repeatDays = emptySet())
                    db.dialogDate.text = dateLabel(editing!!)
                    db.dialogRepeat.text = AlarmFormatter.repeat(this, editing!!)
                },
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH),
                cal.get(Calendar.DAY_OF_MONTH),
            ).apply {
                setButton(DialogInterface.BUTTON_NEGATIVE, getString(R.string.clear)) { _, _ ->
                    editing = current.copy(dateMillis = null)
                    db.dialogDate.text = dateLabel(editing!!)
                    db.dialogRepeat.text = AlarmFormatter.repeat(this@MainActivity, editing!!)
                }
            }.show()
        }

        db.dialogRepeat.setOnClickListener {
            val base = editing ?: return@setOnClickListener
            val options = arrayOf(
                getString(R.string.once),
                getString(R.string.daily),
                getString(R.string.weekdays),
                getString(R.string.weekends),
                getString(R.string.monthly),
                getString(R.string.choose_days),
            )
            var pending: Alarm? = null
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.repeat)
                .setSingleChoiceItems(options, repeatModeIndex(base)) { dialog, which ->
                    when (which) {
                        0 -> pending = base.copy(
                            repeatDays = emptySet(),
                            monthlyDay = null,
                            dateMillis = null,
                        )
                        1 -> pending = base.copy(
                            repeatDays = AlarmFormatter.DAY_NAMES.toSet(),
                            monthlyDay = null,
                            dateMillis = null,
                        )
                        2 -> pending = base.copy(
                            repeatDays = AlarmFormatter.DAY_NAMES.take(5).toSet(),
                            monthlyDay = null,
                            dateMillis = null,
                        )
                        3 -> pending = base.copy(
                            repeatDays = setOf(Calendar.SATURDAY, Calendar.SUNDAY),
                            monthlyDay = null,
                            dateMillis = null,
                        )
                        4 -> {
                            dialog.dismiss()
                            showMonthlyDayPicker(base)
                        }
                        5 -> {
                            dialog.dismiss()
                            showWeeklyDaysPicker(base)
                        }
                    }
                }
                .setPositiveButton(R.string.save) { _, _ ->
                    pending?.let { editing = it }
                }
                .setNegativeButton(R.string.cancel, null)
                .setOnDismissListener {
                    val result = editing ?: base
                    db.dialogRepeat.text = AlarmFormatter.repeat(this, result)
                    db.dialogDate.text = dateLabel(result)
                }
                .show()
        }

        db.dialogRingtone.setOnClickListener {
            val current = editing ?: return@setOnClickListener
            val uri = current.ringtone
                .takeIf { it.isNotBlank() && it != RingtoneService.RINGTONE_SILENT }
                ?.let { it.toUri() }
            val picker = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
                putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_ALARM)
                putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
                putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, true)
                putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, uri)
            }
            ringtoneLauncher.launch(picker)
        }

        db.dialogChallenge.setOnClickListener {
            val current = editing ?: return@setOnClickListener
            val kinds = ChallengeKind.entries
            // Wake Check is on top of any kind: a checkbox under the list,
            // applied as soon as it is ticked.
            val wakeCheckRow = layoutInflater.inflate(R.layout.dialog_wake_check, null)
            val wakeCheck = wakeCheckRow.findViewById<CheckBox>(R.id.wake_check)
            wakeCheck.isChecked = current.wakeCheck
            wakeCheck.setOnCheckedChangeListener { _, checked ->
                editing = (editing ?: current).copy(wakeCheck = checked)
                db.dialogChallenge.text = challengeLabel(editing!!)
            }
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dismiss)
                .setSingleChoiceItems(kinds.map { it.title }.toTypedArray(), kinds.indexOf(current.challenge)) { list, which ->
                    editing = (editing ?: current).copy(challenge = kinds[which])
                    db.dialogChallenge.text = challengeLabel(editing!!)
                    list.dismiss()
                }
                .setView(wakeCheckRow)
                .show()
        }

        db.dialogDelete.setOnClickListener {
            val current = editing ?: return@setOnClickListener
            if (openIfInOccurrence(current.id)) {
                dialog?.dismiss()
                return@setOnClickListener
            }
            Occurrences.end(this, current.id)
            scheduler.cancel(current)
            store.delete(current.id)
            EventLog.log(this, EventType.DELETED, current.id, current.label)
            refreshList()
            dialog?.dismiss()
        }

        // Test Ring: the Alarm as edited right now, saved or not.
        db.dialogTest.setOnClickListener {
            val current = editing ?: return@setOnClickListener
            val alarm = current.copy(label = db.dialogLabel.text?.toString()?.trim().orEmpty())
            if (Occurrences.testRing(this, alarm)) {
                startActivity(AlarmActivity.testIntent(this, alarm))
            } else {
                Toast.makeText(this, R.string.test_refused, Toast.LENGTH_LONG).show()
            }
        }

        db.dialogSave.setOnClickListener {
            saveDialog()
            dialog?.dismiss()
        }
        db.dialogCancel.setOnClickListener {
            dialog?.dismiss()
        }

        dialog = MaterialAlertDialogBuilder(this)
            .setTitle(if (isNewAlarm) R.string.new_alarm else R.string.edit_alarm)
            .setView(db.root)
            .setOnDismissListener {
                dialogBinding = null
                editing = null
                isNewAlarm = false
            }
            .show()
    }

    private fun challengeLabel(alarm: Alarm): String = getString(
        if (alarm.wakeCheck) R.string.dismiss_challenge_wake_check_format else R.string.dismiss_challenge_format,
        alarm.challenge.title,
    )

    private fun repeatModeIndex(alarm: Alarm): Int = when {
        alarm.monthlyDay != null -> 4
        alarm.repeatDays.isEmpty() -> 0
        alarm.repeatDays.containsAll(AlarmFormatter.DAY_NAMES.toList()) -> 1
        alarm.repeatDays == AlarmFormatter.DAY_NAMES.take(5).toSet() -> 2
        alarm.repeatDays == setOf(Calendar.SATURDAY, Calendar.SUNDAY) -> 3
        else -> 5
    }

    private fun showWeeklyDaysPicker(alarm: Alarm) {
        val initial = editing ?: alarm
        val checked = BooleanArray(AlarmFormatter.DAY_NAMES.size) { i ->
            AlarmFormatter.DAY_NAMES[i] in initial.repeatDays
        }
        var pendingDays: Set<Int>? = null
        var pendingDate: Long? = initial.dateMillis
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.repeat)
            .setMultiChoiceItems(AlarmFormatter.DAY_SHORT, checked) { _, which, isChecked ->
                val newDays = (pendingDays ?: initial.repeatDays).toMutableSet()
                if (isChecked) newDays.add(AlarmFormatter.DAY_NAMES[which])
                else newDays.remove(AlarmFormatter.DAY_NAMES[which])
                pendingDays = newDays
                pendingDate = if (newDays.isEmpty()) initial.dateMillis else null
            }
            .setPositiveButton(R.string.save) { _, _ ->
                val finalDays = pendingDays ?: initial.repeatDays
                editing = initial.copy(
                    repeatDays = finalDays,
                    monthlyDay = null,
                    // A confirmed day set is a repeating alarm: drop any date
                    // even when the list was never touched (Save-without-touch
                    // from a date alarm must not preserve an illegal
                    // date+repeat combo).
                    dateMillis = if (finalDays.isEmpty()) pendingDate else null,
                )
            }
            .setNegativeButton(R.string.cancel, null)
            .setOnDismissListener {
                val result = editing ?: alarm
                dialogBinding?.dialogRepeat?.text = AlarmFormatter.repeat(this, result)
                dialogBinding?.dialogDate?.text = dateLabel(result)
            }
            .show()
    }

    private fun showMonthlyDayPicker(alarm: Alarm) {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val input = com.google.android.material.textfield.TextInputEditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(
                String.format(
                    java.util.Locale.getDefault(),
                    "%d",
                    alarm.monthlyDay ?: Calendar.getInstance().get(Calendar.DAY_OF_MONTH),
                ),
            )
            selectAll()
        }
        val layout = com.google.android.material.textfield.TextInputLayout(this).apply {
            setHint(R.string.monthly_day)
            addView(input)
            setPadding(pad, pad, pad, pad)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.monthly_day)
            .setView(layout)
            .setPositiveButton(R.string.save) { _, _ ->
                val day = input.text.toString().toIntOrNull()?.coerceIn(1, 31) ?: 1
                editing = (editing ?: alarm).copy(
                    repeatDays = emptySet(),
                    monthlyDay = day,
                    dateMillis = null,
                )
                dialogBinding?.dialogRepeat?.text = AlarmFormatter.repeat(this, editing!!)
                dialogBinding?.dialogDate?.text = dateLabel(editing!!)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun saveDialog() {
        val db = dialogBinding ?: return
        val current = editing ?: return
        if (!isNewAlarm && openIfInOccurrence(current.id)) return
        // The Skip comes from the store, not from the dialog's copy: it may
        // have been set or undone while the dialog was open.
        val stored = if (isNewAlarm) null else store.get(current.id)
        var updated = current.copy(
            id = if (isNewAlarm) store.nextId() else current.id,
            label = db.dialogLabel.text?.toString()?.trim().orEmpty(),
            enabled = db.dialogEnabled.isChecked,
            skippedTrigger = stored?.skippedTrigger,
        ).dropSkipIfRescheduled(stored)
        // Date wins over repeat: never persist a combined payload.
        if (updated.dateMillis != null) {
            updated = updated.copy(repeatDays = emptySet(), monthlyDay = null)
        }
        // Safety net: unreachable during an Occurrence (refused above).
        if (!isNewAlarm) Occurrences.end(this, updated.id)
        scheduler.cancel(updated)
        if (updated.enabled) {
            val trigger = scheduler.nextTrigger(updated)
            if (trigger != null) {
                store.save(updated)
                scheduler.schedule(updated)
                Toast.makeText(
                    this,
                    getString(R.string.will_ring_in, timeUntil(trigger)),
                    Toast.LENGTH_LONG,
                ).show()
                warnIfAlarmVolumeZero()
            } else {
                updated = updated.copy(enabled = false)
                store.save(updated)
                EventLog.log(this, EventType.DISABLED, updated.id, updated.label, "Will never ring")
                Toast.makeText(this, R.string.alarm_will_never_ring, Toast.LENGTH_LONG).show()
            }
        } else {
            store.save(updated)
            EventLog.log(this, EventType.DISABLED, updated.id, updated.label)
            Toast.makeText(this, R.string.alarm_saved, Toast.LENGTH_SHORT).show()
        }
        refreshList()
    }

    internal fun timeUntil(triggerMillis: Long): String =
        formatTimeUntil(((triggerMillis - System.currentTimeMillis()) / 60_000L).coerceAtLeast(1))

    internal fun nextTopOfHour(baseMillis: Long): Pair<Int, Int> {
        val cal = Calendar.getInstance().apply {
            timeInMillis = baseMillis
            add(Calendar.MINUTE, 5)
            if (get(Calendar.MINUTE) != 0) add(Calendar.HOUR_OF_DAY, 1)
            set(Calendar.MINUTE, 0)
        }
        return cal.get(Calendar.HOUR_OF_DAY) to 0
    }

    internal fun formatTimeUntil(totalMinutes: Long): String {
        val weeks = totalMinutes / (7 * 24 * 60)
        val days = (totalMinutes % (7 * 24 * 60)) / (24 * 60)
        val hours = (totalMinutes % (24 * 60)) / 60
        val minutes = totalMinutes % 60
        return when {
            weeks > 0 -> getString(R.string.weeks_days, weeks, days)
            days > 0 -> getString(R.string.days_hours, days, hours)
            hours > 0 -> getString(R.string.hours_minutes, hours, minutes)
            else -> getString(R.string.minutes_only, minutes)
        }
    }

    private fun dateLabel(alarm: Alarm): String =
        getString(
            R.string.date_format,
            getString(R.string.date),
            alarm.dateMillis?.let { AlarmFormatter.date(it) }
                ?: getString(R.string.date_none),
        )

    private fun ringtoneLabel(): String {
        val current = editing ?: return getString(R.string.ringtone)
        return getString(R.string.ringtone_format, getString(R.string.ringtone), AlarmFormatter.ringtoneTitle(this, current.ringtone))
    }

}
