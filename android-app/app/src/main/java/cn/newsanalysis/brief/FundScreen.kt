package cn.newsanalysis.brief

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter


internal data class NavPoint(val date: LocalDate, val unit: String, val total: String, val change: String)

private fun JSONObject.value(key: String) =
    if (isNull(key)) "—" else optString(key).ifBlank { "—" }

internal fun navPoints(item: JSONObject): List<NavPoint> {
    val array = item.getJSONArray("navs")
    return List(array.length()) { i ->
        val row = array.getJSONObject(i)
        NavPoint(LocalDate.parse(row.getString("day")), row.getString("unit"), row.value("total"),
            if (row.isNull("change")) "—" else row.getString("change") + "%")
    }
}

internal fun navRange(points: List<NavPoint>, months: Int): List<NavPoint> {
    if (points.isEmpty() || months == 0) return points
    val start = points.last().date.minusMonths(months.toLong())
    return points.dropWhile { it.date < start }
}

@Composable
fun FundScreen(state: BriefState, back: () -> Unit) {
    val fund = state.fund
    var qdii by remember { mutableStateOf<JSONObject?>(null) }
    if (qdii != null) {
        HoldingsScreen(state, qdii) { qdii = null }
        return
    }
    var adding by rememberSaveable { mutableStateOf(false) }
    if (adding && fund != null) {
        HoldingsScreen(state, fund) { adding = false }
        return
    }
    ListAndDetail(fund != null, {
        FundList(state) { qdii = it }
    }) {
        if (fund != null) key(fund.getString("code")) {
            FundDetail(fund, state, back) { adding = true }
        }
    }
}

@Composable
private fun FundList(state: BriefState, record: (JSONObject) -> Unit) {
    val focus = LocalFocusManager.current
    fun search() {
        focus.clearFocus()
        state.searchFunds(false)
    }
    Column(Modifier.fillMaxSize()) {
        RootTitle("基金")
        Column(Modifier.padding(horizontal = 18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(state.fundQuery, { state.fundQuery = it.take(64) },
                    modifier = Modifier.weight(1f), singleLine = true, shape = RoundedCornerShape(10.dp),
                    placeholder = { Text("代码、简称或拼音首字母", fontSize = 14.sp) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { search() }))
                Button(::search, enabled = !state.busy, shape = RoundedCornerShape(8.dp), colors = actionColors()) { Text("搜索") }
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FilterChip(state.fundWatch, { state.searchFunds(true) }, { Text("我的自选") }, enabled = !state.busy)
                FilterChip(!state.fundWatch, ::search, { Text("基金搜索") }, enabled = !state.busy)
            }
            val result = state.fundResults
            if (result == null) {
                Text(if (state.busy) "正在读取基金目录…" else "未取得基金目录。", color = muted)
                if (!state.busy) TextButton({ state.searchFunds(state.fundWatch) }) { Text("重新加载") }
                return@Column
            }
            val rows = result.getJSONArray("items")
            if (result.optString("warning").isNotBlank()) Text("目录更新失败，正在使用上次的记录", color = warning)
            if (rows.length() == 0) {
                Text(if (state.fundWatch) "还没有自选基金" else "未找到匹配的基金",
                    modifier = Modifier.padding(top = 36.dp), fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text("输入六位代码或简称，例如 510300 或 沪深300。", color = muted,
                    modifier = Modifier.padding(top = 8.dp))
            }
            key(result) {
                LazyVerticalGrid(columns = GridCells.Adaptive(360.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(9.dp), contentPadding = PaddingValues(bottom = 22.dp)) {
                    items(rows.length()) { index ->
                        val item = rows.getJSONObject(index)
                        val market = item.optString("market")
                        val code = item.getString("code")
                        val selected = state.fund?.optString("code") == code
                        Surface(shape = RoundedCornerShape(10.dp), color = if (selected)
                            MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()
                            .clickable(enabled = !state.busy && market.isNotBlank()) { state.openFund(code) }) {
                            Column(Modifier.padding(16.dp)) {
                                Text(item.getString("name"), fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                                Spacer(Modifier.height(6.dp))
                                val qdii = item.optBoolean("qdii")
                                Text(listOf(code, item.optString("kind"), market.ifBlank { if (qdii) "按净值日估算" else "暂未支持" })
                                    .filter(String::isNotBlank).joinToString("  ·  "), color = muted, fontSize = 13.sp)
                                if (qdii) TextButton({ record(item) }, enabled = !state.busy) { Text("记交易") }
                                if (item.optBoolean("watched") && !state.fundWatch)
                                    Text("已自选", color = accent, fontSize = 12.sp)
                            }
                        }
                    }
                    if (result.optBoolean("more")) item(span = { GridItemSpan(maxLineSpan) }) {
                        Text("已显示前 50 条，请输入更具体的名称或代码。", color = muted)
                    }
                }
            }
        }
    }
}

@Composable
private fun NavGraph(points: List<NavPoint>) {
    var months by rememberSaveable { mutableIntStateOf(3) }
    val data = remember(points, months) { navRange(points, months) }
    val values = remember(data) { data.map { it.unit.toDouble() } }
    val high = values.max()
    val low = values.min()
    val span = (data.last().date.toEpochDay() - data.first().date.toEpochDay()).coerceAtLeast(1)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(1 to "1月", 3 to "3月", 12 to "1年", 36 to "3年", 0 to "全部").forEach { (n, label) ->
            FilterChip(months == n, { months = n }, { Text(label) })
        }
    }
    Text("单位净值    最高 $high    最低 $low", color = muted, fontSize = 13.sp)
    val lineColor = accent
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    Canvas(Modifier.fillMaxWidth().height(150.dp).padding(vertical = 10.dp, horizontal = 4.dp)) {
        for (i in 0..3) {
            val y = size.height * i / 3
            drawLine(gridColor, Offset(0f, y), Offset(size.width, y))
        }
        var prev: Offset? = null
        data.forEachIndexed { i, row ->
            val x = size.width * (row.date.toEpochDay() - data.first().date.toEpochDay()).toFloat() / span
            val y = if (low == high) size.height / 2 else size.height * ((high - values[i]) / (high - low)).toFloat()
            val here = Offset(x, y)
            prev?.let { drawLine(lineColor, it, here, 1.6.dp.toPx()) }
            if (i == data.lastIndex) drawCircle(lineColor, 3.dp.toPx(), here)
            prev = here
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(data.first().date.toString(), fontSize = 12.sp, color = muted)
        Text(data.last().date.toString(), fontSize = 12.sp, color = muted)
    }
}

@Composable
internal fun FundLine(label: String, text: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, Modifier.weight(0.85f), color = muted, fontSize = 14.sp)
        Text(text, Modifier.weight(1.35f), fontSize = 15.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
internal fun Section(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Spacer(Modifier.size(4.dp, 16.dp).background(gold, RoundedCornerShape(2.dp)))
                Text(title, style = MaterialTheme.typography.titleMedium)
            }
            Spacer(Modifier.height(12.dp))
            content()
        }
    }
}

@Composable
private fun FundDetail(item: JSONObject, state: BriefState, back: () -> Unit, addLot: () -> Unit) {
    val code = item.getString("code")
    val profile = item.getJSONObject("profile")
    val points = remember(code, item.getJSONArray("navs")) { navPoints(item) }
    val last = points.lastOrNull()
    val context = LocalContext.current
    var history by rememberSaveable(code) { mutableStateOf(false) }
    var trading by rememberSaveable(code) { mutableStateOf(false) }
    var analysis by rememberSaveable(code) { mutableStateOf(false) }
    var replay by rememberSaveable(code) { mutableStateOf(false) }
    if (replay) {
        BackHandler { replay = false }
        BacktestScreen(item, state) { replay = false }
        return
    }
    if (analysis) {
        BackHandler { analysis = false }
        MarketScreen(item, state) { analysis = false }
        return
    }
    if (trading) {
        BackHandler { trading = false }
        TradeScreen(item, state) { trading = false }
        return
    }
    if (history) {
        BackHandler { history = false }
        Column {
            PageHeader("$code · 历史净值") { history = false }
            Row(Modifier.padding(14.dp)) {
                listOf("日期", "单位净值", "累计净值", "日涨跌").forEach {
                    Text(it, Modifier.weight(if (it == "日期") 1.4f else 1f), fontSize = 14.sp, color = muted)
                }
            }
            LazyColumn {
                items(points.asReversed()) { point ->
                    Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                        Text(point.date.toString(), Modifier.weight(1.4f), fontSize = 13.sp)
                        for (v in listOf(point.unit, point.total, point.change))
                            Text(v, Modifier.weight(1f), fontSize = 13.sp)
                    }
                    HorizontalDivider()
                }
            }
        }
        return
    }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { PageHeader("基金详情", back) }
            TextButton(state::toggleFund, enabled = !state.busy) {
                Text(if (item.getBoolean("watched")) "移出自选" else "＋ 加入自选")
            }
        }
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Surface(shape = RoundedCornerShape(12.dp)) {
                    Column(Modifier.fillMaxWidth().padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("$code  ·  " + item.getString("market") + "  ·  " + item.getString("kind"),
                            color = muted, style = MaterialTheme.typography.bodySmall)
                        Text(item.getString("name"), style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface)
                    }
                }
                if (item.optString("warning").isNotBlank()) Text(item.getString("warning"), color = warning)
                BoxWithConstraints(Modifier.padding(top = 12.dp).fillMaxWidth()) {
                    val paired = maxWidth >= (480 * LocalDensity.current.fontScale.coerceAtLeast(1f)).dp
                    val etf = item.getString("market") == "场内 ETF"
                    Column {
                        ActionPair(paired, { width ->
                            FilledTonalButton({ trading = true }, width, enabled = !state.busy) {
                                Text(if (etf) "场内交易规则与佣金试算" else "申赎规则与费用试算")
                            }
                        }) { width ->
                            Button({ analysis = true }, width, enabled = !state.busy, shape = RoundedCornerShape(9.dp), colors = actionColors()) {
                                Text(if (etf) "日线行情与风险分析" else "收益风险与季度持仓")
                            }
                        }
                        ActionPair(paired, { width ->
                            OutlinedButton({ replay = true }, width, enabled = !state.busy) { Text("策略回测与模拟观察") }
                        }) { width ->
                            OutlinedButton(addLot, width, enabled = !state.busy) { Text("记交易") }
                        }
                    }
                }
            }
            if (last != null) item {
                Section("净值走势") {
                    Text("单位净值  ·  " + last.date, color = muted, fontSize = 13.sp)
                    Text(last.unit, fontSize = 32.sp, fontWeight = FontWeight.Bold, color = accent)
                    Text("累计净值  " + last.total + "      日涨跌  " + last.change, fontSize = 14.sp)
                    if (item.getString("market") == "场内 ETF")
                        Text("此处显示基金净值，场内成交价可能不同。", color = muted, fontSize = 12.sp)
                    NavGraph(points)
                    TextButton({ history = true }) { Text("查看历史净值 · ${points.size} 条") }
                }
            }
            item {
                Section("基金档案") {
                    Text(profile.value("full_name"), fontWeight = FontWeight.Medium)
                    for ((key, label) in listOf("company" to "管理人", "manager" to "基金经理",
                        "inception" to "成立日期", "assets" to "净资产规模",
                        "benchmark" to "业绩比较基准", "target" to "跟踪标的"))
                        FundLine(label, profile.value(key))
                }
            }
            item {
                Section("费率") {
                    for ((key, label) in listOf("management" to "管理费", "custody" to "托管费",
                        "service" to "销售服务费", "max_buy" to "最高申购费", "max_sell" to "最高赎回费"))
                        FundLine(label, profile.value(key))
                    for ((key, label) in listOf("buy" to "申购费率", "sell" to "赎回费率")) {
                        val table = profile.optJSONArray(key) ?: continue
                        if (table.length() == 0) continue
                        HorizontalDivider(Modifier.padding(vertical = 10.dp))
                        Text(label, fontWeight = FontWeight.Bold)
                        for (i in 0 until table.length()) {
                            val row = table.getJSONArray(i)
                            FundLine(row.getString(0), row.getString(1))
                        }
                    }
                    Text("双列费率依次为原费率和天天基金优惠费率。— 表示未提供。场内交易佣金另计。实际费用以基金公告和交易渠道为准。",
                        fontSize = 12.sp, color = muted)
                }
            }
            item {
                val updated = item.optLong("updated")
                val stamp = if (updated > 0) Instant.ofEpochSecond(updated).atOffset(ZoneOffset.ofHours(8))
                    .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")) else "—"
                Text("天天基金  ·  净值采集于 $stamp", fontSize = 13.sp, color = muted)
                Row {
                    for ((prefix, label) in listOf("jbgk" to "档案原文", "jjfl" to "费率原文")) {
                        TextButton({
                            val uri = Uri.parse("https://fundf10.eastmoney.com/${prefix}_$code.html")
                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                                .onFailure { state.message = "无法打开浏览器" }
                        }) { Text(label + " ↗") }
                    }
                }
            }
        }
    }
}
