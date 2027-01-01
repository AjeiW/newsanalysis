package cn.newsanalysis.brief

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.json.JSONObject
import kotlin.math.abs

internal fun JSONObject.reviewExpired(now: Long) = now >= getLong("expires")

private fun JSONObject.texts(key: String): List<String> {
    val values = optJSONArray(key) ?: return emptyList()
    return List(values.length()) { values.getString(it) }
}

internal data class ReviewMetric(val value: Double?, val limit: Double?, val over: Boolean) {
    val fraction get() = value?.let { (abs(it) / 100).coerceAtMost(1.0).toFloat() }
}

internal fun reviewMetrics(review: JSONObject): Pair<ReviewMetric, ReviewMetric> {
    val book = review.getJSONObject("book")
    val plan = book.optJSONObject("plan")
    val code = review.getString("code")
    val pos = book.rows("positions").first { it.getString("code") == code }
    fun JSONObject?.number(key: String) = this?.optDouble(key)?.takeIf { it.isFinite() }
    val weight = pos.number("weight").takeIf { book.optBoolean("complete") }
    val cap = plan.number("max_weight")
    val loss = review.getJSONObject("exposure").optJSONObject("drawdowns").number(code)
    val tolerance = plan.number("max_loss")
    // The server checks unrounded market values before displaying a rounded portfolio weight.
    return ReviewMetric(weight, cap, weight != null && cap != null && pos.optBoolean("over")) to
        ReviewMetric(loss, tolerance, loss != null && tolerance != null && abs(loss) > tolerance)
}

@Composable
private fun Comparison(label: String, metric: ReviewMetric) {
    val ink = if (metric.over) warning else MaterialTheme.colorScheme.onSurface
    val fraction = metric.fraction
    Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ReviewLine(label, metric.value?.let { it.fmt() + "%" } ?: "待核实", ink)
        if (fraction != null && metric.limit != null) {
            val track = MaterialTheme.colorScheme.outlineVariant
            val bar = if (metric.over) warning else MaterialTheme.colorScheme.secondary
            val tick = MaterialTheme.colorScheme.onSurface
            Canvas(Modifier.fillMaxWidth().height(16.dp).padding(horizontal = 3.dp)) {
                val start = Offset(0f, center.y)
                val end = size.width * (metric.limit / 100).toFloat().coerceIn(0f, 1f)
                drawLine(track, start, Offset(size.width, center.y), 6.dp.toPx(), StrokeCap.Round)
                if (fraction > 0f) drawLine(bar, start, Offset(size.width * fraction, center.y),
                    6.dp.toPx(), StrokeCap.Round)
                drawLine(tick, Offset(end, 0f), Offset(end, size.height), 2.dp.toPx())
            }
        }
        if (metric.limit != null) {
            val limit = "个人上限 " + metric.limit.fmt() + "%"
            if (metric.over) Hint("$limit  ·  已超限", warning) else Hint(limit)
        } else if (fraction != null) Hint("未设置个人上限")
    }
}

@Composable
private fun ReviewLine(label: String, value: String, color: Color = MaterialTheme.colorScheme.onSurface) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth.value < 285 * LocalDensity.current.fontScale) {
            Column {
                Text(label, style = MaterialTheme.typography.bodyMedium, color = muted)
                Text(value, style = MaterialTheme.typography.titleMedium, color = color)
            }
        } else Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = muted)
            Text(value, style = MaterialTheme.typography.titleMedium, color = color)
        }
    }
}

@Composable
private fun EvidenceSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Surface(shape = MaterialTheme.shapes.medium) {
        Column {
            Row(Modifier.fillMaxWidth().semantics { stateDescription = if (expanded) "已展开" else "已收起" }
                .clickable(role = Role.Button) { expanded = !expanded }.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Icon(if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, null)
            }
            if (expanded) Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp), content = content)
        }
    }
}

@Composable
internal fun ReviewScreen(review: JSONObject, history: Boolean, state: BriefState, delete: () -> Unit) {
    val book = review.getJSONObject("book")
    val code = review.getString("code")
    val study = review.getJSONObject("study")
    val exposure = review.getJSONObject("exposure")
    val (weight, drawdown) = remember(review) { reviewMetrics(review) }
    val risks = remember(review) { review.texts("risks") }
    val limits = remember(review) { review.texts("limits") }
    var expired by remember(review) { mutableStateOf(review.reviewExpired(System.currentTimeMillis() / 1000)) }
    LaunchedEffect(review, state.foregroundVersion) {
        if (!history && !expired) {
            delay((review.getLong("expires") * 1000 - System.currentTimeMillis()).coerceIn(0, 900000))
            expired = true
        }
    }
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text(review.getString("name"), style = MaterialTheme.typography.titleMedium)
            Hint(code + "  ·  估值日 " + review.getString("cutoff").ifBlank { "待核实" })
        }
        item {
            Surface(color = masthead, contentColor = Color.White, shape = MaterialTheme.shapes.medium) {
                Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val status = when {
                        history -> "历史评估 · 仅供回看"
                        expired -> "评估已失效 · 请重新评估"
                        else -> "评估结论"
                    }
                    Text(status, color = gold, style = MaterialTheme.typography.labelLarge)
                    Text(review.getString("action"), style = MaterialTheme.typography.titleLarge)
                    val counts = listOfNotNull(
                        if (risks.isNotEmpty()) "${risks.size} 项风险" else null,
                        if (limits.isNotEmpty()) "${limits.size} 项待核实" else null
                    )
                    if (counts.isNotEmpty()) Text(counts.joinToString("   ·   "), style = MaterialTheme.typography.bodyMedium)
                    Text("生成于 " + review.reviewCreated(), color = Color.White.copy(alpha = .76f),
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        item {
            Section("风险与资金") {
                Comparison("组合占比", weight)
                Spacer(Modifier.height(14.dp))
                Comparison("基金近 60 日最大回撤", drawdown)
                HorizontalDivider(Modifier.padding(vertical = 14.dp))
                ReviewLine("现金缺口", if (book.isNull("gap")) "待核实" else book.getString("gap") + " 元")
                Spacer(Modifier.height(8.dp))
                ReviewLine("当时卖出条件", review.getString("status"))
                if (!history && !expired) {
                    Spacer(Modifier.height(6.dp))
                    Hint("最晚有效至 " + review.stamp("expires") + "，持仓、计划、行情或渠道变化即失效。")
                }
            }
        }
        if (risks.isNotEmpty() || limits.isNotEmpty()) item {
            Section(if (risks.isEmpty()) "待核实" else "风险提示") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (s in risks) Text("• $s", color = warning)
                    if (risks.isNotEmpty() && limits.isNotEmpty()) {
                        HorizontalDivider()
                        Text("待核实", style = MaterialTheme.typography.titleMedium)
                    }
                    for (s in limits) Text("• $s")
                }
            }
        }
        item {
            ExplainButton(state, "风险与缺口", allowPersonal = true) { personal, _ ->
                reviewEvidence(review, personal)
            }
        }
        item {
            EvidenceSection("判断依据与卖出条件") {
                val pos = book.rows("positions").first { it.getString("code") == code }
                for (s in review.texts("reasons")) Text(s)
                if (!pos.optBoolean("etf"))
                    FundLine("赎回费估算", if (pos.isNull("fee")) "待核实" else pos.getString("fee") + " 元")
                review.rows("checks").flatMap { it.texts("reasons") }.distinct().forEach { Hint(it) }
                Hint("仅核对各批次退出条件，最晚至 " + review.stamp("expires") +
                    "。持仓、计划、行情或渠道变化即失效。此处不下单。")
                Hint(review.getString("version") + " · " + study.optString("version", "无回测"))
            }
        }
        item {
            EvidenceSection("资金计划与组合持仓") {
                book.optJSONObject("plan")?.let {
                    FundLine("现金 / 计划用款", it.getString("cash") + " / " + it.getString("need") + " 元")
                    if (!it.isNull("due")) FundLine("用款日", it.getString("due"))
                    FundLine("可接受回撤", it.getString("max_loss") + "%")
                }
                for (p in book.rows("positions")) {
                    HorizontalDivider()
                    Text(p.optString("name").ifBlank { p.getString("code") }, fontWeight = FontWeight.Medium)
                    FundLine(p.getString("code"), p.getString("shares") + " 份 · 成本 " + p.getString("cost"))
                    if (p.has("value")) Hint("参考市值 " + p.getString("value") + " 元 · 浮盈亏 " + p.getString("profit") + " 元")
                }
            }
        }
        item {
            EvidenceSection("持仓重叠与行业") {
                if (exposure.isNull("period")) Hint("没有可核实的同季行业披露。")
                else {
                    Hint("报告期 " + exposure.getString("period") + " · 行业数据覆盖组合 " + exposure.getString("coverage") + "%")
                    Hint("展示已披露权重对组合的贡献，未覆盖部分不推算。")
                    val filings = exposure.getJSONObject("filings")
                    for (c in filings.keys()) {
                        val f = filings.getJSONObject(c)
                        if (f.getString("period") == exposure.getString("period"))
                            Hint(c + " 披露于 " + f.getString("published"))
                    }
                    for (r in exposure.rows("industries")) FundLine(r.getString("name"), r.getString("weight") + "%")
                    for (r in exposure.rows("overlap")) FundLine(r.getString("name"), r.texts("funds").joinToString("、"))
                    if (exposure.rows("overlap").isEmpty()) Hint("同期已披露的前十重仓股未检出重叠，不能排除其他重复持仓。")
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Hint("与该基金的 60 日收益相关系数，仅含日期对齐的样本。")
                for (r in exposure.rows("correlations")) FundLine(r.getString("code"), r.getDouble("value").fmt(3))
                if (exposure.rows("correlations").isEmpty()) Hint("暂无可对照的基金样本。")
            }
        }
        item {
            EvidenceSection("回测与观察依据") {
                Hint("已连续留存 " + study.getInt("observations") + " 个交易日。收益已扣模拟费用，历史情景可能含事后修订。")
                for ((key, label) in listOf("scenarios" to "历史留出段", "paper" to "逐日观察")) {
                    val rows = study.rows(key)
                    if (rows.isEmpty()) continue
                    Text(label, fontWeight = FontWeight.Bold)
                    Hint(study.getString(if (key == "paper") "paper_start" else "holdout_start") +
                        " 至 " + study.getString("end"))
                    for (r in rows) FundLine(r.getString("name"), r.netResult())
                }
                for (warning in study.texts("warnings")) Hint(warning)
            }
        }
        item { TextButton(delete) { Text("删除这份评估快照") } }
    }
}
