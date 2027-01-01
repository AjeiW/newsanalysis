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
import androidx.compose.ui.res.painterResource
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.activity.enableEdgeToEdge
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

private val sections = linkedMapOf(
    "" to "全部", "financials" to "财报", "forecast" to "业绩预告", "company" to "公司公告",
    "business" to "企业动态", "industry" to "行业动态", "macro" to "宏观政策", "market" to "市场行情"
)
private val china = ZoneOffset.ofHours(8)
private val timeFormats = listOf("HH:mm", "MM-dd HH:mm", "M 月 d 日   EEEE").associateWith {
    DateTimeFormatter.ofPattern(it, Locale.CHINA).withZone(china)
}
private fun Instant.label(format: String) = timeFormats.getValue(format).format(this)

class MainActivity : ComponentActivity() {
    private val state by viewModels<BriefState>()
    private val updates by viewModels<AppUpdates>()

    override fun onStart() {
        super.onStart()
        state.foregroundVersion++
        updates.checkVersion()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) intent.getStringExtra("report")?.let(state::fromNotification)
        setContent {
            BriefTheme {
                BriefApp(state, updates)
                UpdateDialog(updates)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra("report")?.let(state::fromNotification)
    }
}

@Composable
private fun BriefApp(state: BriefState, updates: AppUpdates) {
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(state.message) {
        if (state.message.isNotEmpty()) {
            snackbar.showSnackbar(state.message)
            state.message = ""
        }
    }
    val article = state.article
    val tab = state.tab
    BackHandler(state.earningsPage || state.settings || article != null || tab != MainTab.HOME, onBack = state::navigateBack)
    val atRoot = state.session != null && !state.earningsPage && !state.settings && article == null && state.fund == null
    Scaffold(snackbarHost = {
        SnackbarHost(snackbar, Modifier.padding(bottom = if (atRoot) 80.dp else 0.dp))
    }, modifier = Modifier.imePadding()) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            if (state.session == null) Login(state)
            else {
                val pages = rememberSaveableStateHolder()
                when {
                    state.earningsPage -> ReadingColumn { EarningsScreen(state) }
                    state.settings -> ReadingColumn { Settings(state, state::navigateBack) }
                    article != null && tab != MainTab.NEWS -> ReadingColumn { Detail(state, article, state::navigateBack) }
                    else -> pages.SaveableStateProvider(tab.name) {
                        when (tab) {
                            MainTab.HOME -> TabLayout(state, true) {
                                Dashboard(state)
                            }
                            MainTab.NEWS -> TabLayout(state, article == null) {
                                ListAndDetail(article != null, { Feed(state) }) {
                                    if (article != null) key(article.getString("id")) {
                                        Detail(state, article, state::navigateBack)
                                    }
                                }
                            }
                            MainTab.WATCHLIST -> TabLayout(state, true) {
                                ReadingColumn { Watchlist(state) }
                            }
                            MainTab.FUNDS -> TabLayout(state, state.fund == null) {
                                FundScreen(state, state::navigateBack)
                            }
                            MainTab.HOLDINGS -> HoldingsScreen(state, null, state::navigateBack)
                            MainTab.PROFILE -> TabLayout(state, true) {
                                ReadingColumn { Profile(state, updates) }
                            }
                        }
                    }
                }
            }
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
}

@Composable
internal fun TabLayout(state: BriefState, showBar: Boolean, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth()) { content() }
        if (showBar) {
            HorizontalDivider()
            Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).selectableGroup()) {
                MainTab.entries.forEach { tab ->
                    val selected = state.tab == tab
                    Column(Modifier.weight(1f).selectable(selected, enabled = !state.busy, role = Role.Tab) {
                        state.selectTab(tab)
                    }.heightIn(min = 68.dp).padding(vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center) {
                        Surface(shape = RoundedCornerShape(16.dp),
                            color = if (selected) gold else MaterialTheme.colorScheme.surface,
                            contentColor = if (selected) masthead else muted) {
                            Box(Modifier.size(44.dp, 30.dp), contentAlignment = Alignment.Center) {
                                when (tab) {
                                    MainTab.HOME -> Icon(Icons.Default.Home, null)
                                    MainTab.WATCHLIST -> Icon(Icons.Default.Star, null)
                                    MainTab.FUNDS -> Icon(painterResource(R.drawable.nav_funds), null)
                                    MainTab.HOLDINGS -> Icon(painterResource(R.drawable.nav_book), null)
                                    MainTab.NEWS -> Icon(painterResource(R.drawable.nav_news), null)
                                    MainTab.PROFILE -> Icon(Icons.Default.Person, null)
                                }
                            }
                        }
                        Text(tab.title, Modifier.padding(top = 3.dp), fontSize = 12.sp, lineHeight = 17.sp,
                            color = if (selected) MaterialTheme.colorScheme.onSurface else muted,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium)
                    }
                }
            }
        }
    }
}

@Composable
internal fun RootTitle(title: String, modifier: Modifier = Modifier) {
    Text(title, modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        style = MaterialTheme.typography.headlineLarge)
}

@Composable
internal fun Field(label: String, value: String, secret: Boolean = false, change: (String) -> Unit) {
    OutlinedTextField(value, change, singleLine = true, label = { Text(label) },
        modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None)
}


@Composable
private fun FeedHeader(state: BriefState) {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(Instant.now().label("M 月 d 日   EEEE"), style = MaterialTheme.typography.bodySmall, color = muted)
            Text("今日快讯", style = MaterialTheme.typography.headlineLarge)
        }
        IconButton(state::refresh, enabled = !state.busy) { Icon(Icons.Default.Refresh, "刷新") }
    }
}

@Composable
private fun FeedFilters(state: BriefState) {
    Row(Modifier.fillMaxWidth().padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        FilterChip(state.watch, { state.filter(!state.watch, state.category) },
            { Text("仅自选") }, enabled = !state.busy, shape = RoundedCornerShape(7.dp),
            border = null, colors = FilterChipDefaults.filterChipColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant, labelColor = MaterialTheme.colorScheme.onSurface,
                selectedContainerColor = gold, selectedLabelColor = masthead))
        VerticalDivider(Modifier.padding(start = 10.dp, end = 2.dp).height(18.dp))
        Row(Modifier.horizontalScroll(rememberScrollState()).selectableGroup().padding(end = 10.dp)) {
            sections.forEach { (section, label) ->
                val selected = state.category == section
                Box(Modifier.selectable(selected, enabled = !state.busy, role = Role.Tab) {
                    state.filter(state.watch, section)
                }.heightIn(min = 52.dp).padding(horizontal = 11.dp), contentAlignment = Alignment.Center) {
                    Text(label, Modifier.padding(vertical = 10.dp), fontSize = 15.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                        color = if (selected) MaterialTheme.colorScheme.onSurface else muted)
                    if (selected) Spacer(Modifier.align(Alignment.BottomCenter).size(24.dp, 3.dp)
                        .background(gold, RoundedCornerShape(3.dp)))
                }
            }
        }
    }
}

@Composable
private fun Feed(state: BriefState) {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        FeedHeader(state)
        FeedFilters(state)
        HorizontalDivider()
        val issue = state.feedIssue
        if (issue != null) {
            Surface(Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth(),
                shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.tertiaryContainer) {
                Column(Modifier.padding(14.dp)) {
                    Text(issue, color = warning)
                    if (state.items.isNotEmpty()) Hint("下方为上次加载的内容 · " +
                        Instant.ofEpochSecond(state.feedUpdated).label("MM-dd HH:mm"))
                    TextButton(state::refresh, enabled = !state.busy) { Text("重新加载") }
                }
            }
        } else if (!state.busy && state.items.isEmpty()) {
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
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val density = LocalDensity.current
                val columns = with(density) {
                    ((constraints.maxWidth + 12.dp.roundToPx()) / (360.dp.roundToPx() + 12.dp.roundToPx())).coerceAtLeast(1)
                }
                val inlineTime = (maxWidth - 12.dp * (columns - 1)) / columns - 32.dp < 270.dp * density.fontScale
                LazyVerticalGrid(columns = GridCells.Fixed(columns),
                    contentPadding = PaddingValues(bottom = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(state.items, key = { it.getString("id") }) { row ->
                        val selected = state.article?.optString("id") == row.getString("id")
                        NewsEntry(row, inlineTime, selected, !state.busy) { state.open(row.getString("id")) }
                    }
                    if (state.cursor.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                        TextButton(state::next, Modifier.fillMaxWidth(), enabled = !state.busy) { Text("加载更多") }
                    }
                }
            }
        }
    }
}

@Composable
private fun NewsEntry(row: JSONObject, inlineTime: Boolean, selected: Boolean, enabled: Boolean, open: () -> Unit) {
    val palette = MaterialTheme.colorScheme
    val important = row.getInt("importance") >= 70
    val time = remember(row) { Instant.ofEpochSecond(row.getLong("published")).label("HH:mm") }
    val metadata = remember(row, inlineTime) {
        val category = sections[row.optString("category")]?.takeUnless { it == "全部" }
        listOfNotNull(if (inlineTime) time else null, if (inlineTime && important) "重磅" else null,
            row.getString("source"), category).joinToString(" · ")
    }
    val names = remember(row) {
        val stocks = row.getJSONArray("stocks")
        List(minOf(3, stocks.length())) { stocks.getJSONObject(it).getString("name") }
            .filter(String::isNotBlank).joinToString("  ·  ")
    }
    Surface(onClick = open, enabled = enabled, modifier = Modifier.fillMaxWidth(),
        color = if (selected) palette.secondaryContainer else palette.surface) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth().padding(vertical = 14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!inlineTime) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(time, color = palette.onSurface, fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 21.sp)
                        if (important) Surface(color = gold, shape = RoundedCornerShape(4.dp)) {
                            Text("重磅", Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                color = masthead, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
                        }
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(metadata, style = MaterialTheme.typography.bodySmall,
                        color = if (inlineTime && important) warning else muted)
                    Text(row.getString("title"), style = MaterialTheme.typography.titleMedium)
                    if (names.isNotEmpty()) Text(names,
                        style = MaterialTheme.typography.bodySmall, color = muted)
                }
            }
            HorizontalDivider(thickness = 0.5.dp)
        }
    }
}

@Composable
internal fun PageHeader(title: String, back: () -> Unit) {
    Row(Modifier.heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回", tint = accent) }
        Text(title, style = MaterialTheme.typography.titleLarge)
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
                    labels.joinToString("  ·  "), color = accent, fontSize = 13.sp)
            }
            HorizontalDivider()
            val content = row.getString("content")
            if (document != null) {
                val count = document.optInt("page_count")
                val isPdf = document.optString("kind") == "pdf"
                if (count > 0) {
                    val ocrCount = document.getJSONArray("ocr_pages").length()
                    val label = if (isPdf) "PDF · $count 页" else "披露平台正文 · $count 段"
                    Text(label + if (ocrCount > 0) " · $ocrCount 页含 OCR，请核对数字" else "",
                        color = accent, fontWeight = FontWeight.SemiBold)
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
            Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.primaryContainer) {
                Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text("AI 解读", color = accent, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                    if (!row.canExplain()) {
                        val missing = document?.optJSONArray("missing_pages")
                        val reason = if (missing != null && missing.length() > 0) {
                            val unit = if (document.optString("kind") == "pdf") "页" else "段"
                            "缺少第 " + (0 until minOf(8, missing.length())).joinToString("、") { missing.getInt(it).toString() } +
                                (if (missing.length() > 8) " 等" else " ") + unit
                        } else "正文尚未完整取得"
                        Text("$reason，已暂停解读，避免浪费模型额度。", color = muted, fontSize = 14.sp)
                    } else if (document != null) {
                        val unit = if (document.optString("kind") == "pdf") "页" else "段"
                        Text("选择要解读的$unit，按原编号引用。最多发送 4000 字符。", color = muted, fontSize = 13.sp)
                        ExplainButton(state, "公告摘录", pages = document.optInt("page_count"), unit = unit) { _, n ->
                            documentEvidence(row, n)
                        }
                        state.legacyAnalysis?.let {
                            Hint("旧版缓存 · 基于当时正文开头，未按本次选页生成")
                            Text(it, lineHeight = 26.sp)
                        }
                    } else if (state.model.valid()) {
                        val result = remember(row) { BringIntoViewRequester() }
                        var requested by remember(row) { mutableStateOf(false) }
                        LaunchedEffect(state.busy, requested) {
                            if (requested && !state.busy) {
                                if (state.analysis != null) result.bringIntoView()
                                requested = false
                            }
                        }
                        state.analysis?.let {
                            ExplanationContent(it, Modifier.bringIntoViewRequester(result))
                            Hint("已加密缓存。AI 解读可能有误，请核对原文，不作为交易指令。")
                        } ?: Hint("先说怎么做，再解释原因和风险。")
                        state.legacyAnalysis?.let {
                            Hint("旧版缓存 · 可查看原解读，按新格式生成会消耗额度。")
                            Text(it, lineHeight = 26.sp)
                        }
                        val scope = if (content.length > 4000) "正文前 4000 个字符" else "正文"
                        Hint("点击后将标题、来源、关联股票和${scope}发送到 " + Uri.parse(state.model.base).host +
                            "，消耗 " + state.model.name + " 的额度。")
                        Button({ requested = true; state.analyze() }, enabled = !state.busy) {
                            Text(when {
                                state.busy -> "正在解读…"
                                state.analysis != null -> "重新解读"
                                state.legacyAnalysis != null -> "按新格式解读"
                                else -> "生成解读"
                            })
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
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Section("行业与提醒") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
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
                            "股票和行业都留空时汇总全部资讯。系统后台调度可能延迟提醒。", color = muted, fontSize = 13.sp)
                    }
                    Button({ state.saveReminders(industries, enabled, time) }, enabled = !state.busy) {
                        Text("保存行业与提醒")
                    }
                }
            }
            Section("我的模型") {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("模型名称可手动输入，或填好 HTTPS 地址和密钥后点右侧箭头选择。密钥加密保存在本机。", color = muted, fontSize = 14.sp)
                    Field("服务地址（含 /v1 等路径）", base) {
                        if (it != base) secret = ""
                        base = it
                    }
                    Field("API Key", secret, true) { secret = it }
                    key(config.base, config.key) {
                        ModelPicker(config, name, !state.busy) { name = it }
                    }
                    Row {
                        Button({ state.saveModel(config) }, enabled = config.valid() && !state.busy) { Text("保存模型") }
                        if (state.model.valid()) TextButton({ state.saveModel(null) }, enabled = !state.busy) { Text("删除配置") }
                    }
                }
            }
            TextButton(state::checkSources, enabled = !state.busy) { Text("查看采集状态") }
            state.sources.forEach { item ->
                val last = item.optLong("last_ok")
                val stamp = if (last > 0) Instant.ofEpochSecond(last).label("MM-dd HH:mm") else "尚未成功"
                val daily = item.optJSONObject("last_24h")
                val latest = item.optLong("latest_published")
                val problem = item.optString("message")
                val next = if (item.optInt("failures") > 0)
                    "，预计 " + Instant.ofEpochSecond(item.getLong("next_try")).label("HH:mm") + " 重试" else ""
                Surface(shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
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
                        if (problem.isNotBlank()) Text(problem + next, color = warning, fontSize = 13.sp)
                    }
                }
            }

        }
    }
}


@Composable
private fun Profile(state: BriefState, updates: AppUpdates) {
    Column {
        RootTitle("我的")
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Section("当前账号") {
                Text(state.session?.email.orEmpty(), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(12.dp))
                OutlinedButton({ state.settings = true }, Modifier.fillMaxWidth(), enabled = state.ready && !state.busy,
                    shape = RoundedCornerShape(10.dp)) {
                    Icon(Icons.Default.Settings, null)
                    Spacer(Modifier.width(8.dp))
                    Text("行业、提醒与模型设置")
                }
                if (!state.ready && !state.busy) TextButton(state::refresh) { Text("重新加载账号设置") }
            }
            Section("应用与更新") {
                ServiceCheck(state)
                Button({ updates.checkVersion(true) }, Modifier.fillMaxWidth(), enabled = !updates.checking,
                    shape = RoundedCornerShape(8.dp), colors = actionColors()) {
                    Text(if (updates.checking) "检查中…" else "检查更新")
                }
            }
            TextButton(state::logout, enabled = !state.busy) { Text("退出登录", color = MaterialTheme.colorScheme.error) }
        }
    }
}
