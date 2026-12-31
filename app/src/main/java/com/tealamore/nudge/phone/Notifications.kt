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
import android.net.Uri
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.tealamore.nudge.R
import com.tealamore.nudge.assistant.AssistantState
import com.tealamore.nudge.breaks.BreakState
import com.tealamore.nudge.contract.Alert
import com.tealamore.nudge.contract.Kind
import com.tealamore.nudge.contract.Opt
import com.tealamore.nudge.contract.Option
import com.tealamore.nudge.contract.Question
import com.tealamore.nudge.ui.MainActivity
import com.tealamore.nudge.ui.QuestionActivity
import java.time.Duration
import java.time.Instant

/** Shows each question as a notification: a normal one, or one without a sound. Nothing rings. */
class Notifications(
    private val context: Context,
    /** Whether a new question shows on the screen you're looking at. */
    private val inView: () -> Boolean = { false },
    /** Whether names may show on a locked phone. */
    private val showOnLockScreen: () -> Boolean
) {

    private val manager = NotificationManagerCompat.from(context)

    init {
        createChannels()
    }

    /** Only what changed is shown again, so nothing makes a sound twice. */
    fun update(before: BreakState, after: BreakState) {
        if (before.question?.id != after.question?.id) showQuestion(after.question)
    }

    /** Whether names may show has changed, so what's up already is drawn again. Silently. */
    fun redraw(own: BreakState, assistant: AssistantState) {
        val up = manager.activeNotifications.map { it.tag to it.id }
        own.question?.let { if (null to QUESTION in up) post(QUESTION, build(it, again = true)) }
        assistant.questions.filter { it.id to ASSISTANT_QUESTION in up }
            .forEach { post(ASSISTANT_QUESTION, build(it, again = true), tag = it.id) }
    }

    fun showAgain(state: BreakState) = showQuestion(state.question)

    /** Each question from the assistant has a notification of its own, and it goes when the question does. */
    fun updateAssistant(before: List<Question>, after: List<Question>) {
        val old = before.map { it.id }
        val new = after.map { it.id }
        (old - new.toSet()).forEach { manager.cancel(it, ASSISTANT_QUESTION) }
        after.filter { it.id !in old }.forEach { post(ASSISTANT_QUESTION, build(it), tag = it.id) }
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
        if (question != null) post(QUESTION, build(question))
    }

    private fun build(question: Question, again: Boolean = false): Notification {
        val names = namesAllowed()
        val silent = question.alert == Alert.SILENT
        val channel = if (silent) SILENT_CHANNEL else if (inView()) IN_VIEW_CHANNEL else QUESTION_CHANNEL
        val builder = base(channel, if (names) question.text else context.getString(R.string.time_for_a_check_in))
            .setContentIntent(openQuestion(question))
            .setOngoing(question.kind == Kind.IN_PROGRESS)
            .setSilent(silent || again)
            // Swapped in on the lock screen when your phone hides sensitive notifications.
            .setPublicVersion(publicVersion(channel))
        // Until it runs out. The question itself still waits in the app.
        question.expiresAt?.let { builder.setTimeoutAfter(Duration.between(Instant.now(), it).toMillis().coerceAtLeast(1)) }
        // Without the question its buttons would make no sense, and some name a chore.
        if (names) question.options.filter { it.id != Opt.OTHER }.take(MOST_BUTTONS).forEach { builder.addAction(action(question, it)) }
        return builder.build()
    }

    /**
     * A phone that shows notifications in full while it's locked would show the chore too, public
     * version or not. On such a phone no notification names one, unless Settings allows it.
     */
    private fun namesAllowed() = showOnLockScreen() || !phoneShowsThemLocked(context)

    private fun publicVersion(channel: String): Notification =
        NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.time_for_a_check_in))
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
        manager.createNotificationChannels(listOf(question, inView, silent))
        // From when breaks rang.
        manager.deleteNotificationChannel("ring")
    }

    companion object {
        const val QUESTION_CHANNEL = "question"
        const val IN_VIEW_CHANNEL = "in_view"
        const val SILENT_CHANNEL = "silent"
        const val QUESTION = 1
        const val ASSISTANT_QUESTION = 3
        const val PLAIN_CHECK_IN = 4
        const val UPDATE = 5

        /** A notification has room for three. */
        private const val MOST_BUTTONS = 3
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
    }
}
