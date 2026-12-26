package cn.newsanalysis.brief

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.json.JSONObject

internal fun JSONObject.reviewExpired(now: Long) = now >= getLong("expires")

private fun JSONObject.texts(key: String): List<String> {
    val values = optJSONArray(key) ?: return emptyList()
    return List(values.length()) { values.getString(it) }
}

@Composable
internal fun ReviewScreen(review: JSONObject, history: Boolean, state: BriefState, delete: () -> Unit) {
    val book = review.getJSONObject("book")
    val code = review.getString("code")
    val pos = book.rows("positions").first { it.getString("code") == code }
    val study = review.getJSONObject("study")
    val exposure = review.getJSONObject("exposure")
    var expired by remember(review) { mutableStateOf(history || review.reviewExpired(System.currentTimeMillis() / 1000)) }
    LaunchedEffect(review) {
        delay((review.getLong("expires") * 1000 - System.currentTimeMillis()).coerceIn(0, 900000))
        expired = true
    }
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text(code + " · " + review.getString("name"), fontWeight = FontWeight.Bold)
            Hint("生成于 " + review.stamp("created") + " · 估值日 " + review.getString("cutoff").ifBlank { "待核实" })
            Hint(review.getString("version") + " · " + study.optString("version", "无回测"))
            if (expired) Hint("历史记录，仅反映生成时的情况。请重新评估。", Color(0xff934219))
        }
        item {
            Section(review.getString("action")) {
                for (s in review.texts("risks")) Text("• $s", color = Color(0xff934219))
                for (s in review.texts("limits")) Text("• $s")
                for (s in review.texts("reasons")) Hint(s)
                FundLine("当时卖出条件", review.getString("status"))
                review.rows("checks").flatMap { it.texts("reasons") }.distinct().forEach { Hint(it) }
                Hint("仅核对各批次退出条件，最晚至 " + review.stamp("expires") +
                    "。持仓、计划、行情或渠道变化即失效。此处不下单。")
            }
        }
        item {
            ExplainButton(state, "风险与缺口", allowPersonal = true) { personal, _ ->
                reviewEvidence(review, personal)
            }
        }
        item {
            Section("组合影响与输入") {
                if (pos.has("weight")) FundLine("占基金总市值", pos.getString("weight") + "%")
                if (pos.has("fee")) FundLine("该基金赎回费", pos.getString("fee") + " 元")
                book.optJSONObject("plan")?.let {
                    FundLine("现金 / 计划用款", it.getString("cash") + " / " + it.getString("need") + " 元")
                    if (!it.isNull("due")) FundLine("用款日", it.getString("due"))
                    FundLine("可接受回撤", it.getString("max_loss") + "%")
                }
                for (p in book.rows("positions")) {
                    FundLine(p.getString("code"), p.getString("shares") + " 份 · 成本 " + p.getString("cost"))
                    if (p.has("value")) Hint("参考市值 " + p.getString("value") + " 元 · 浮盈亏 " + p.getString("profit") + " 元")
                }
            }
        }
        item {
            Section("持仓重叠与行业") {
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
            Section("回测与观察依据") {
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
