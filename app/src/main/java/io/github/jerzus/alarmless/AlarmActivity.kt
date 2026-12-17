package io.github.jerzus.alarmless

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatEditText
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.progressindicator.LinearProgressIndicator
import io.github.jerzus.alarmless.databinding.ActivityAlarmBinding
import kotlin.random.Random

class AlarmActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAlarmBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        applyAppAccent()
        super.onCreate(savedInstanceState)
        binding = ActivityAlarmBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Keep the buttons clear of the navigation bar and the answer clear of
        // the keyboard: edge-to-edge (targetSdk 35+) no longer resizes the
        // window for it. A margin, not padding, so the ScrollView shrinks and
        // scrolls the focused answer into view by itself.
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            view.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = insets.getInsets(
                    WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.ime(),
                ).bottom
            }
            insets
        }

        val store = AlarmStore(this)
        // A Test Ring brings its Alarm, as edited, in the intent.
        val test = RingtoneService.testAlarm(intent)
        if (test != null) return showTestRing(test, store.challengeDifficulty())

        val id = intent.getLongExtra(AlarmScheduler.EXTRA_ALARM_ID, -1)
        val alarm = store.get(id)
        // No Occurrence: it was already Dismissed or ended, nothing to act on.
        val occurrence = store.occurrence(id)
        if (alarm == null || occurrence == null) {
            finish()
            return
        }

        showAlarm(alarm)
        if (occurrence.snoozedUntil != null) followStore(id, occurrence.wakeCheck)
        if (occurrence.wakeCheck != null) return showWakeCheck(id, occurrence)
        showDismissArea(alarm, store.challengeDifficulty(), ringing = occurrence.snoozedUntil == null) { dismiss(id) }

        if (occurrence.snoozedUntil != null) {
            // Opened from the alarm list while snoozed: nothing plays, Dismiss
            // ends the Occurrence and cancels the re-ring. Back just leaves.
            binding.status.text = AlarmFormatter.status(this, occurrence)
            binding.status.visibility = View.VISIBLE
            binding.snooze.visibility = View.GONE
            return
        }

        // Snooze is held like Hold, so a half-asleep tap cannot snooze.
        val snoozesLeft = Occurrences.snoozesLeft(this, id)
        if (snoozesLeft > 0) {
            binding.snooze.text = getString(R.string.snooze_left, snoozesLeft)
            hold(binding.snooze, binding.snoozeProgress) { snooze(id) }
        } else {
            binding.snooze.visibility = View.GONE
        }

        // Back does nothing while Ringing: only Snooze or Dismiss ends it.
        onBackPressedDispatcher.addCallback(this) { }

        Occurrences.startService(this, alarm)
    }

    private fun showAlarm(alarm: Alarm) {
        binding.label.text = alarm.label.ifBlank { getString(R.string.app_name) }
        binding.time.text = AlarmFormatter.time(alarm)
        binding.repeat.text = if (alarm.id == Timer.ID) "" else AlarmFormatter.repeat(this, alarm)
    }

    /** The dismiss area, drawn by the Alarm's Dismiss Challenge; the same
     * while snoozed and for a Test Ring. [done] runs once it is solved.
     * Type and Math first show the Hold button; holding it shows the prompt.
     * Adding a kind: one enum entry, one branch here. */
    private fun showDismissArea(alarm: Alarm, difficulty: ChallengeDifficulty, ringing: Boolean, done: () -> Unit) {
        when (alarm.challenge) {
            ChallengeKind.TAP -> binding.dismiss.setOnClickListener { done() }
            ChallengeKind.HOLD -> holdToDismiss(done)
            ChallengeKind.TYPE -> holdToDismiss {
                answerToDismiss(typePrompt(difficulty, Random.Default), numeric = false, ringing, done)
            }
            ChallengeKind.MATH -> holdToDismiss {
                answerToDismiss(mathPrompt(difficulty, Random.Default), numeric = true, ringing, done)
            }
        }
    }

    /** Test Ring: the Alarm's real challenge, but no Occurrence behind it.
     * No Snooze; solving it or Back ends it. [Occurrences.testRing] already
     * started the sound, so a rebuilt screen (rotation) starts nothing. */
    private fun showTestRing(alarm: Alarm, difficulty: ChallengeDifficulty) {
        val end = {
            Occurrences.stopTestRing(this)
            finish()
        }
        showAlarm(alarm)
        binding.status.setText(R.string.test_ring)
        binding.status.visibility = View.VISIBLE
        binding.snooze.visibility = View.GONE
        showDismissArea(alarm, difficulty, ringing = true, end)
        onBackPressedDispatcher.addCallback(this) { end() }
    }

    /** Wake Check: while waiting for it, only its time; once shown, one
     * button. Back leaves either way: no answer rings again. */
    private fun showWakeCheck(id: Long, occurrence: Occurrence) {
        binding.status.text = AlarmFormatter.status(this, occurrence)
        binding.status.visibility = View.VISIBLE
        binding.snooze.visibility = View.GONE
        if (occurrence.wakeCheck == WakeCheck.WAITING) {
            binding.dismiss.visibility = View.GONE
            return
        }
        binding.dismiss.setText(R.string.im_awake)
        // Too late (it rings again): redraw as the Ringing screen.
        binding.dismiss.setOnClickListener { if (Occurrences.awake(this, id)) finish() else recreate() }
    }

    /** Snoozed or in a Wake Check: with this screen in front, Android shows
     * the next ring (or the Wake Check) as a heads-up and does not hand its
     * full-screen intent to this screen. Follow the store instead: redraw
     * once the alarm rings, its Wake Check [step] changes, or it ends. */
    private fun followStore(id: Long, step: WakeCheck?) {
        val follow = object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed) return
                val now = AlarmStore(this@AlarmActivity).occurrence(id)
                if (now == null || now.snoozedUntil == null || now.wakeCheck != step) return recreate()
                binding.root.postDelayed(this, FOLLOW_MS)
            }
        }
        binding.root.postDelayed(follow, FOLLOW_MS)
    }

    /** singleTask: a ring (or a row tap) while this screen is open arrives
     * here; rebuild the screen for that alarm and its current state. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        recreate()
    }

    /** Volume keys must not silence the alarm by accident. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        event.keyCode in VOLUME_KEYS || super.dispatchKeyEvent(event)

    private fun snooze(id: Long) {
        if (Occurrences.snooze(this, id)) finish()
    }

    /** Same call as the notification action (via AlarmReceiver), made
     * in-process: this activity is already in the foreground. */
    private fun dismiss(id: Long) {
        Occurrences.dismiss(this, id)
        finish()
    }

    /** Hold: [done] once the Dismiss button has stayed pressed for [HOLD_MS]. */
    private fun holdToDismiss(done: () -> Unit) {
        binding.dismiss.setText(R.string.hold_to_dismiss)
        hold(binding.dismiss, binding.holdProgress, done)
    }

    /** [done] once [button] has stayed pressed for [HOLD_MS], [progress]
     * filling meanwhile; releasing early resets, a tap does nothing. Timed on
     * the clock, not an animator, so a phone with animations switched off
     * cannot turn it into a tap. */
    @SuppressLint("ClickableViewAccessibility")
    private fun hold(button: View, progress: LinearProgressIndicator, done: () -> Unit) {
        progress.max = HOLD_MS.toInt()
        progress.visibility = View.VISIBLE
        var downAt = 0L
        val tick = object : Runnable {
            override fun run() {
                if (isDestroyed) return // recreated for another ring meanwhile
                val held = SystemClock.uptimeMillis() - downAt
                if (held >= HOLD_MS) return done()
                progress.progress = held.toInt()
                button.postDelayed(this, HOLD_TICK_MS)
            }
        }
        button.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downAt = SystemClock.uptimeMillis()
                    button.removeCallbacks(tick)
                    button.postDelayed(tick, HOLD_TICK_MS)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    button.removeCallbacks(tick)
                    progress.progress = 0
                }
            }
            false // the button still draws its pressed state
        }
    }

    /** Type and Math, once the Hold button was held: the Dismiss button
     * submits the answer, as does the keyboard's done key. Wrong clears the
     * input and keeps the prompt; right runs [done]. While Ringing, showing
     * the prompt and each touch or keystroke here make [RingtoneService] go
     * quiet for a while. */
    @SuppressLint("ClickableViewAccessibility")
    private fun answerToDismiss(prompt: Prompt, numeric: Boolean, ringing: Boolean, done: () -> Unit) {
        val input = binding.answer
        binding.holdProgress.visibility = View.GONE
        binding.dismiss.setText(R.string.dismiss)
        // No more holding. The finger that held is still down: its release
        // submits the empty answer once, which only clears the empty field.
        binding.dismiss.setOnTouchListener(null)
        binding.prompt.text = prompt.text
        binding.prompt.visibility = View.VISIBLE
        input.visibility = View.VISIBLE
        input.inputType = if (numeric) {
            InputType.TYPE_CLASS_NUMBER
        } else {
            // Visible-password is what keyboards honour to show no suggestions.
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        // No paste or drop: the answer has to be typed.
        // A keyboard's own clipboard chip commits plain text, which
        // no API tells apart from typing, so that one still gets through.
        input.setOnReceiveContentListener(arrayOf("text/*")) { _, _ -> null }
        fun submit() {
            if (prompt.accepts(input.text.toString())) done() else input.text?.clear()
        }
        binding.dismiss.setOnClickListener { submit() }
        input.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) submit()
            action == EditorInfo.IME_ACTION_DONE
        }
        if (!ringing) return // snoozed: nothing plays, nothing to quieten
        Occurrences.quiet(this)
        val quiet = View.OnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) Occurrences.quiet(this)
            false
        }
        listOf(binding.prompt, input, binding.dismiss).forEach { it.setOnTouchListener(quiet) }
        input.doAfterTextChanged { Occurrences.quiet(this) }
    }

    companion object {
        /** How long Hold must stay pressed. */
        const val HOLD_MS = 2_000L
        private const val HOLD_TICK_MS = 50L
        private const val FOLLOW_MS = 1_000L

        private val VOLUME_KEYS = setOf(
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_VOLUME_MUTE,
        )

        fun intent(context: Context, alarmId: Long): Intent =
            Intent(context, AlarmActivity::class.java)
                .putExtra(AlarmScheduler.EXTRA_ALARM_ID, alarmId)

        /** Its own action keeps its notification PendingIntent apart from the real one. */
        fun testIntent(context: Context, alarm: Alarm): Intent =
            Intent(context, AlarmActivity::class.java)
                .setAction(ACTION_TEST_RING)
                .putExtra(RingtoneService.EXTRA_TEST_ALARM, alarm.toJson().toString())

        private const val ACTION_TEST_RING = "io.github.jerzus.alarmless.ACTION_TEST_RING"
    }
}

/** The Type/Math answer field, never offered to autofill: password managers
 * read its visible-password input type as a password and asked to save the
 * answer. `importantForAutofill="no"` is not enough, since Android 14+ may
 * still autofill unimportant text fields; a view whose type is NONE never is. */
class AnswerField(context: Context, attrs: AttributeSet?) : AppCompatEditText(context, attrs) {
    override fun getAutofillType() = AUTOFILL_TYPE_NONE
}
