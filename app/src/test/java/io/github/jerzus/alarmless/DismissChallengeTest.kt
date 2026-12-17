package io.github.jerzus.alarmless

import android.app.AlarmManager
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.time.Duration

internal fun touch(view: View, action: Int) {
    val now = SystemClock.uptimeMillis()
    view.dispatchTouchEvent(MotionEvent.obtain(now, now, action, 10f, 10f, 0))
}

/** Presses [view] and keeps it pressed for [ms]. */
internal fun hold(view: View, ms: Long = AlarmActivity.HOLD_MS) {
    touch(view, MotionEvent.ACTION_DOWN)
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
}

/** The Dismiss Challenge: choosing it per Alarm, and solving it on the alarm screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DismissChallengeTest {

    private lateinit var context: Application
    private lateinit var store: AlarmStore

    private val alarmManager
        get() = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        store = AlarmStore(context)
        AlarmReceiver.resetForTest()
        context.createDeviceProtectedStorageContext().getSharedPreferences("alarmless", Context.MODE_PRIVATE).edit().clear().commit()
        runBlocking { EventLog.clear(context) }
        shadowOf(alarmManager).scheduledAlarms.toList().forEach { alarmManager.cancel(it.operation!!) }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun idleFor(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun ringing(challenge: ChallengeKind): AlarmActivity {
        val alarm = Alarm(1, 8, 0, label = "Morning", ringtone = RingtoneService.RINGTONE_SILENT, challenge = challenge)
        store.save(alarm)
        Occurrences.ring(context, alarm, isSnooze = false)
        idle()
        return Robolectric.buildActivity(AlarmActivity::class.java, AlarmActivity.intent(context, 1L)).setup().get()
    }

    private fun progress(activity: AlarmActivity) =
        activity.findViewById<LinearProgressIndicator>(R.id.hold_progress).progress

    // --- Edit dialog ---

    private fun openDialog(activity: MainActivity, tapRow: Boolean) {
        if (tapRow) {
            val recycler = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.recycler)
            recycler.measure(0, 0)
            recycler.layout(0, 0, 1000, 2000)
            recycler.findViewHolderForAdapterPosition(0)!!.itemView.performClick()
        } else {
            activity.findViewById<View>(R.id.fab).performClick()
        }
        idle()
    }

    private fun saveDialog() {
        ShadowDialog.getShownDialogs().last { it.findViewById<View>(R.id.dialog_save) != null }
            .findViewById<Button>(R.id.dialog_save).performClick()
        idle()
    }

    @Test
    fun newAlarmFromTheDialogIsHold() {
        val activity = Robolectric.buildActivity(MainActivity::class.java, Intent()).setup().get()
        openDialog(activity, tapRow = false)
        assertEquals("Dismiss: Hold",
            ShadowDialog.getLatestDialog()!!.findViewById<Button>(R.id.dialog_challenge).text.toString())
        saveDialog()
        assertEquals(ChallengeKind.HOLD, store.all().single().challenge)
    }

    @Test
    fun editedOldAlarmKeepsItsKind() {
        store.save(Alarm(1, 8, 0, enabled = false))
        val activity = Robolectric.buildActivity(MainActivity::class.java, Intent()).setup().get()
        openDialog(activity, tapRow = true)
        assertEquals("Dismiss: Tap",
            ShadowDialog.getLatestDialog()!!.findViewById<Button>(R.id.dialog_challenge).text.toString())
        saveDialog()
        assertEquals(ChallengeKind.TAP, store.get(1)!!.challenge)
    }

    @Test
    fun dismissRowListsTheKindsAndSetsTheChosenOne() {
        store.save(Alarm(1, 8, 0, enabled = false))
        val activity = Robolectric.buildActivity(MainActivity::class.java, Intent()).setup().get()
        openDialog(activity, tapRow = true)
        ShadowDialog.getLatestDialog()!!.findViewById<Button>(R.id.dialog_challenge).performClick()
        idle()
        val list = ShadowDialog.getLatestDialog()!!.findViewById<ListView>(androidx.appcompat.R.id.select_dialog_listview)
        val titles = (0 until list.adapter.count).map { list.adapter.getItem(it).toString() }
        assertEquals(listOf("Tap", "Hold", "Type", "Math"), titles)
        shadowOf(list).performItemClick(ChallengeKind.HOLD.ordinal)
        idle()
        saveDialog()
        assertEquals(ChallengeKind.HOLD, store.get(1)!!.challenge)
    }

    @Test
    fun challengeDifficultyIsOneSettingDefaultMedium() {
        assertEquals(ChallengeDifficulty.MEDIUM, store.challengeDifficulty())
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).setup().get()
        assertEquals("Medium", activity.findViewById<TextView>(R.id.challengeDifficultyValue).text.toString())
        activity.findViewById<View>(R.id.challengeDifficultyRow).performClick()
        idle()
        val list = ShadowDialog.getLatestDialog()!!.findViewById<ListView>(androidx.appcompat.R.id.select_dialog_listview)
        shadowOf(list).performItemClick(ChallengeDifficulty.HARD.ordinal)
        idle()
        assertEquals(ChallengeDifficulty.HARD, store.challengeDifficulty())
        assertEquals("Hard", activity.findViewById<TextView>(R.id.challengeDifficultyValue).text.toString())
    }

    // --- Alarm screen ---

    @Test
    fun holdReleasedEarlyKeepsRingingAndResetsProgress() {
        val activity = ringing(ChallengeKind.HOLD)
        val button = activity.findViewById<Button>(R.id.dismiss)
        assertEquals(context.getString(R.string.hold_to_dismiss), button.text.toString())
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.hold_progress).visibility)

        touch(button, MotionEvent.ACTION_DOWN)
        idleFor(1_900)
        assertTrue("progress shows while pressed", progress(activity) > 0)
        touch(button, MotionEvent.ACTION_UP)
        idle()

        assertEquals(Occurrence(), store.occurrence(1))
        assertEquals(0, progress(activity))
        assertFalse(activity.isFinishing)
        // Nothing left running from the released press.
        idleFor(5_000)
        assertNotNull(store.occurrence(1))
        assertInvariant(context)
    }

    @Test
    fun holdForTwoSecondsDismisses() {
        val activity = ringing(ChallengeKind.HOLD)
        touch(activity.findViewById(R.id.dismiss), MotionEvent.ACTION_DOWN)
        idleFor(AlarmActivity.HOLD_MS)
        assertNull(store.occurrence(1))
        assertTrue(activity.isFinishing)
    }

    @Test
    fun holdIgnoresATap() {
        val activity = ringing(ChallengeKind.HOLD)
        activity.findViewById<Button>(R.id.dismiss).performClick()
        idle()
        assertNotNull(store.occurrence(1))
        assertFalse(activity.isFinishing)
    }

    @Test
    fun tapShowsNoProgressAndDismissesOnPress() {
        val activity = ringing(ChallengeKind.TAP)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.hold_progress).visibility)
        activity.findViewById<Button>(R.id.dismiss).performClick()
        idle()
        assertNull(store.occurrence(1))
    }

    @Test
    fun snoozedOccurrenceUsesTheSameHold() {
        ringing(ChallengeKind.HOLD).finish()
        Occurrences.snooze(context, 1)
        val activity = Robolectric.buildActivity(AlarmActivity::class.java, AlarmActivity.intent(context, 1L)).setup().get()
        val button = activity.findViewById<Button>(R.id.dismiss)
        button.performClick()
        idle()
        assertNotNull(store.occurrence(1))
        touch(button, MotionEvent.ACTION_DOWN)
        idleFor(AlarmActivity.HOLD_MS)
        assertNull(store.occurrence(1))
    }

    // --- Type and Math ---

    private fun prompt(activity: AlarmActivity) = activity.findViewById<TextView>(R.id.prompt).text.toString()
    private fun answer(activity: AlarmActivity) = activity.findViewById<EditText>(R.id.answer)

    private fun quietRequests(): Int =
        generateSequence { shadowOf(context).nextStartedService }.count { it.action == RingtoneService.ACTION_QUIET }

    /** Type and Math: Ringing, with the prompt shown by holding Dismiss. */
    private fun revealed(challenge: ChallengeKind) =
        ringing(challenge).also { hold(it.findViewById(R.id.dismiss)) }

    @Test
    fun typedChallengeShowsThePromptOnlyOnceDismissIsHeld() {
        for (kind in listOf(ChallengeKind.TYPE, ChallengeKind.MATH)) {
            val activity = ringing(kind)
            val button = activity.findViewById<Button>(R.id.dismiss)
            val hidden = listOf(View.GONE, View.GONE, View.VISIBLE)
            fun shown() = listOf(R.id.prompt, R.id.answer, R.id.hold_progress)
                .map { activity.findViewById<View>(it).visibility }
            assertEquals(kind.name, hidden, shown())
            assertEquals(context.getString(R.string.hold_to_dismiss), button.text.toString())

            button.performClick()
            hold(button, AlarmActivity.HOLD_MS - 100)
            touch(button, MotionEvent.ACTION_UP)
            idle()
            assertEquals(kind.name, hidden, shown())
            assertEquals(0, progress(activity))

            hold(button)
            assertEquals(kind.name, listOf(View.VISIBLE, View.VISIBLE, View.GONE), shown())
            assertEquals(context.getString(R.string.dismiss), button.text.toString())
            val text = prompt(activity)
            // Letting go after the hold neither Dismisses nor changes the prompt.
            touch(button, MotionEvent.ACTION_UP)
            idleFor(5_000)
            assertEquals(Occurrence(), store.occurrence(1))
            assertEquals(text, prompt(activity))
            assertFalse(activity.isFinishing)
            activity.finish()
            Occurrences.dismiss(context, 1)
        }
    }

    @Test
    fun typeWrongAnswerKeepsRingingWithTheSamePromptAndRightAnswerDismisses() {
        val activity = revealed(ChallengeKind.TYPE)
        val text = prompt(activity)
        assertEquals(3 + 3, text.split(" ").size) // MEDIUM by default
        val input = answer(activity)
        input.setText("not it")
        activity.findViewById<Button>(R.id.dismiss).performClick()
        idle()
        assertEquals(Occurrence(), store.occurrence(1))
        assertEquals(text, prompt(activity))
        assertEquals("", input.text.toString())
        assertFalse(activity.isFinishing)

        input.setText(text.uppercase())
        input.onEditorAction(EditorInfo.IME_ACTION_DONE) // the keyboard's done key
        idle()
        assertNull(store.occurrence(1))
        assertTrue(activity.isFinishing)
    }

    @Test
    fun mathRightAnswerDismissesAndUsesTheNumericKeyboard() {
        store.setChallengeDifficulty(ChallengeDifficulty.HARD)
        val activity = revealed(ChallengeKind.MATH)
        val input = answer(activity)
        assertEquals(InputType.TYPE_CLASS_NUMBER, input.inputType)
        assertEquals(5, prompt(activity).split(" ").size) // HARD: a × b + c
        input.setText("${solve(prompt(activity)) + 1}")
        activity.findViewById<Button>(R.id.dismiss).performClick()
        idle()
        assertNotNull(store.occurrence(1))
        input.setText("${solve(prompt(activity))}")
        activity.findViewById<Button>(R.id.dismiss).performClick()
        idle()
        assertNull(store.occurrence(1))
    }

    @Test
    fun typeHasNoSuggestionsNoSelectablePromptAndNoPaste() {
        val activity = revealed(ChallengeKind.TYPE)
        val input = answer(activity)
        assertTrue(input.inputType and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0)
        assertFalse(activity.findViewById<TextView>(R.id.prompt).isTextSelectable)
        context.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("prompt", prompt(activity)))
        input.requestFocus()
        input.onTextContextMenuItem(android.R.id.paste)
        assertEquals("", input.text.toString())
    }

    @Test
    fun answerIsNeverOfferedToAPasswordManager() {
        assertEquals(View.AUTOFILL_TYPE_NONE, answer(ringing(ChallengeKind.TYPE)).autofillType)
    }

    @Test
    fun keyboardShrinksTheScreenSoTheAnswerStaysAboveIt() {
        val activity = ringing(ChallengeKind.TYPE)
        val root = activity.findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0)
        val keyboard = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, 900))
            .build()
        ViewCompat.dispatchApplyWindowInsets(root, keyboard)
        assertEquals(900, (root.layoutParams as android.view.ViewGroup.MarginLayoutParams).bottomMargin)
    }

    @Test
    fun typedChallengeGoesQuietOnlyOnceThePromptShows() {
        val activity = ringing(ChallengeKind.MATH)
        quietRequests()
        val button = activity.findViewById<Button>(R.id.dismiss)
        button.performClick()
        hold(button, AlarmActivity.HOLD_MS - 100)
        touch(button, MotionEvent.ACTION_UP)
        assertEquals("a touch before the prompt is not quiet", 0, quietRequests())
        hold(button)
        assertEquals(1, quietRequests())
    }

    @Test
    fun typedChallengeAsksForQuietOnTouchAndKeystroke() {
        val activity = revealed(ChallengeKind.MATH)
        quietRequests()
        touch(answer(activity), MotionEvent.ACTION_DOWN)
        assertEquals(1, quietRequests())
        answer(activity).setText("4")
        assertEquals(1, quietRequests())
        touch(activity.findViewById(R.id.dismiss), MotionEvent.ACTION_DOWN)
        assertEquals(1, quietRequests())
    }

    @Test
    fun tapAndHoldNeverAskForQuiet() {
        val hold = ringing(ChallengeKind.HOLD)
        quietRequests()
        touch(hold.findViewById(R.id.dismiss), MotionEvent.ACTION_DOWN)
        touch(hold.findViewById(R.id.dismiss), MotionEvent.ACTION_UP)
        assertEquals(0, quietRequests())
        hold.finish()
        val tap = ringing(ChallengeKind.TAP)
        quietRequests()
        touch(tap.findViewById(R.id.dismiss), MotionEvent.ACTION_DOWN)
        assertEquals(0, quietRequests())
    }

    @Test
    fun snoozedTypedChallengeDismissesWithoutAskingForQuiet() {
        ringing(ChallengeKind.TYPE).finish()
        Occurrences.snooze(context, 1)
        val activity = Robolectric.buildActivity(AlarmActivity::class.java, AlarmActivity.intent(context, 1L)).setup().get()
        quietRequests()
        hold(activity.findViewById(R.id.dismiss))
        touch(answer(activity), MotionEvent.ACTION_DOWN)
        answer(activity).setText(prompt(activity))
        assertEquals(0, quietRequests())
        activity.findViewById<Button>(R.id.dismiss).performClick()
        idle()
        assertNull(store.occurrence(1))
    }

    // --- Notification ---

    @Test
    fun notificationHasSnoozeAndDismissOnlyForTap() {
        fun actions(kind: ChallengeKind) =
            AlarmNotifier.build(context, Alarm(1, 8, 0, challenge = kind)).actions.orEmpty().map { it.title.toString() }
        assertEquals(listOf("Snooze", "Dismiss"), actions(ChallengeKind.TAP))
        for (kind in listOf(ChallengeKind.HOLD, ChallengeKind.TYPE, ChallengeKind.MATH)) {
            assertEquals(kind.name, emptyList<String>(), actions(kind))
        }
        assertNotNull(AlarmNotifier.build(context, Alarm(1, 8, 0, challenge = ChallengeKind.HOLD)).contentIntent)
    }
}
