package com.tealamore.nudge.phone

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.tealamore.nudge.NudgeApp
import com.tealamore.nudge.assistant.AssistantClient
import com.tealamore.nudge.assistant.KeyRefused
import com.tealamore.nudge.assistant.Offer
import com.tealamore.nudge.assistant.Rejected
import com.tealamore.nudge.assistant.Unreachable
import com.tealamore.nudge.assistant.UpdateRules
import com.tealamore.nudge.assistant.UpdateState
import com.tealamore.nudge.assistant.WrongBuild
import com.tealamore.nudge.data.JsonFile
import java.io.File
import java.time.Duration
import java.time.Instant

/**
 * Installs newer builds of this app from the assistant. Android checks that each one is signed with
 * the same key as the app that's there, so not even the assistant can swap in something else.
 */
class Updater(
    private val context: Context,
    private val saved: JsonFile<UpdateState>,
    private val now: () -> Instant,
    /** The number of the build that's installed. */
    private val have: () -> Int,
    private val client: () -> AssistantClient?,
    /** Whether installing now would get in the way of the notification while you play, or of you. */
    private val busy: () -> Boolean
) {
    /** The last build it tried didn't install. */
    val refused: Boolean get() = saved.read().let { it.refused && it.tried != null && it.tried > have() }

    private val folder = File(context.cacheDir, "updates")

    /** The app was opened: look now, and once a day from here on. */
    fun onOpen() {
        if (!isOn()) return
        val work = WorkManager.getInstance(context)
        val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        work.enqueueUniquePeriodicWork(
            DAILY,
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<UpdateWorker>(Duration.ofDays(1))
                .setConstraints(online)
                .setBackoffCriteria(BackoffPolicy.LINEAR, TRY_AGAIN)
                .build()
        )
        if (!UpdateRules.mayCheck(saved.read(), now())) return
        saved.update { it.copy(checkedAt = now()) }
        work.enqueueUniqueWork(
            NOW,
            // A check that Android stopped halfway waits 15 minutes for its next try. This one doesn't.
            ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<UpdateWorker>()
                .setConstraints(online)
                .setBackoffCriteria(BackoffPolicy.LINEAR, TRY_AGAIN)
                .build()
        )
    }

    /** Looks for a newer build and installs it. Blocks. Returns whether to try again soon. */
    @Synchronized
    fun run(): Boolean {
        val client = client()
        if (!isOn() || client == null) return false
        return try {
            // While updates are paused the assistant offers nothing, so a build that's already here waits too.
            val offer = Offer.of(client.update(have()), have()) ?: return false
            if (!UpdateRules.mayTry(saved.read(), offer.version, now())) return false
            val build = File(folder, "${offer.version}-${offer.sha256.take(12)}.apk")
            if (!build.exists()) {
                clean()
                folder.mkdirs()
                try {
                    client.download(offer, build)
                } catch (e: WrongBuild) {
                    saved.update { it.copy(tried = offer.version, triedAt = now(), refused = true) }
                    return false
                }
            }
            if (busy()) return true
            // Checked right before installing, because the file may have waited here for a while.
            val fits = offer.isIn(build) && isThisApp(build, offer.version)
            saved.update { it.copy(tried = offer.version, triedAt = now(), refused = !fits) }
            if (fits) install(build) else clean()
            false
        } catch (e: Unreachable) {
            false
        } catch (e: KeyRefused) {
            false
        } catch (e: Rejected) {
            // An assistant that can't hand out updates yet.
            false
        }
    }

    /** Android turned the last build down. */
    fun refuse() {
        saved.update { it.copy(refused = true) }
    }

    /** Old downloads have no use once the app is newer. */
    fun clean() {
        folder.listFiles()?.forEach { it.delete() }
    }

    /** A test copy has another key than the real builds, so none of them could install over it. */
    private fun isOn() = have() != TEST_COPY && client() != null

    // The newer form of this call only differs in the type of its flags, and there are none.
    @Suppress("DEPRECATION")
    private fun isThisApp(build: File, version: Int): Boolean {
        val found = context.packageManager.getPackageArchiveInfo(build.path, 0)
        return found != null && found.packageName == context.packageName && found.longVersionCode == version.toLong()
    }

    private fun install(build: File) {
        val installer = context.packageManager.packageInstaller
        installer.mySessions.forEach { installer.abandonSession(it.sessionId) }
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(build.length())
            // Android still asks when it wants to, like the first time.
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("nudge.apk", 0, build.length()).use { to ->
                build.inputStream().use { it.copyTo(to) }
                session.fsync(to)
            }
            // Android fills in what came of it, so this one can't be immutable. It only reaches this app.
            val result = PendingIntent.getBroadcast(
                context, id, Intent(context, UpdateReceiver::class.java),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            session.commit(result.intentSender)
        }
    }

    companion object {
        const val DAILY = "update-daily"
        const val NOW = "update-now"
        const val PAUSED = "paused"
        const val ON = "on"
        const val TEST_COPY = 1
        private val TRY_AGAIN: Duration = Duration.ofMinutes(15)
    }
}

class UpdateWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result =
        if (NudgeApp.nudge(applicationContext).updater.run()) Result.retry() else Result.success()
}

/** What Android says about an update. When it goes through, this app is stopped before it hears so. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_SUCCESS -> Unit
            PackageInstaller.STATUS_PENDING_USER_ACTION ->
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    ?.let(NudgeApp.nudge(context)::askToInstall)
            // You said no. It asks again tomorrow.
            PackageInstaller.STATUS_FAILURE_ABORTED -> Unit
            else -> NudgeApp.nudge(context).updater.refuse()
        }
    }
}
