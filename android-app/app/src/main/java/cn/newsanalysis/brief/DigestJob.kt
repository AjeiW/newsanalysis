package cn.newsanalysis.brief

import android.Manifest
import android.app.Notification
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
import android.os.Build
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class DigestMessaging : FirebaseMessagingService() {
    override fun onNewToken(token: String) = DigestJob.checkNow(this)
    override fun onMessageReceived(message: RemoteMessage) {
        if (message.data["kind"] == "digest") DigestJob.checkNow(this)
    }
}

class DigestJob : JobService() {
    private val tasks = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        tasks[params.jobId] = CoroutineScope(Dispatchers.IO).launch {
            val retry = runCatching {
                if (params.jobId == UPDATE_JOB) notifyUpdate()
                else deliveryLock.withLock { deliver() }
            }.isFailure
            withContext(Dispatchers.Main) {
                tasks.remove(params.jobId)
                jobFinished(params, retry)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        tasks.remove(params.jobId)?.cancel()
        return true
    }

    private suspend fun deliver() {
        val notifications = getSystemService(NotificationManager::class.java)
        if (!notifications.areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val vault = Vault(this)
        val session = vault.session() ?: return
        if (FirebaseApp.getApps(this).isNotEmpty()) {
            runCatching {
                val token = Tasks.await(FirebaseMessaging.getInstance().token, 8, TimeUnit.SECONDS)
                api("/me/device", session, "PUT", JSONObject().put("token", token))
            }
        }
        val digest = api("/me/digest", session)
        if (!digest.has("day")) return
        val channel = NotificationChannel("daily", "每日资讯", NotificationManager.IMPORTANCE_DEFAULT)
        notifications.createNotificationChannel(channel)
        if (notifications.getNotificationChannel("daily").importance == NotificationManager.IMPORTANCE_NONE) return
        val intent = Intent(this, MainActivity::class.java)
            .putExtra("report", digest.getString("report_id"))
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val target = PendingIntent.getActivity(this, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val note = Notification.Builder(this, "daily")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("今日关注 · " + digest.getInt("count") + " 条快讯")
            .setContentText(digest.getString("title"))
            .setContentIntent(target).setOnlyAlertOnce(true).setAutoCancel(true).build()
        currentCoroutineContext().ensureActive()
        if (vault.session() != session) return
        val day = digest.getString("day")
        val delivered = getSharedPreferences("digest", MODE_PRIVATE)
        val account = hash(session.email)
        if (delivered.getString(account, null) != day) {
            notifications.notify(101, note)
            check(delivered.edit().putString(account, day).commit())
        }
        api("/me/digest/$day", session, "PUT")
    }

    companion object {
        private val deliveryLock = Mutex()

        fun checkNow(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (scheduler.getPendingJob(101) != null) {
                scheduler.schedule(JobInfo.Builder(102, ComponentName(context, DigestJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setOverrideDeadline(5000).build())
            }
        }

        fun schedule(context: Context, enabled: Boolean) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (!enabled) {
                scheduler.cancel(101)
                scheduler.cancel(102)
                context.getSystemService(NotificationManager::class.java).cancel(101)
            } else if (scheduler.getPendingJob(101) == null) {
                scheduler.schedule(JobInfo.Builder(101, ComponentName(context, DigestJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(15 * 60 * 1000L).setPersisted(true).build())
                checkNow(context)
            }
        }
    }
}
