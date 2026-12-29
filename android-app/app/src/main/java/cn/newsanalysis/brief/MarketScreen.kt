package cn.newsanalysis.brief

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale


internal fun Double.fmt(digits: Int = 2) = String.format(Locale.ROOT, "%." + digits + "f", this)

internal fun JSONObject.rows(key: String): List<JSONObject> {
    val a = optJSONArray(key) ?: return emptyList()
    return List(a.length()) { a.getJSONObject(it) }
}

internal fun JSONObject.stamp(key: String): String {
    val t = optLong(key)
    return if (t > 0) Instant.ofEpochSecond(t).atOffset(ZoneOffset.ofHours(8))
        .format(DateTimeFormatter.ofPattern("MM-dd HH:mm")) else "未取得"
}

internal fun normalized(rows: List<JSONObject>, key: String): List<Double> {
    if (rows.isEmpty() || rows.any { it.isNull(key) || !(it.optDouble(key) > 0) }) return emptyList()
    val start = rows.first().getDouble(key)
    return rows.map { (it.getDouble(key) / start - 1) * 100 }
}

internal fun barAt(fraction: Float, count: Int) = (fraction * count).toInt().coerceIn(0, count - 1)

@Composable
internal fun Hint(text: String, color: Color = muted) {
    Text(text, fontSize = 13.sp, color = color, lineHeight = 19.sp)
}

@Composable
internal fun MarketScreen(item: JSONObject, state: BriefState, back: () -> Unit) {
    val code = item.getString("code")
    val etf = item.getString("market") == "场内 ETF"
    var portfolio by rememberSaveable(code) { mutableStateOf(false) }
    var response by remember(code, portfolio) { mutableStateOf<JSONObject?>(null) }
    fun load() {
        response = null
        state.loadMarket(code, if (portfolio) "portfolio" else "analysis") { response = it }
    }
    LaunchedEffect(code, portfolio) { load() }
    Column {
        Row {
            Box(Modifier.weight(1f)) { PageHeader("$code · 基金分析", back) }
            TextButton(::load, enabled = !state.busy) { Text("刷新") }
        }
        if (!etf) Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!portfolio, { portfolio = false }, { Text("收益风险") }, enabled = !state.busy)
            FilterChip(portfolio, { portfolio = true }, { Text("季度持仓与变动") }, enabled = !state.busy)
        }
        val data = response
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (data == null) {
            Text(if (state.busy) "正在核对数据…" else "未能读取，请刷新重试。", Modifier.padding(18.dp))
            return@Column
        }
        key(portfolio) {
            LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item {
                    Text(item.getString("name"), fontWeight = FontWeight.Bold, fontSize = 21.sp)
                    val warnings = data.getJSONArray("warnings")
                    for (i in 0 until warnings.length()) Hint(warnings.getString(i), warning)
                }
                item {
                    ExplainButton(state, if (portfolio) "季度披露" else "收益风险") { _, _ ->
                        marketEvidence(data, portfolio)
                    }
                }
                if (portfolio) {
                    item { Disclosures(data) }
                } else {
                    item { Performance(data, etf) }
                    if (etf) item { Premium(data) }
                    item {
                        Hint("天天基金 · 净值核对 " + data.stamp("nav_checked"))
                        Hint(data.getString("source") + (if (etf) " · 日线 " else " · 分红拆分 ") + data.stamp("checked"))
                        Hint(data.getString("index_source") + " · 指数 " + data.stamp("index_checked") + "（北京时间）")
                    }
                }
            }
        }
    }
}

@Composable
private fun Performance(data: JSONObject, etf: Boolean) {
    val periods = remember(data) { data.rows("periods") }
    var days by rememberSaveable { mutableIntStateOf(60) }
    val period = periods.find { it.getInt("days") == days } ?: periods.lastOrNull()
    val n = period?.getInt("days") ?: 60
    val points = remember(data, n) { data.rows("points").takeLast(n + 1) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Section("区间表现") {
            Hint("应更新至 " + data.getString("expected") + "  ·  实际 " + data.getString("last").ifBlank { "缺失" })
            if (period == null) {
                Text("连续有效数据不足，暂停区间计算。")
            } else {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    periods.forEach {
                        val length = it.getInt("days")
                        FilterChip(n == length, { days = length }, { Text("$length 日") })
                    }
                }
                Text(period.getDouble("gain").fmt() + "%", fontSize = 32.sp, fontWeight = FontWeight.Bold, color = accent)
                Hint(if (etf) "前复权收盘价收益" else "含分红再投资及份额折算的净值收益", accent)
                val compare = !period.isNull("reference")
                Hint(data.getString("reference") + if (compare) "   " + period.getDouble("reference").fmt() + "%" else " · 缺数据", MaterialTheme.colorScheme.secondary)
                ReturnGraph(points)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Hint(period.getString("start"))
                    Hint(data.getString("last"))
                }
                HorizontalDivider(Modifier.padding(vertical = 10.dp))
                FundLine("相对收益", if (compare) period.getDouble("excess").fmt() + " 个百分点" else "待核实")
                FundLine("最大回撤", period.getDouble("drawdown").fmt() + "%")
                FundLine("年化波动率", period.getDouble("volatility").fmt() + "%")
                if (etf) {
                    FundLine("日均成交量", (period.getDouble("avg_lots") / 1e4).fmt() + " 万手")
                    FundLine("日均成交额", if (period.isNull("avg_amount")) "未提供"
                        else (period.getDouble("avg_amount") / 1e8).fmt() + " 亿元")
                }
                Hint("按交易日计算，波动率取日收益样本标准差 × √252。未扣交易费用，不构成买卖建议。")
            }
        }
        if (etf) {
            val bars = remember(data, n) { data.rows("bars").takeLast(n) }
            if (bars.isNotEmpty()) Section("日 K 线 · 成交量") {
                Candles(bars)
                val ma = data.getJSONObject("averages")
                for (length in listOf("20", "60")) if (!ma.isNull(length))
                    FundLine("前复权 MA$length", ma.getDouble(length).fmt(4))
                Hint("K 线使用未复权成交价，均线使用前复权价。红涨绿跌，平盘为灰色。仅显示有记录的日期。")
            }
        }
    }
}

@Composable
private fun ReturnGraph(points: List<JSONObject>) {
    val fund = remember(points) { normalized(points, "value") }
    val index = remember(points) { normalized(points, "reference") }
    if (fund.size < 2) return
    val high = (fund + index).max()
    val low = (fund + index).min()
    Hint("区间累计收益   " + low.fmt() + "% 至 " + high.fmt() + "%")
    val fundColor = accent
    val benchmark = MaterialTheme.colorScheme.secondary
    val grid = MaterialTheme.colorScheme.outlineVariant
    Canvas(Modifier.fillMaxWidth().height(145.dp).padding(vertical = 10.dp)) {
        fun y(v: Double) = if (high == low) size.height / 2 else size.height * ((high - v) / (high - low)).toFloat()
        drawLine(grid, Offset(0f, y(0.0)), Offset(size.width, y(0.0)), 1.dp.toPx())
        for ((values, color) in listOf(index to benchmark, fund to fundColor)) {
            var prev = Offset(0f, y(0.0))
            values.forEachIndexed { i, v ->
                val next = Offset(size.width * i / values.lastIndex, y(v))
                drawLine(color, prev, next, 1.7.dp.toPx())
                prev = next
            }
        }
    }
}

@Composable
private fun Candles(bars: List<JSONObject>) {
    var selected by remember(bars) { mutableIntStateOf(bars.lastIndex) }
    val highest = bars.maxOf { it.getDouble("high") }
    val lowest = bars.minOf { it.getDouble("low") }
    val maxVolume = bars.maxOf { it.getDouble("lots") }.coerceAtLeast(1.0)
    Hint("最高 " + highest.fmt(3) + "    最低 " + lowest.fmt(3) + "    点击图表查看当日")
    val falling = MaterialTheme.colorScheme.secondary
    val selection = accent
    val grid = MaterialTheme.colorScheme.outlineVariant
    val rising = MaterialTheme.colorScheme.error
    val unchanged = muted
    Canvas(Modifier.fillMaxWidth().height(195.dp).padding(vertical = 10.dp).pointerInput(bars) {
        detectTapGestures { selected = barAt(it.x / size.width, bars.size) }
    }) {
        val step = size.width / bars.size
        val width = (step * .68f).coerceAtLeast(1f)
        fun y(v: Double) = if (highest == lowest) size.height * .35f
            else size.height * .70f * ((highest - v) / (highest - lowest)).toFloat()
        drawLine(grid, Offset(0f, size.height * .77f), Offset(size.width, size.height * .77f))
        bars.forEachIndexed { i, b ->
            val x = step * (i + .5f)
            val open = b.getDouble("open")
            val close = b.getDouble("close")
            val color = when {
                close > open -> rising
                close < open -> falling
                else -> unchanged
            }
            if (selected == i) drawLine(selection.copy(alpha = .16f), Offset(x, 0f), Offset(x, size.height), step)
            drawLine(color, Offset(x, y(b.getDouble("high"))), Offset(x, y(b.getDouble("low"))))
            drawLine(color, Offset(x, y(open)), Offset(x, y(close)), width)
            if (open == close) drawLine(color, Offset(x - width / 2, y(open)), Offset(x + width / 2, y(open)))
            drawLine(color, Offset(x, size.height), Offset(x, size.height * (1f - .20f *
                (b.getDouble("lots") / maxVolume).toFloat())), width)
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Hint(bars.first().getString("day"))
        Hint(bars.last().getString("day"))
    }
    val row = bars[selected]
    Text(row.getString("day"), fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp))
    FundLine("开盘 / 收盘", row.getDouble("open").fmt(3) + " / " + row.getDouble("close").fmt(3))
    FundLine("最高 / 最低", row.getDouble("high").fmt(3) + " / " + row.getDouble("low").fmt(3))
    FundLine("成交量", row.getLong("lots").toString() + " 手")
    FundLine("成交额", if (row.isNull("amount")) "未提供" else (row.getDouble("amount") / 1e8).fmt(4) + " 亿元")
}

@Composable
private fun Premium(data: JSONObject) {
    Section("收盘折溢价") {
        if (data.has("close"))
            FundLine("收盘价", data.getString("last") + "  ·  " + data.getDouble("close").fmt(3))
        if (data.has("nav"))
            FundLine("单位净值", data.getString("nav_day") + "  ·  " + data.getDouble("nav").fmt(4))
        if (data.has("lag"))
            FundLine("收盘日 − 净值日", data.getInt("lag").toString() + " 个自然日")
        FundLine("折溢价", if (data.isNull("premium")) "待核实" else data.getDouble("premium").fmt(3) + "%")
        Hint("仅比较同日收盘价与单位净值。正值为溢价，负值为折价，不代表盘中估值。")
    }
}

@Composable
private fun Disclosures(data: JSONObject) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Section("季报重仓股") {
            if (data.has("period")) {
                FundLine("持仓截止", data.getString("period"))
                FundLine("公告披露", data.getString("published"))
                Hint("按占基金净值比例展示，最多十只。披露时间精确到日，不能代表当前持仓。")
                data.rows("stocks").forEach {
                    FundLine(it.getString("name"), it.getString("code") + "   " + it.getDouble("weight").fmt() + "%")
                }
                Hint("公告编号 " + data.getString("announcement"))
                Hint("天天基金 · 持仓核对 " + data.stamp("holdings_checked"))
            } else Hint("未能核实持仓与对应季报披露日期。")
        }
        if (data.rows("sectors").isNotEmpty()) Section("同期行业配置 · 占净值") {
            data.rows("sectors").forEach { FundLine(it.getString("name"), it.getDouble("weight").fmt() + "%") }
            Hint("天天基金 · 核对 " + data.stamp("sectors_checked"))
        }
        Section("基金经理变动") {
            data.rows("managers").forEach {
                val end = it.getString("end")
                FundLine(it.getString("name"), it.getString("start") + if (end == "至今") " 至今" else " 至 $end")
            }
            Hint("天天基金 · 核对 " + data.stamp("managers_checked"))
        }
        Section("净资产规模") {
            data.rows("assets").forEach { FundLine(it.getString("period"), it.getString("assets") + " 亿元") }
            Hint("天天基金 · 核对 " + data.stamp("assets_checked"))
        }
    }
}
