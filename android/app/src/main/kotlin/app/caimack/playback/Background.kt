// SPDX-License-Identifier: AGPL-3.0-only

package app.caimack.playback

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.caimack.CaimackApp
import app.caimack.MainActivity
import app.caimack.R
import app.caimack.api.CatalogRead.NetworkOnly
import app.caimack.session.SessionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale
import java.util.concurrent.TimeUnit

object Background {
    private const val AUTO_DOWNLOAD_JOB = 1
    private const val RECAP_JOB = 2

    const val RECAP_CHANNEL = "recap"
    const val EXTRA_OPEN = "app.caimack.OPEN"
    const val OPEN_RECAP = "recap"

    fun schedule(context: Context, restoringAutomatic: Boolean = false) {
        val app = context.applicationContext
        val jobs = app.getSystemService(JobScheduler::class.java)
        val prefs = (app as CaimackApp).container.playbackPrefs

        if (app.container.session.state.value is SessionState.Restoring) return
        if (prefs.autoDownloads.value && app.container.accountKey != null && !app.container.syncStore.active) {
            // Replacing a periodic job restarts its scheduling window. On return
            // from full sync the default full-interval flex could run immediately.
            if (jobs.getPendingJob(AUTO_DOWNLOAD_JOB) == null || restoringAutomatic) {
                val period = TimeUnit.HOURS.toMillis(6)
                val flex = if (restoringAutomatic) TimeUnit.HOURS.toMillis(1) else period
                jobs.schedule(
                    JobInfo.Builder(AUTO_DOWNLOAD_JOB, ComponentName(app, AutoDownloadJob::class.java))
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                        .setRequiresCharging(true)
                        .setPeriodic(period, flex)
                        .setPersisted(true)
                        .build(),
                )
            }
        } else {
            jobs.cancel(AUTO_DOWNLOAD_JOB)
        }

        if (prefs.recapReminder.value) {
            jobs.schedule(
                JobInfo.Builder(RECAP_JOB, ComponentName(app, RecapReminderJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(TimeUnit.HOURS.toMillis(12))
                    .setPersisted(true)
                    .build(),
            )
        } else {
            jobs.cancel(RECAP_JOB)
        }
    }

    fun canNotify(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
}

abstract class ContainerJob : JobService() {
    private var work: Job? = null

    protected abstract suspend fun run()

    override fun onStartJob(params: JobParameters): Boolean {
        val container = (application as CaimackApp).container
        work = container.scope.launch {
            try {
                val session = container.session.state.first { it !is SessionState.Restoring }
                if (session is SessionState.SignedIn) run()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("Caimack", "${javaClass.simpleName} failed", error)
            } finally {
                // A changed limit or owner can cancel just the selection. Only onStopJob
                // cancels this coroutine and releases the job on the scheduler's side.
                if (isActive) jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        return true
    }
}

class AutoDownloadJob : ContainerJob() {
    override suspend fun run() {
        val container = (application as CaimackApp).container
        val prefs = container.playbackPrefs
        val owner = container.accountKey ?: return
        val limit = prefs.favoritesLimit.value
        val job = kotlinx.coroutines.currentCoroutineContext()[Job]
        val network = getSystemService(android.net.ConnectivityManager::class.java)
        fun active() = job?.isActive == true && container.accountKey == owner && prefs.autoDownloads.value &&
            !container.syncStore.active && limit == prefs.favoritesLimit.value && !network.isActiveNetworkMetered
        if (!active()) return

        runCatching { container.accountSettings.sync { container.api.settings() } }.onFailure {
            if (it is CancellationException) throw it
        }
        if (!active()) return
        val liked = container.api.favoriteSelection(limit, ::active)
        if (!active()) return
        val daily = container.api.homeMix("daily", NetworkOnly).tracks
        if (daily.isEmpty() && liked.isEmpty()) return
        if (!active()) return

        if (limit == ALL_FAVORITES || liked.size < limit)
            container.downloads.rememberFavorites(owner, liked.mapTo(hashSetOf()) { it.id })
        val wanted = automaticSelection(liked, daily)
        val wantedIds = wanted.map { it.id }.toSet()

        container.downloads.addInBackground(wanted, container.settings.value, ::active)
        withContext(Dispatchers.Main) {
            if (!active()) return@withContext
            container.downloads.pruneAutomatic(wantedIds, ::active)
        }

        if (active()) container.downloads.awaitIdle()
    }
}

class RecapReminderJob : ContainerJob() {
    override suspend fun run() {
        val container = (application as CaimackApp).container
        val prefs = container.playbackPrefs
        val today = LocalDate.now()
        val month = today.toString().take(7)

        if (!prefs.recapReminder.value || today.dayOfMonth > 7 || prefs.recapNotifiedMonth == month) return
        if (!Background.canNotify(this)) return

        val response = container.api.recap()
        val recap = response.body()?.takeIf { response.code() == 200 } ?: return

        val locale = resources.configuration.locales[0] ?: Locale.getDefault()
        val monthName = LocalDate.of(recap.year, recap.month, 1).month.getDisplayName(TextStyle.FULL_STANDALONE, locale).lowercase(locale)
        notify(getString(R.string.recap_reminder_title, monthName), getString(R.string.recap_reminder_text))
        prefs.recapNotifiedMonth = month
    }

    private fun notify(title: String, text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(Background.RECAP_CHANNEL, getString(R.string.recap_reminder_channel), NotificationManager.IMPORTANCE_DEFAULT),
        )
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .putExtra(Background.EXTRA_OPEN, Background.OPEN_RECAP)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        manager.notify(
            RECAP_NOTIFICATION,
            NotificationCompat.Builder(this, Background.RECAP_CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
    }

    private companion object {
        const val RECAP_NOTIFICATION = 7
    }
}
