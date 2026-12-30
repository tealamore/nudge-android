package com.tealamore.nudge.phone

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.tealamore.nudge.R
import com.tealamore.nudge.assistant.AssistantState
import com.tealamore.nudge.assistant.PlanNote
import com.tealamore.nudge.breaks.BreakRules
import com.tealamore.nudge.breaks.BreakState
import com.tealamore.nudge.contract.Alert
import com.tealamore.nudge.contract.Kind
import com.tealamore.nudge.contract.Opt
import com.tealamore.nudge.contract.Option
import com.tealamore.nudge.contract.Question
import com.tealamore.nudge.data.AppSettings
import com.tealamore.nudge.ui.MainActivity
import com.tealamore.nudge.ui.QuestionActivity
import java.time.Duration
import java.time.Instant

/** Shows the current question and note as notifications: one that rings, one normal, one silent. */
class Notifications(
    private val context: Context,
    /** Whether a new question shows on the screen you're looking at. */
    private val inView: () -> Boolean = { false },
    /** Whether the question with this id has to wait, because you're in a car. */
    private val holds: (String) -> Boolean = { false },
    private val settings: () -> AppSettings
) {

    private val manager = NotificationManagerCompat.from(context)

    init {
        createChannels()
    }

    /** Only what changed is shown again, so nothing makes a sound twice. */
    fun update(before: BreakState, after: BreakState) {
        if (before.question?.id != after.question?.id) showQuestion(after.question)
        if (before.note != after.note) showNote(after.note)
    }

    /** Whether names may show has changed, so what's up already is drawn again. Silently, except for a ring. */
    fun redraw(own: BreakState, assistant: AssistantState) {
        val up = manager.activeNotifications.map { it.tag to it.id }
        own.question?.let { if (null to QUESTION in up) post(QUESTION, build(it, again = true)) }
        if (null to NOTE in up) showNote(own.note)
        assistant.questions.filter { it.id to ASSISTANT_QUESTION in up }
            .forEach { post(ASSISTANT_QUESTION, build(it, again = true), tag = it.id) }
    }

    fun showAgain(state: BreakState) {
        showQuestion(state.question)
        showNote(state.note)
    }

    /** Each question from the assistant has a notification of its own, and it goes when the question does. */
    fun updateAssistant(before: List<Question>, after: List<Question>) {
        val old = before.map { it.id }
        val new = after.map { it.id }
        (old - new.toSet()).forEach { manager.cancel(it, ASSISTANT_QUESTION) }
        after.filter { it.id !in old && !waits(it) }.forEach { post(ASSISTANT_QUESTION, build(it), tag = it.id) }
    }

    private fun waits(question: Question) = question.alert != Alert.SILENT && holds(question.id)

    /** You got into a car while it rang. */
    fun stopRinging(questions: List<Question>, own: Question?) = questions.filter { it.alert == Alert.RING && waits(it) }.forEach {
        if (it == own) manager.cancel(QUESTION) else manager.cancel(it.id, ASSISTANT_QUESTION)
    }

    /** What waited for the end of a ride comes all at once, so one of them makes a sound, and nothing rings. */
    fun showHeld(questions: List<Question>, own: Question?) {
        val loud = questions.filter { it.alert != Alert.RING }.maxByOrNull { it.createdAt ?: Instant.MIN }
        questions.forEach {
            val notification = build(it, quiet = it != loud)
            if (it == own) post(QUESTION, notification) else post(ASSISTANT_QUESTION, notification, tag = it.id)
        }
    }

    /** What the phone has to say about the assistant's plan. Nothing here names a chore. */
    fun showPlanNote(state: AssistantState) {
        manager.cancel(PLAN_NOTE)
        val text = when (state.plan.note ?: return) {
            PlanNote.HEADS_UP -> state.session?.headsUpMinutes?.let {
                context.resources.getQuantityString(R.plurals.minutes_left, it, it)
            } ?: return
            PlanNote.GAME_CLOSED -> context.getString(if (state.session?.isVideo == true) R.string.video_stopped else R.string.game_closed)
            PlanNote.NO_ANSWER -> context.getString(R.string.nobody_answered)
        }
        post(
            PLAN_NOTE,
            base(SILENT_CHANNEL, text)
                .setContentIntent(openMain())
                .setAutoCancel(true)
                .setSilent(true)
                .setTimeoutAfter(NOTE_LASTS.toMillis())
                .build()
        )
    }

    fun clearPlainCheckIn() = manager.cancel(PLAIN_CHECK_IN)

    /** A push came but the assistant can't be reached. Tapping it opens the app, which tries again. */
    fun showPlainCheckIn() = post(
        PLAIN_CHECK_IN,
        base(QUESTION_CHANNEL, context.getString(R.string.time_for_a_check_in))
            .setContentIntent(openMain())
            .setAutoCancel(true)
            .build()
    )

    /** [confirm] is Android's own screen for installing it. */
    fun showUpdate(confirm: Intent) = post(
        UPDATE,
        base(SILENT_CHANNEL, context.getString(R.string.update_ready))
            .setContentIntent(PendingIntent.getActivity(context, 0, confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), FLAGS))
            .setAutoCancel(true)
            .build()
    )

    private fun showQuestion(question: Question?) {
        manager.cancel(QUESTION)
        if (question != null && !waits(question)) post(QUESTION, build(question))
    }

    private fun showNote(note: String?) {
        manager.cancel(NOTE)
        if (note == null) return
        val text = if (namesAllowed() || BreakRules.isHeadsUp(note)) note else context.getString(R.string.open_for_note)
        post(
            NOTE,
            base(SILENT_CHANNEL, text)
                .setContentIntent(openMain())
                .setAutoCancel(true)
                .setSilent(true)
                .build()
        )
    }

    private fun build(question: Question, again: Boolean = false, quiet: Boolean = false): Notification {
        val rings = question.alert == Alert.RING && !quiet
        val names = namesAllowed()
        val channel = when {
            rings -> RING_CHANNEL
            quiet || question.alert == Alert.SILENT -> SILENT_CHANNEL
            else -> if (inView()) IN_VIEW_CHANNEL else QUESTION_CHANNEL
        }
        val builder = base(channel, if (names) question.text else context.getString(publicText(question)))
            .setContentIntent(openQuestion(question))
            .setOngoing(rings || question.kind == Kind.IN_PROGRESS)
            .setSilent(quiet || question.alert == Alert.SILENT || (again && !rings))
            // Swapped in on the lock screen when your phone hides sensitive notifications.
            .setPublicVersion(publicVersion(question, channel))
        lastsFor(question)?.let { builder.setTimeoutAfter(it.toMillis().coerceAtLeast(1)) }
        // Without the question its buttons would make no sense, and some name a chore. The ring's don't.
        if (names || rings) quickOptions(question).forEach { builder.addAction(action(question, it)) }
        if (rings) {
            builder.setCategory(NotificationCompat.CATEGORY_ALARM)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setFullScreenIntent(openQuestion(question), true)
        }
        return builder.build().apply {
            // Repeats the sound until it's answered or runs out.
            if (rings) flags = flags or Notification.FLAG_INSISTENT
        }
    }

    /**
     * A phone that shows notifications in full while it's locked would show the chore too, public
     * version or not. On such a phone no notification names one, unless Settings allows it.
     */
    private fun namesAllowed() = settings().showOnLockScreen || !phoneShowsThemLocked(context)

    /**
     * Until it runs out, or null for no end. A ring always ends: the assistant may give it no end,
     * and may be gone by the time it should stop. The question itself still waits in the app.
     */
    private fun lastsFor(question: Question): Duration? {
        val left = question.expiresAt?.let { Duration.between(Instant.now(), it) }
        if (question.alert != Alert.RING) return left
        val longest = Duration.ofMinutes(settings().breaks.longestRingMinutes.toLong())
        return if (left == null || left > longest) longest else left
    }

    private fun publicVersion(question: Question, channel: String): Notification =
        NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(publicText(question)))
            .build()

    private fun base(channel: String, text: String) = NotificationCompat.Builder(context, channel)
        .setSmallIcon(R.drawable.ic_notification)
        .setColor(ContextCompat.getColor(context, R.color.primary))
        .setContentTitle(text)
        .setStyle(NotificationCompat.BigTextStyle().setBigContentTitle(text))
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)

    private fun action(question: Question, option: Option): NotificationCompat.Action {
        // "Not this" leads straight to "What's blocking you?", which needs the whole screen.
        val opensScreen = option.id == Opt.NOT_THIS
        val intent = if (opensScreen) {
            PendingIntent.getActivity(
                context, 0,
                QuestionActivity.intent(context, question.id, option.id).setData(address(question, option.id)),
                FLAGS
            )
        } else {
            PendingIntent.getBroadcast(
                context, 0,
                Intent(context, AnswerReceiver::class.java)
                    .setData(address(question, option.id))
                    .putExtra(AnswerReceiver.QUESTION_ID, question.id)
                    .putExtra(AnswerReceiver.OPTION, option.id),
                FLAGS
            )
        }
        return NotificationCompat.Action.Builder(0, option.label, intent)
            .setAuthenticationRequired(opensScreen)
            .build()
    }

    private fun openQuestion(question: Question) = PendingIntent.getActivity(
        context, 0,
        QuestionActivity.intent(context, question.id).setData(address(question, "open")),
        FLAGS
    )

    private fun openMain() = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), FLAGS)

    /** Gives each button an intent of its own, so an old notification can't answer a new question. */
    private fun address(question: Question, part: String): Uri =
        Uri.Builder().scheme("nudge").authority("question").appendPath(question.id).appendPath(part).build()

    // Checked in the first line. Without the permission the question waits in the app.
    @SuppressLint("MissingPermission")
    private fun post(id: Int, notification: Notification, tag: String? = null) {
        if (mayNotify(context)) manager.notify(tag, id, notification)
    }

    private fun createChannels() {
        val alarmSound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: Settings.System.DEFAULT_ALARM_ALERT_URI
        val ring = NotificationChannel(
            RING_CHANNEL, context.getString(R.string.channel_ring), NotificationManager.IMPORTANCE_HIGH
        ).apply {
            setSound(
                alarmSound,
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 800, 600, 800, 600)
        }
        val question = NotificationChannel(
            QUESTION_CHANNEL, context.getString(R.string.channel_question), NotificationManager.IMPORTANCE_HIGH
        )
        // Makes the same sound, but doesn't slide over the screen, where it would take your next tap.
        val inView = NotificationChannel(
            IN_VIEW_CHANNEL, context.getString(R.string.channel_in_view), NotificationManager.IMPORTANCE_DEFAULT
        )
        val silent = NotificationChannel(
            SILENT_CHANNEL, context.getString(R.string.channel_silent), NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannels(listOf(ring, question, inView, silent))
    }

    companion object {
        const val RING_CHANNEL = "ring"
        const val QUESTION_CHANNEL = "question"
        const val IN_VIEW_CHANNEL = "in_view"
        const val SILENT_CHANNEL = "silent"
        const val QUESTION = 1
        const val NOTE = 2
        const val ASSISTANT_QUESTION = 3
        const val PLAIN_CHECK_IN = 4
        const val UPDATE = 5
        const val PLAN_NOTE = 6
        private val NOTE_LASTS: Duration = Duration.ofMinutes(10)
        private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

        fun mayNotify(context: Context) = ContextCompat.checkSelfPermission(
            context, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED

        /** The phone's own lock screen setting. When it can't be read, the careful answer. */
        fun phoneShowsThemLocked(context: Context): Boolean {
            fun isOn(setting: String) = try {
                Settings.Secure.getInt(context.contentResolver, setting, 1) != 0
            } catch (e: SecurityException) {
                true
            }
            return isOn("lock_screen_show_notifications") && isOn("lock_screen_allow_private_notifications")
        }

        /** What a locked screen may say: that something is asked, never what. */
        fun publicText(question: Question) =
            if (question.alert == Alert.RING) R.string.time_for_a_break else R.string.time_for_a_check_in

        /** Options one tap can answer. A notification has room for three. */
        fun quickOptions(question: Question): List<Option> =
            question.options.filter { it.id !in NEEDS_A_CHOICE }.take(3)

        private val NEEDS_A_CHOICE = setOf(Opt.TASK, Opt.OTHER, Opt.MOVE, Opt.UNDO, Opt.BUMP)
    }
}
