package cn.newsanalysis.brief

import android.Manifest
import android.app.NotificationManager
import android.app.TimePickerDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

private val pine = Color(0xff104e45)
private val paper = Color(0xfff5f6f2)
private val ink = Color(0xff182d2a)
private val muted = Color(0xff627572)
private val mint = Color(0xffbcf4d5)
private val sections = linkedMapOf(
    "" to "全部", "financials" to "财报", "forecast" to "业绩预告", "company" to "公司公告",
    "business" to "企业动态", "industry" to "行业动态", "macro" to "宏观政策", "market" to "市场行情"
)
private val china = ZoneOffset.ofHours(8)
private fun Instant.label(format: String) = DateTimeFormatter.ofPattern(format, Locale.CHINA)
    .withZone(china).format(this)

class MainActivity : ComponentActivity() {
    private val state by viewModels<BriefState>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) intent.getStringExtra("report")?.let(state::fromNotification)
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = pine, background = paper,
                onBackground = ink, surface = Color.White, onSurface = ink, secondaryContainer = mint)) {
                BriefApp(state)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra("report")?.let(state::fromNotification)
    }
}

@Composable
private fun BriefApp(state: BriefState) {
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(state.message) {
        if (state.message.isNotEmpty()) {
            snackbar.showSnackbar(state.message)
            state.message = ""
        }
    }
    val article = state.article
    fun back() {
        when {
            state.settings -> state.settings = false
            state.article != null -> state.article = null
            state.fundPage -> state.leaveFund()
        }
    }
    BackHandler(state.settings || article != null || state.fundPage) { back() }
    Scaffold(snackbarHost = { SnackbarHost(snackbar) }, modifier = Modifier.imePadding()) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when {
                state.session == null -> Login(state)
                state.settings -> Settings(state, ::back)
                article != null -> Detail(state, article, ::back)
                state.fundPage -> FundScreen(state, ::back)
                else -> Feed(state)
            }
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun Field(label: String, value: String, secret: Boolean = false, change: (String) -> Unit) {
    OutlinedTextField(value, change, singleLine = true, label = { Text(label) },
        modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None)
}

@Composable
private fun Login(state: BriefState) {
    var email by rememberSaveable { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Spacer(Modifier.height(32.dp))
        Surface(color = pine, shape = RoundedCornerShape(26.dp)) {
            Column(Modifier.fillMaxWidth().padding(26.dp)) {
                Icon(Icons.Default.DateRange, null, tint = mint, modifier = Modifier.size(32.dp))
                Spacer(Modifier.height(30.dp))
                Text("财报速递", fontSize = 32.sp, fontWeight = FontWeight.Bold, color = Color.White)
                Spacer(Modifier.height(8.dp))
                Text("关注公司动态，按需解读财报", color = mint)
            }
        }
        Spacer(Modifier.height(8.dp))
        Text("邮箱登录", fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Field("邮箱地址", email) { email = it }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { Field("6 位验证码", code) { code = it.filter(Char::isDigit).take(6) } }
            TextButton({ state.requestCode(email) }, enabled = !state.busy && email.contains('@')) {
                Text("获取验证码")
            }
        }
        Button({ state.login(email, code) }, Modifier.fillMaxWidth().height(52.dp),
            enabled = !state.busy && code.length == 6 && email.contains('@')) {
            Text("登录", fontSize = 17.sp)
        }
        Text("首次验证成功后自动创建账号", color = muted, fontSize = 13.sp)
        if (BuildConfig.DEBUG && BuildConfig.API_BASE.startsWith("http://")) {
            Text("本地调试版 · 请先在电脑上启动资讯服务。开发模式的验证码显示在服务终端。",
                color = muted, fontSize = 13.sp)
        }
    }
}

@Composable
private fun Feed(state: BriefState) {
    Column {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 20.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(Instant.now().label("M 月 d 日  EEEE"), fontSize = 13.sp, color = muted)
                Text("今日快讯", fontSize = 30.sp, fontWeight = FontWeight.Bold)
            }
            FilledTonalButton({ state.searchFunds(true) }, enabled = state.ready && !state.busy) { Text("基金") }
            IconButton(state::refresh, enabled = !state.busy) { Icon(Icons.Default.Refresh, "刷新") }
            IconButton({ state.settings = true }, enabled = state.ready && !state.busy) {
                Icon(Icons.Default.Settings, "设置")
            }
        }
        Row(Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            FilterChip(state.watch, { state.filter(!state.watch, state.category) },
                { Text("仅自选") }, enabled = !state.busy, shape = RoundedCornerShape(50))
            VerticalDivider(Modifier.padding(horizontal = 10.dp).height(20.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(end = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                sections.forEach { (section, label) ->
                    FilterChip(state.category == section, { state.filter(state.watch, section) },
                        { Text(label) }, enabled = !state.busy, shape = RoundedCornerShape(50),
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = pine, selectedLabelColor = Color.White))
                }
            }
        }
        if (!state.busy && state.items.isEmpty()) {
            Column(Modifier.fillMaxWidth().padding(top = 80.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(when {
                    !state.ready -> "暂时无法连接资讯服务"
                    state.watch -> "今日暂无匹配的自选资讯"
                    else -> "今日暂无资讯"
                }, color = muted)
                TextButton(state::refresh) { Text("重新加载") }
            }
        }
        key(state.watch, state.category) {
            LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(state.items, key = { it.getString("id") }) { row ->
                    Surface(shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()
                        .clickable(enabled = !state.busy) { state.open(row.getString("id")) }) {
                        Column(Modifier.padding(17.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(Instant.ofEpochSecond(row.getLong("published")).label("HH:mm"),
                                    fontWeight = FontWeight.Bold, color = pine, fontSize = 14.sp)
                                Text("   " + row.getString("source"), fontSize = 13.sp, color = muted,
                                    modifier = Modifier.weight(1f))
                                sections[row.optString("category")]?.takeIf { it != "全部" }?.let {
                                    Text(it + "  ", fontSize = 13.sp, color = pine)
                                }
                                if (row.getInt("importance") >= 70) Text("重磅", color = Color(0xffaf5019), fontSize = 13.sp)
                            }
                            Text(row.getString("title"), fontWeight = FontWeight.SemiBold, fontSize = 18.sp, lineHeight = 26.sp)
                            val stocks = row.getJSONArray("stocks")
                            val labels = List(minOf(3, stocks.length())) {
                                stocks.getJSONObject(it).getString("name")
                            }.filter { it.isNotBlank() }
                            if (labels.isNotEmpty()) Text(labels.joinToString("   ·   "), fontSize = 13.sp, color = pine)
                        }
                    }
                }
                if (state.cursor.isNotEmpty()) item {
                    TextButton(state::next, Modifier.fillMaxWidth(), enabled = !state.busy) { Text("加载更多") }
                }
            }
        }
    }
}

@Composable
internal fun PageHeader(title: String, back: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") }
        Text(title, fontSize = 20.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun Detail(state: BriefState, row: JSONObject, back: () -> Unit) {
    val context = LocalContext.current
    val document = row.optJSONObject("document")
    val status = document?.optString("status")
    var reading by rememberSaveable(row.getString("id")) { mutableStateOf(false) }
    LaunchedEffect(row) {
        if (status == "processing" || status == "queued") state.pollDocument(row)
    }
    if (reading && document != null && document.optInt("page_count") > 0) {
        DocumentReader(row) { reading = false }
        return
    }
    Column {
        PageHeader("资讯详情", back)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Text(row.getString("title"), fontSize = 25.sp, lineHeight = 35.sp, fontWeight = FontWeight.Bold)
            Text(row.getString("source") + "   " + Instant.ofEpochSecond(row.getLong("published"))
                .label("MM-dd HH:mm"), color = muted, fontSize = 14.sp)
            (row.optJSONObject("original")?.opt("notice_day") as? String)?.let {
                Text("公告日期  $it", color = muted, fontSize = 14.sp)
            }
            row.optJSONArray("reasons")?.let { reasons ->
                val labels = List(reasons.length()) { reasons.getString(it) }
                if (labels.isNotEmpty()) Text("重要性 ${row.getInt("importance")}  ·  " +
                    labels.joinToString("  ·  "), color = pine, fontSize = 13.sp)
            }
            val content = row.getString("content")
            if (document != null) {
                val count = document.optInt("page_count")
                val isPdf = document.optString("kind") == "pdf"
                if (count > 0) {
                    val ocrCount = document.getJSONArray("ocr_pages").length()
                    val label = if (isPdf) "PDF · $count 页" else "披露平台正文 · $count 段"
                    Text(label + if (ocrCount > 0) " · $ocrCount 页含 OCR，请核对数字" else "",
                        color = pine, fontWeight = FontWeight.SemiBold)
                    Text(content.take(225).replace('\u000c', '\n'), maxLines = 5,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, lineHeight = 25.sp)
                    Button({ reading = true }) { Text("阅读全文") }
                }
                if (status != "ready") {
                    val retry = document.optLong("next_try")
                    val cooling = retry > Instant.now().epochSecond
                    val hint = when (status) {
                        "queued" -> "公告已排队，解析完成后将自动刷新。"
                        "processing" -> "正在提取公告正文，可先查看原件。"
                        "retry" -> "来源暂不可用，预计 " + Instant.ofEpochSecond(retry).label("MM-dd HH:mm") + " 重试。"
                        else -> document.optString("message") + if (cooling)
                            "，" + Instant.ofEpochSecond(retry).label("HH:mm") + " 后可重试。" else ""
                    }
                    Text(hint, color = muted, fontSize = 14.sp)
                    TextButton(state::requestDocument, enabled = !state.busy) {
                        Text(when (status) {
                            "queued" -> "优先解析"
                            "partial", "failed" -> if (cooling) "刷新进度" else "重试解析"
                            else -> "刷新进度"
                        })
                    }
                }
            } else if (content != row.getString("title")) Text(content, fontSize = 17.sp, lineHeight = 30.sp)
            else if (row.getString("source") == "东方财富公告") {
                Text("当前仅收录公告标题，完整内容请查看原文。", color = muted, fontSize = 14.sp)
            }
            val url = row.optString("url")
            @Composable
            fun sourceLink(address: String, label: String) {
                if (!address.startsWith("https://") && !address.startsWith("http://")) return
                OutlinedButton({
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address))) }
                        .onFailure { state.message = "无法打开原文" }
                }) { Text(label) }
            }
            val pdfUrl = document?.optString("pdf_url").orEmpty()
            if (pdfUrl.isNotEmpty()) sourceLink(pdfUrl, "查看 PDF 原件 ↗")
            if (url != pdfUrl) sourceLink(url, "查看原文 ↗")
            row.optJSONArray("related")?.let { related ->
                repeat(related.length()) {
                    val other = related.getJSONObject(it)
                    sourceLink(other.optString("url"), "同一事件 · " + other.getString("source") + " ↗")
                }
            }
            Surface(shape = RoundedCornerShape(18.dp), color = Color(0xffe2efe8)) {
                Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text("AI 解读", color = pine, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                    if (!row.canExplain()) {
                        Text("正文尚未完整取得，已暂停解读，避免浪费模型额度。", color = muted, fontSize = 14.sp)
                    } else if (state.model.valid()) {
                        state.analysis?.let { Text(it, lineHeight = 26.sp) }
                        val scope = if (content.length > 4000) "仅将正文前 4000 个字符" else "将本条资讯"
                        Text(scope + "发送到 " + Uri.parse(state.model.base).host +
                            "，使用 " + state.model.name + " 并消耗你的模型额度。", color = muted, fontSize = 13.sp)
                        Button(state::analyze, enabled = !state.busy) {
                            Text(if (state.busy) "正在解读…" else if (state.analysis == null) "生成解读" else "重新解读")
                        }
                    } else Button({ state.settings = true }) { Text("配置我的模型") }
                }
            }
        }
    }
}

@Composable
private fun Settings(state: BriefState, back: () -> Unit) {
    val context = LocalContext.current
    var stocks by remember { mutableStateOf(state.prefs.stocks) }
    var industries by remember { mutableStateOf(state.prefs.industries) }
    var time by remember { mutableStateOf(state.prefs.time) }
    var enabled by remember { mutableStateOf(state.prefs.enabled) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        enabled = it
        if (!it) state.message = "需允许系统通知才能收到提醒"
    }
    var base by remember(state.model) { mutableStateOf(state.model.base) }
    var name by remember(state.model) { mutableStateOf(state.model.name) }
    var secret by remember(state.model) { mutableStateOf(state.model.key) }
    val config = Model(base.trim().trimEnd('/'), name.trim(), secret.trim())
    Column {
        PageHeader("设置", back)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("自选与提醒", fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Field("股票代码或名称，逗号分隔", stocks) { stocks = it }
            Field("行业或标签，逗号分隔", industries) { industries = it }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("每日汇总", Modifier.weight(1f))
                Switch(enabled, {
                    if (it && Build.VERSION.SDK_INT >= 33) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    else enabled = it
                })
            }
            if (enabled) {
                TextButton({
                    val parts = time.split(":")
                    TimePickerDialog(context, { _, hour, minute ->
                        time = String.format(Locale.US, "%02d:%02d", hour, minute)
                    }, parts[0].toInt(), parts[1].toInt(), true).show()
                }) { Text("北京时间 $time 起提醒　›") }
                Text(if (!context.getSystemService(NotificationManager::class.java).areNotificationsEnabled())
                    "系统通知已关闭，请在系统设置中允许通知" else
                    "自选留空时汇总全部资讯。系统后台调度可能延迟提醒。", color = muted, fontSize = 13.sp)
            }
            Button({ state.save(Prefs(stocks, industries, enabled, time)) }, enabled = !state.busy) {
                Text("保存自选与提醒")
            }
            HorizontalDivider(Modifier.padding(vertical = 12.dp))
            Text("我的模型", fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Text("填写 OpenAI 兼容服务的地址和模型名。密钥加密保存在这台设备上。", color = muted, fontSize = 14.sp)
            Field("服务地址（含 /v1 等路径）", base) {
                if (it != base) secret = ""
                base = it
            }
            Field("模型名称", name) { name = it }
            Field("API Key", secret, true) { secret = it }
            Row {
                Button({ state.saveModel(config) }, enabled = config.valid() && !state.busy) { Text("保存模型") }
                if (state.model.valid()) TextButton({ state.saveModel(null) }, enabled = !state.busy) { Text("删除配置") }
            }
            HorizontalDivider(Modifier.padding(vertical = 12.dp))
            TextButton(state::checkSources, enabled = !state.busy) { Text("查看采集状态") }
            state.sources.forEach { item ->
                val last = item.optLong("last_ok")
                val stamp = if (last > 0) Instant.ofEpochSecond(last).label("MM-dd HH:mm") else "尚未成功"
                val daily = item.optJSONObject("last_24h")
                val latest = item.optLong("latest_published")
                val problem = item.optString("message")
                val next = if (item.optInt("failures") > 0)
                    "，预计 " + Instant.ofEpochSecond(item.getLong("next_try")).label("HH:mm") + " 重试" else ""
                Surface(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(item.getString("name"), fontWeight = FontWeight.SemiBold)
                        Text("上次成功  " + stamp, color = muted, fontSize = 13.sp)
                        if (latest > 0) Text("最新资讯  " + Instant.ofEpochSecond(latest).label("MM-dd HH:mm"),
                            color = muted, fontSize = 13.sp)
                        if (daily != null && daily.optInt("runs") > 0) {
                            Text("近 24 小时  ·  接收 ${daily.optInt("received")}  ·  新增 ${daily.optInt("inserted")}",
                                color = muted, fontSize = 13.sp)
                            if (daily.optInt("gaps") > 0 || daily.optInt("errors") > 0)
                                Text("失败 ${daily.optInt("errors")} 轮  ·  未重叠 ${daily.optInt("gaps")} 轮",
                                    color = muted, fontSize = 13.sp)
                        }
                        if (problem.isNotBlank()) Text(problem + next, color = Color(0xff914313), fontSize = 13.sp)
                    }
                }
            }
            Text(state.session?.email.orEmpty(), color = muted)
            TextButton(state::logout, enabled = !state.busy) { Text("退出登录") }
        }
    }
}
