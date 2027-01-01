package cn.newsanalysis.brief

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneOffset

private const val GUIDE = """你是基金和公告解读助手。
$ACTION_GUIDE
围绕问题选下一步。比如数据日期不齐时写“先等基金净值和对照指数更新到同一天，再比较收益。”第一条理由必须直接回答问题并支持这一步。
有个人评估就沿用当时的结论，优先说明要核对的资金、费用或风险限制。不能据历史记录判断当前状态。没附个人摘要时不推断持仓。
不重算指标，分清基金表现、个人收益、历史模拟和逐日观察。季度披露可能滞后。公告只解读所选摘录，遇到 OCR 或截断要提醒核对原件。
格式 {"action":"下一步","points":[{"ref":1,"quote":"连续原文","text":"理由","risk":false}]}。
points 共一至四条，先给一两条理由，只有存在额外风险、缺口或失效条件时再补充，标 risk 为 true。
每条 ref 是证据编号整数，quote 逐字连续摘自对应证据，二至八十字。数字和日期只能放在 quote 中。text 一句说清含义，不超过二百字。"""

internal fun reviewPrefix(email: String, id: String) = hash("review\u0000$email\u0000$id") + "-"

internal data class Evidence(
    val lines: List<String>, val revision: String = "", val reviewId: String? = null,
    val defaultQuestion: String = "我现在先做什么？为什么？还缺什么信息？",
    val assessment: String? = null, val scope: String? = null
) {
    fun input(question: String) = "问题　" + question.trim().ifEmpty { defaultQuestion } +
        "\n\n" + lines.mapIndexed { i, line -> "[${i + 1}] $line" }.joinToString("\n\n")

    fun cacheKey(email: String, model: Model, question: String): String {
        val prefix = reviewId?.let { reviewPrefix(email, it) }.orEmpty()
        return prefix + hash(listOf(email, model.base, model.name, GUIDE, revision, input(question))
            .joinToString("\u0000"))
    }

    fun explain(model: Model, question: String, send: (Model, String, String) -> String = ::chatCompletion): Explanation {
        require(model.valid() && question.length <= 200 && lines.isNotEmpty())
        val response = modelObject(send(model, GUIDE, input(question)))
        val action = response.nextStep()
        val points = response.getJSONArray("points")
        require(points.length() in 1..4)
        val reasons = List(points.length()) { i ->
            val point = points.getJSONObject(i)
            val ref = point.get("ref") as Int
            val quote = (point.get("quote") as String).trim()
            val text = (point.get("text") as String).checkedExplanation(200)
            require(ref in 1..lines.size && quote.length in 2..80 && quote in lines[ref - 1])
            ExplanationPoint(text, "[$ref] 「$quote」", point.optBoolean("risk"))
        }
        require(reasons.any { !it.risk })
        return Explanation(action, reasons)
    }
}

private fun JSONObject.percent(key: String) = if (isNull(key)) "待核实" else getDouble(key).fmt() + "%"
private fun JSONObject.dateTime(key: String) =
    Instant.ofEpochSecond(getLong(key)).atOffset(ZoneOffset.ofHours(8)).toLocalDateTime().toString().replace('T', ' ')

private fun JSONObject.warnings() = if (isNull("warnings")) emptyList() else strings("warnings").map { "数据提示　$it" }

private fun resultLine(row: JSONObject): String {
    val skipped = row.optJSONObject("skipped")
    return row.getString("name") + " · 模拟扣费后收益 " + row.netResult() +
        " · 最大回撤 " + row.percent("drawdown") + " · 成交 " + row.getInt("trades") + " 次" +
        if (skipped != null && skipped.length() > 0) " · 有跳过交易" else ""
}

internal fun reviewEvidence(review: JSONObject, personal: Boolean): Evidence {
    val code = review.getString("code")
    val study = review.getJSONObject("study")
    val exposure = review.getJSONObject("exposure")
    val drawdown = exposure.optJSONObject("drawdowns")?.percent(code) ?: "待核实"
    val lines = mutableListOf(
        "$code " + review.getString("name") + " · 数据截至 " + review.optString("cutoff").ifBlank { "未知" } +
            " · 基金近 60 日最大回撤 $drawdown，非个人损失",
        "策略 " + study.optString("version", "暂无回测") + " · 连续观察 " + study.getInt("observations") +
            " 个交易日，至少 21 条收盘记录才能覆盖一个 20 日窗口，尚无经验证的买卖阈值"
    )
    for ((field, label) in listOf("scenarios" to "历史留出段（可能含事后修订）", "paper" to "逐日观察")) {
        val runs = study.rows(field)
        if (runs.isEmpty()) lines += "$label · 无可用结果"
        else {
            val start = study.getString(if (field == "paper") "paper_start" else "holdout_start")
            lines += "$label · $start 至 " + study.getString("end") + "　" + runs.joinToString("；", transform = ::resultLine)
        }
    }
    lines += study.warnings()
    // risks/reasons can contain exact cash amounts and dates. Never forward the snapshot wholesale.
    if (personal) {
        val book = review.getJSONObject("book")
        val pos = book.rows("positions").first { it.getString("code") == code }
        val plan = book.optJSONObject("plan")
        lines += "个人评估 " + review.getString("version") + " · 北京时间 " + review.dateTime("created") +
            " · 仅反映当时情况，最晚有效至 " + review.dateTime("expires") + " · " + review.getString("action")
        lines += "当时退出条件 " + review.getString("status") + " · 占已录入基金总市值 " + pos.percent("weight") +
            " · 同季披露重仓股重叠 " + if (exposure.rows("overlap").isEmpty()) "未检出或披露不足" else "存在"
        if (plan == null) lines += "尚未设置资金与风险上限"
        else lines += "单基金上限 " + plan.percent("max_weight") + " · 可接受回撤 " + plan.percent("max_loss") +
            " · 可用现金缺口 " + when {
                book.isNull("gap") -> "未知"
                book.getDouble("gap") > 0 -> "有"
                else -> "无"
            }
        // Only known, non-monetary labels from the assessment may leave the device.
        for (limit in review.strings("limits")) when (limit) {
            "缺少同日有效估值，无法判断组合权重", "用款日期已过，请更新计划",
            "行业和持仓披露超过 135 天，需重新核对", "部分批次赎回费待核实",
            "两条候选规则在留出段均未成交，无法验证", "逐日观察存在未能成交的记录，需核实交易限制" ->
                lines += "评估限制　$limit"
        }
    }
    return Evidence(lines, review.getString("version"), review.getString("id"),
        defaultQuestion = if (personal) "按当时的评估，我最先要核对什么？哪项限制会影响判断？"
            else "只看基金和策略数据，先核对什么才能判断风险？为什么？",
        assessment = if (personal) review.getString("action") else null)
}

internal fun marketEvidence(data: JSONObject, portfolio: Boolean): Evidence {
    val lines = mutableListOf<String>()
    val code = data.getString("code")
    if (portfolio) {
        lines += if (data.has("period")) "$code · 天天基金季报 · 持仓截至 " + data.getString("period") +
            " · 披露于 " + data.getString("published") + " · 公告编号 " + data.getString("announcement") +
            " · 披露有滞后" else "$code · 缺少可核实的季度持仓或披露日期"
        for ((key, label) in listOf("stocks" to "已披露重仓股", "sectors" to "行业")) {
            val rows = data.rows(key)
            if (rows.isNotEmpty()) lines += "$label · 占基金净值 " +
                rows.joinToString("、") { it.getString("name") + " " + it.percent("weight") }
        }
    } else {
        lines += "$code · " + data.getString("source") + " · 应更新至 " + data.getString("expected") +
            " · 实际 " + data.getString("last").ifBlank { "缺失" } + " · 未扣交易费用"
        lines += "对照 " + data.getString("reference") + " · " + data.getString("index_source")
        if (data.rows("periods").isEmpty()) lines += "有效数据不足，暂停区间计算"
        for (p in data.rows("periods")) lines += p.getInt("days").toString() + " 日 · 自 " + p.getString("start") +
            " · 收益 " + p.percent("gain") + " · 对照收益 " + p.percent("reference") +
            " · 最大回撤 " + p.percent("drawdown") + " · 年化波动率 " + p.percent("volatility")
        if (data.optBoolean("etf")) lines += "同日收盘折溢价 " + data.percent("premium") + "，非盘中估值"
    }
    return Evidence(lines + data.warnings(), defaultQuestion = if (portfolio)
        "先看哪项重仓股或行业占比？披露时间会怎样影响判断？"
        else "比较收益和风险前，应该先看什么？这些数据说明了什么？")
}

internal fun backtestEvidence(data: JSONObject, run: JSONObject?, observed: Boolean): Evidence {
    val lines = mutableListOf(data.getString("code") + " · " + data.getString("version") + " · 数据截至 " +
        data.getString("expected") + " · " + data.getString("source"))
    lines += if (observed) "逐日观察 · 连续留存 " + data.getInt("observations") + " 个交易日"
        else "历史情景 · 假设费率，历史价格可能事后修订，无法还原全部交易限制"
    if (run == null) lines += "连续样本不足，无法回放"
    else {
        lines += run.optString("name", "观察期") + " · " + run.getString("start") + " 至 " + run.getString("end")
        lines += run.rows("results").map(::resultLine)
    }
    return Evidence(lines + data.warnings(), defaultQuestion =
        "判断策略是否有用，先核对什么？成交记录和样本能说明什么？")
}

internal fun documentEvidence(row: JSONObject, number: Int): Evidence? {
    val doc = row.optJSONObject("document") ?: return null
    if (!row.canExplain()) return null
    val pages = documentPages(row.getString("content"))
    if (pages.size != doc.getInt("page_count") || pages.any { it.isBlank() }) return null
    val page = pages.getOrNull(number - 1) ?: return null
    val unit = if (doc.optString("kind") == "pdf") "页" else "段"
    val ocr = doc.getJSONArray("ocr_pages")
    val label = "第 $number $unit / 共 ${pages.size} $unit" +
        (if ((0 until ocr.length()).any { ocr.getInt(it) == number }) " · OCR，数字须核对原件" else "") +
        (if (page.length > 4000) " · 仅前 4000 字符，已截断" else " · 仅本$unit")
    val notice = row.optJSONObject("original")?.opt("notice_day") as? String
    return Evidence(listOf(row.getString("title") + " · " + row.getString("source") +
        (if (notice == null) " · 发布于 " + row.dateTime("published") + " 北京时间" else " · 公告日期 $notice"),
        label + "\n" + page.take(4000)), doc.optString("checksum") + "/" + doc.optString("parser_version"),
        defaultQuestion = "根据这段公告，我先核对什么？发生了什么，有哪些条件还没确定？", scope = label)
}
