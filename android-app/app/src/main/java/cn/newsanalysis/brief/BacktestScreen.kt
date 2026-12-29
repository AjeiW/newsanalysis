package cn.newsanalysis.brief

import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject

private val colors: List<Color> @Composable get() = listOf(accent, MaterialTheme.colorScheme.secondary, warning)

internal fun JSONObject.netResult(): String =
    if (getInt("trades") == 0) "未成交" else getDouble("gain").fmt() + "%"

internal fun JSONObject.returnCurve(): List<Double> {
    val values = getJSONArray("curve")
    return List(values.length()) { values.getDouble(it) }
}

@Composable
internal fun BacktestScreen(fund: JSONObject, state: BriefState, back: () -> Unit) {
    val code = fund.getString("code")
    var response by remember(code) { mutableStateOf<JSONObject?>(null) }
    var observed by rememberSaveable(code) { mutableStateOf(false) }
    var segment by rememberSaveable(code) { mutableIntStateOf(2) }
    fun refresh() {
        response = null
        state.loadMarket(code, "backtest") { response = it }
    }
    LaunchedEffect(code) { refresh() }
    Column {
        Row {
            Box(Modifier.weight(1f)) { PageHeader("$code · 策略回测", back) }
            TextButton(::refresh, enabled = !state.busy) { Text("刷新") }
        }
        val data = response
        if (data == null) {
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(if (state.busy) "正在核对交易日和模拟成本…" else state.message.ifBlank { "读取失败，请刷新。" },
                Modifier.padding(16.dp))
            return@Column
        }
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!observed, { observed = false }, { Text("历史情景") })
            FilterChip(observed, { observed = true }, { Text("逐日观察") })
        }
        val runs = data.rows("scenarios")
        val run = if (observed) data.optJSONObject("paper") else runs.getOrNull(segment)
        key(observed, data) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item {
                    Text(fund.getString("name"), fontWeight = FontWeight.Bold, fontSize = 21.sp)
                    Hint("数据截至 " + data.getString("expected") + "  ·  " + data.getString("version"))
                    val warnings = data.getJSONArray("warnings")
                    for (i in 0 until warnings.length()) Hint(warnings.getString(i), colors[2])
                }
                if (observed) item {
                    Section("连续观察 " + data.getInt("observations") + " 个交易日") {
                        if (!data.isNull("recorded")) Hint("最近记录于 " + data.stamp("recorded") + "（北京时间）")
                        Hint("只回放实际留存的收盘快照。加入自选并保持后端运行可持续采集，缺日后重新累计。")
                        if (run == null) Text("连续留存至少两日后才能回放，当前验证不足。")
                        else Hint("按记录时点检查下一交易日申报资格。缺少渠道快照会跳过交易。")
                    }
                } else item {
                    Hint("以当前可查的历史价格和假设费率测算，无法复原当时全部披露和交易限制。仅作研究。", colors[2])
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        runs.forEachIndexed { i, part ->
                            FilterChip(i == segment, { segment = i }, { Text(part.getString("name")) })
                        }
                    }
                    if (runs.isNotEmpty()) Hint("按时间先后分为 60% / 20% / 20%，各段独立从空仓开始。")
                }
                item {
                    ExplainButton(state, if (observed) "逐日观察" else run?.optString("name") ?: "历史情景") { _, _ ->
                        backtestEvidence(data, run, observed)
                    }
                }
                if (run != null) {
                    val results = run.rows("results")
                    item {
                        Section("扣费后区间收益") {
                            Hint(run.getString("start") + " 至 " + run.getString("end") + "  ·  " + run.getInt("days") + " 日")
                            results.forEachIndexed { i, row ->
                                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(row.getString("name"), color = colors[i])
                                    Text(row.netResult(), fontWeight = FontWeight.SemiBold)
                                }
                            }
                            CurveComparison(results)
                            val label = data.optString(if (observed) "paper_reference" else "reference")
                            Hint(label + "   " + if (run.isNull("index")) "数据不齐" else run.getDouble("index").fmt() + "%")
                            Hint("指数为同期价格涨跌，未计交易成本。短期结果不能证明策略有效。")
                        }
                    }
                    item { key(run) { StrategyDetail(results) } }
                    if (observed) item {
                        Section("双均线条件成立后的基金表现") {
                            Hint("按实际留存的连续日期统计，允许样本重叠，未扣费。")
                            for (diag in run.rows("diagnostics")) {
                                val count = diag.getInt("count")
                                val label = if (count == 0) "暂无到期样本"
                                    else diag.getDouble("average").fmt() + "%  ·  $count 次"
                                FundLine(diag.getInt("days").toString() + " 日后均值", label)
                            }
                        }
                    }
                }
                item { Assumptions(data, observed) }
            }
        }
    }
}

@Composable
private fun CurveComparison(results: List<JSONObject>) {
    val lines = remember(results) { results.map { it.returnCurve() } }
    val high = lines.maxOf { it.max() }
    val low = lines.minOf { it.min() }
    Hint("累计收益范围  " + low.fmt() + "% 至 " + high.fmt() + "%")
    val lineColors = colors
    val grid = MaterialTheme.colorScheme.outlineVariant
    Canvas(Modifier.fillMaxWidth().height(146.dp).padding(vertical = 10.dp)) {
        fun y(amount: Double) = if (high == low) size.height / 2
            else size.height * ((high - amount) / (high - low)).toFloat()
        drawLine(grid, Offset(0f, y(0.0)), Offset(size.width, y(0.0)))
        lines.forEachIndexed { i, line ->
            var from = Offset(0f, y(0.0))
            for (j in 1..line.lastIndex) {
                val to = Offset(size.width * j / line.lastIndex, y(line[j]))
                drawLine(lineColors[i], from, to, 1.6.dp.toPx())
                from = to
            }
        }
    }
}

@Composable
private fun StrategyDetail(results: List<JSONObject>) {
    var selected by remember { mutableIntStateOf(0) }
    val row = results[selected]
    Section("成交与成本") {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            results.forEachIndexed { index, result ->
                FilterChip(selected == index, { selected = index }, { Text(result.getString("name")) })
            }
        }
        FundLine("成交次数", row.getInt("trades").toString())
        if (row.getInt("trades") > 0) {
            FundLine("最大回撤", row.getDouble("drawdown").fmt() + "%")
            FundLine("双边换手率", row.getDouble("turnover").fmt() + "%")
            FundLine("交易费用", row.getDouble("fees").fmt() + " 元")
            FundLine("价差与滑点", row.getDouble("friction").fmt() + " 元")
        }
        val skipped = row.getJSONObject("skipped")
        for (reason in skipped.keys()) Hint("跳过 " + skipped.getInt(reason) + " 次 · " + reason, colors[2])
        if (row.getInt("trades") == 0 && skipped.length() == 0) Hint("本段没有触发成交。")
        for (event in row.rows("events").asReversed()) {
            HorizontalDivider(Modifier.padding(vertical = 9.dp))
            Text(event.getString("day") + "  " + event.getString("side") + "  " +
                event.getDouble("shares").fmt() + " 份", fontWeight = FontWeight.SemiBold)
            Hint("信号数据日 " + event.getString("signal") + "  ·  成交价 " + event.getDouble("price").fmt(4))
            Hint("费用和摩擦 " + (event.getDouble("fee") + event.getDouble("impact")).fmt() + " 元" +
                if (event.isNull("confirm")) "" else "  ·  预计确认 " + event.getString("confirm"))
        }
    }
}

@Composable
private fun Assumptions(data: JSONObject, observed: Boolean) {
    Section("模拟口径") {
        Hint("初始资金 " + data.getInt("capital") + " 元。双均线比较 20 日与 60 日均值，动量检查近 20 日收益是否为正。条件成立时持有，否则空仓。按下一交易日模拟，期末按市值计，不强制卖出。")
        if (data.getBoolean("etf")) {
            Hint("ETF 用未复权开盘价，100 份起，双向各计佣金万分之 2.5（最低 5 元）、半价差与滑点各万分之 2。无成交或开盘偏离达到 9% 时跳过，未模拟真实排队。")
        } else {
            Hint("场外按申报日净值计价，假设 T+1 确认、赎回款 T+3 可用。确认日之前及当天不卖出。")
            Hint(if (observed) "限天天基金。按截止前记录的申赎状态、限额及原费率模拟。"
                else "假设开放，申购费 0.15%，持有不足 7 天赎回费 1.5%，其余 0.5%。实际渠道可能不同。")
        }
        Hint("双边换手率为成交总额除以初始资金。现金分红计入资产，不回投。仅覆盖当前基金，存在存续样本偏差。")
        if (!observed) Hint(data.getString("source") + " · 基金数据 / " + data.getString("index_source") + " · 指数")
        Hint("不提交真实订单，不调用模型，不构成买卖建议。")
    }
}
