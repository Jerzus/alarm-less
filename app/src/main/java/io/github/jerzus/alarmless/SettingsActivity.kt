package io.github.jerzus.alarmless

import android.content.Intent
import android.media.RingtoneManager
import android.net.Uri
import android.os.Bundle
import android.widget.NumberPicker
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.jerzus.alarmless.databinding.ActivitySettingsBinding
import java.util.Locale

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var store: AlarmStore

    private val exportLauncher = registerForActivityResult(        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val json = AlarmExport.export(store.all()).toString(2)
        runCatching {
            contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(json) }
        }.onFailure {
            Toast.makeText(this, R.string.export_error, Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        Toast.makeText(this, R.string.export_done, Toast.LENGTH_SHORT).show()
    }

    private val timerSoundLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val uri = result.data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI, Uri::class.java)
        store.setTimerSound(uri?.toString().orEmpty())
        updateValues()
    }

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val content = runCatching {
            contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        }.getOrNull()
        val alarms = content?.let { AlarmExport.import(it) }
        if (alarms == null) {
            Toast.makeText(this, R.string.import_error, Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.import_title)
            .setMessage(resources.getQuantityString(R.plurals.import_confirm, alarms.size, alarms.size))
            .setPositiveButton(R.string.save) { _, _ -> applyImport(alarms) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyAppAccent()
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        store = AlarmStore(this)

        binding.toolbar.setNavigationOnClickListener { finish() }

        binding.snoozeRow.setOnClickListener { showSnoozeDialog() }
        binding.snoozeLimitRow.setOnClickListener { showSnoozeLimitDialog() }
        binding.challengeDifficultyRow.setOnClickListener { showChallengeDifficultyDialog() }
        binding.wakeCheckDelayRow.setOnClickListener {
            showPicker(R.string.wake_check_delay, 1..30, store.wakeCheckDelayMinutes(), store::setWakeCheckDelayMinutes) {
                getString(R.string.minutes_format, it)
            }
        }
        binding.wakeCheckAnswerRow.setOnClickListener {
            showPicker(R.string.wake_check_answer, 1..30, store.wakeCheckAnswerMinutes(), store::setWakeCheckAnswerMinutes) {
                getString(R.string.minutes_format, it)
            }
        }
        binding.timerSoundRow.setOnClickListener {
            // No Silent: a Timer that makes no sound is no Timer.
            timerSoundLauncher.launch(
                Intent(RingtoneManager.ACTION_RINGTONE_PICKER)
                    .putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_ALARM)
                    .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
                    .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
                    .putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, store.timerSound().ifBlank { null }?.toUri()),
            )
        }
        binding.appAccentRow.setOnClickListener { showAppAccentDialog() }
        // Both apply to every placed widget; the store setters redraw them.
        binding.widgetAccentRow.setOnClickListener {
            showChoice(R.string.widget_accent, Accent.entries, store.widgetAccent(), store::setWidgetAccent)
        }
        binding.widgetOpacityRow.setOnClickListener {
            showPicker(R.string.widget_opacity, 0..10, store.widgetOpacity() / 10, { store.setWidgetOpacity(it * 10) }) {
                getString(R.string.percent_format, it * 10)
            }
        }
        updateValues()

        binding.exportRow.setOnClickListener { exportLauncher.launch(AlarmExport.fileName()) }
        binding.importRow.setOnClickListener {
            if (!refusedDuringOccurrence()) importLauncher.launch(arrayOf("*/*"))
        }
        binding.removeInactiveRow.setOnClickListener {
            if (refusedDuringOccurrence()) return@setOnClickListener
            val inactive = store.all().filter {
                !it.enabled || AlarmScheduler(this).nextTrigger(it) == null
            }
            if (inactive.isEmpty()) {
                Toast.makeText(this, R.string.no_inactive_alarms, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.remove_inactive_alarms)
                .setMessage(resources.getQuantityString(R.plurals.remove_inactive_confirm, inactive.size, inactive.size))
                .setPositiveButton(R.string.delete) { _, _ -> removeInactive(inactive) }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }

        binding.eventLogRow.setOnClickListener {
            startActivity(Intent(this, EventLogActivity::class.java))
        }

        binding.versionValue.text = getString(
            R.string.version_format,
            BuildConfig.VERSION_NAME,
            BuildConfig.VERSION_CODE,
        )
    }

    /** Import and Remove inactive would end Occurrences without a Dismiss. Also
     * checked when applying, in case an alarm started Ringing in between. */
    private fun refusedDuringOccurrence(): Boolean {
        if (store.occurrences().isEmpty()) return false
        Toast.makeText(this, R.string.refused_during_occurrence, Toast.LENGTH_SHORT).show()
        return true
    }

    internal fun applyImport(alarms: List<Alarm>) {
        if (refusedDuringOccurrence()) return
        val scheduler = AlarmScheduler(this)
        store.all().forEach {
            Occurrences.end(this, it.id)
            scheduler.cancel(it)
        }
        val imported = store.importAll(alarms)
        imported.filter { it.enabled }.forEach { scheduler.schedule(it) }
        EventLog.log(this, EventType.IMPORTED, details = "${imported.size} alarms")
        Toast.makeText(this, resources.getQuantityString(R.plurals.import_done, imported.size, imported.size), Toast.LENGTH_SHORT).show()
    }

    internal fun removeInactive(inactive: List<Alarm>) {
        if (refusedDuringOccurrence()) return
        val scheduler = AlarmScheduler(this)
        inactive.forEach {
            Occurrences.end(this, it.id)
            scheduler.cancel(it)
        }
        store.deleteAll(inactive.map { it.id }.toSet())
        EventLog.log(this, EventType.DELETED, details = "${inactive.size} inactive alarms removed")
        Toast.makeText(this, resources.getQuantityString(R.plurals.remove_inactive_done, inactive.size, inactive.size), Toast.LENGTH_SHORT).show()
    }

    private fun updateValues() {
        binding.snoozeValue.text = getString(R.string.minutes_format, store.snoozeMinutes())
        binding.snoozeLimitValue.text = String.format(Locale.getDefault(), "%d", store.snoozeLimit())
        binding.challengeDifficultyValue.text = store.challengeDifficulty().title
        binding.wakeCheckDelayValue.text = getString(R.string.minutes_format, store.wakeCheckDelayMinutes())
        binding.wakeCheckAnswerValue.text = getString(R.string.minutes_format, store.wakeCheckAnswerMinutes())
        binding.timerSoundValue.text = AlarmFormatter.ringtoneTitle(this, store.timerSound())
        binding.appAccentValue.text = store.appAccent().title
        binding.widgetAccentValue.text = store.widgetAccent().title
        binding.widgetOpacityValue.text = getString(R.string.percent_format, store.widgetOpacity())
    }

    private fun showChallengeDifficultyDialog() =
        showChoice(R.string.challenge_difficulty, ChallengeDifficulty.entries, store.challengeDifficulty(), store::setChallengeDifficulty)

    // Every screen opened from here on is drawn with the new Accent; this one
    // is redrawn now, MainActivity when the user returns to it.
    private fun showAppAccentDialog() =
        showChoice(R.string.app_accent, Accent.entries, store.appAccent()) {
            store.setAppAccent(it)
            recreate()
        }

    private fun <T : Enum<T>> showChoice(@StringRes title: Int, entries: List<T>, current: T, save: (T) -> Unit) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setSingleChoiceItems(entries.map { it.title }.toTypedArray(), entries.indexOf(current)) { list, which ->
                save(entries[which])
                updateValues()
                list.dismiss()
            }
            .show()
    }

    private fun showSnoozeDialog() =
        showPicker(R.string.snooze_duration, 1..60, store.snoozeMinutes(), store::setSnoozeMinutes) {
            getString(R.string.minutes_format, it)
        }

    private fun showSnoozeLimitDialog() =
        showPicker(R.string.snooze_limit, 0..10, store.snoozeLimit(), store::setSnoozeLimit) { it.toString() }

    private fun showPicker(
        @StringRes title: Int,
        range: IntRange,
        current: Int,
        save: (Int) -> Unit,
        label: (Int) -> String,
    ) {
        val picker = NumberPicker(this).apply {
            minValue = range.first
            maxValue = range.last
            wrapSelectorWheel = false
            value = current.coerceIn(range)
            displayedValues = range.map(label).toTypedArray()
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(picker)
            .setPositiveButton(R.string.save) { _, _ ->
                save(picker.value)
                updateValues()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}
