package cn.newsanalysis.brief

import android.app.*
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.time.LocalDate

internal const val UPDATE_JOB = 103
private val checkLock = Mutex()
private val downloadLock = Mutex()
private fun Context.preferences() = getSharedPreferences("app_updates", Context.MODE_PRIVATE)
private fun today() = LocalDate.now().toString()

private suspend fun latest(context: Context, manual: Boolean) = withContext(Dispatchers.IO) {
    checkLock.withLock {
        val prefs = context.preferences()
        val cached = prefs.getString("manifest", null)
        if (!manual && cached != null && prefs.getString("day", null) == today()) {
            parseRelease(cached)
        } else {
            val raw = fetchRelease()
            val release = parseRelease(raw)
            prefs.edit().putString("manifest", raw).putString("day", today()).apply()
            release
        }
    }
}

internal suspend fun Context.notifyUpdate() {
    val manager = getSystemService(NotificationManager::class.java)
    if (!manager.areNotificationsEnabled()) return
    manager.createNotificationChannel(NotificationChannel("updates", "应用更新", NotificationManager.IMPORTANCE_DEFAULT))
    val prefs = preferences()
    val next = latest(this, false)
    if (next.code <= BuildConfig.VERSION_CODE || next.code <= prefs.getInt("notified", 0) ||
        prefs.getString("shown", null) == today() + next.code) return
    val target = PendingIntent.getActivity(this, UPDATE_JOB, Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    val note = Notification.Builder(this, "updates").setSmallIcon(R.drawable.ic_notification)
        .setContentTitle("财报速递有新版本 " + next.name).setContentText("点击查看更新内容")
        .setContentIntent(target).setAutoCancel(true).build()
    currentCoroutineContext().ensureActive()
    manager.notify(UPDATE_JOB, note)
    prefs.edit().putInt("notified", next.code).apply()
}

class AppUpdates(app: Application) : AndroidViewModel(app) {
    private val context = app
    internal var release by mutableStateOf<AppRelease?>(null)
    var checking by mutableStateOf(false)
    var message by mutableStateOf("")
    var progress by mutableIntStateOf(-1)
    var ready by mutableStateOf<File?>(null)
    private var task: Job? = null

    init {
        val scheduler = app.getSystemService(JobScheduler::class.java)
        if (scheduler.getPendingJob(UPDATE_JOB) == null) {
            scheduler.schedule(JobInfo.Builder(UPDATE_JOB, ComponentName(app, DigestJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(24 * 60 * 60 * 1000L).setPersisted(true).build())
        }
    }

    fun checkVersion(manual: Boolean = false) {
        if (checking || release != null) return
        checking = true
        viewModelScope.launch {
            try {
                val next = latest(context, manual)
                val prefs = context.preferences()
                if (next.code <= BuildConfig.VERSION_CODE) {
                    if (manual) message = "当前已是最新版本"
                    withContext(Dispatchers.IO) {
                        File(context.cacheDir, "updates").listFiles()?.forEach { it.delete() }
                    }
                } else if (manual || next.required || prefs.getString("shown", null) != today() + next.code) {
                    release = next
                    prefs.edit().putString("shown", today() + next.code).apply()
                    context.getSystemService(NotificationManager::class.java).cancel(UPDATE_JOB)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (manual) message = "无法获取版本信息，请稍后重试"
            } finally {
                checking = false
            }
        }
    }

    fun dismiss() {
        if (release?.required == true || progress >= 0) return
        message = ""
        ready = null
        release = null
    }

    fun pause() { task?.cancel() }

    fun download() {
        val next = release ?: return
        if (task?.isActive == true) return
        progress = 0
        message = ""
        task = viewModelScope.launch {
            try {
                ready = withContext(Dispatchers.IO) {
                    downloadLock.withLock { preparePackage(context, next) { progress = it } }
                }
            } catch (e: CancellationException) {
                message = "已暂停，可继续下载"
                throw e
            } catch (_: InvalidPackage) {
                message = "安装包校验失败，已删除。请确认版本及签名"
            } catch (_: Exception) {
                message = "下载中断，请检查网络和可用空间后重试"
            } finally {
                progress = -1
            }
        }
    }
}

@Composable
internal fun UpdateDialog(state: AppUpdates) {
    val next = state.release
    if (next == null) {
        if (state.message.isNotEmpty()) AlertDialog(onDismissRequest = state::dismiss,
            title = { Text("检查更新") }, text = { Text(state.message) },
            confirmButton = { TextButton(state::dismiss) { Text("确定") } })
        return
    }
    val context = LocalContext.current
    fun install() {
        val file = state.ready ?: return
        if (!file.exists()) {
            state.ready = null
            state.message = "缓存已清理，请重新下载"
            return
        }
        runCatching {
            val uri = FileProvider.getUriForFile(context, context.packageName + ".updates", file)
            context.startActivity(Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }.onFailure { state.message = "无法打开系统安装程序，请检查系统限制" }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (context.packageManager.canRequestPackageInstalls()) install()
        else state.message = "请允许财报速递安装应用后重试"
    }
    val busy = state.progress >= 0
    AlertDialog(onDismissRequest = state::dismiss,
        title = { Text(if (next.required) "需要更新至 ${next.name}" else "发现新版本 ${next.name}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("当前 ${BuildConfig.VERSION_NAME}  ·  %.1f MiB".format(next.size / 1048576.0))
                if (next.required) Text("当前版本已不受支持，请更新后继续使用。")
                Text(next.changes)
                if (busy) {
                    LinearProgressIndicator(progress = { state.progress / 100f }, modifier = Modifier.fillMaxWidth())
                    Text(if (state.progress == 100) "正在校验安装包…" else "正在下载 ${state.progress}%")
                }
                if (state.ready != null) Text("校验通过。首次安装需要在系统设置中允许此来源。")
                if (state.message.isNotEmpty()) Text(state.message)
            }
        },
        confirmButton = {
            if (busy) TextButton(state::pause) { Text("暂停") }
            else if (state.ready == null) Button(state::download) { Text("下载更新") }
            else Button({
                if (context.packageManager.canRequestPackageInstalls()) install()
                else runCatching {
                    permission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + context.packageName)))
                }.onFailure { state.message = "请在系统设置中允许安装未知应用" }
            }) { Text("安装更新") }
        },
        dismissButton = {
            if (!next.required && !busy) TextButton(state::dismiss) { Text("稍后提醒") }
        })
}
