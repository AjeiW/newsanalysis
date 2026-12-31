package cn.newsanalysis.brief

import org.json.JSONObject
import java.math.BigDecimal
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal data class EPosition(
    val row: Int, val code: String, val name: String, val channel: String,
    val shares: BigDecimal, val day: LocalDate
)

internal data class EStatement(
    val positions: List<EPosition>, val issues: List<String>, val demo: Boolean,
    val duplicates: Set<Pair<String, String>>
)

private val columns = setOf("基金代码", "基金名称", "销售机构", "持有份额", "份额日期", "结算币种")
private val sharePattern = Regex("""(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:\.[0-9]+)?""")
private val textDay = Regex("""([0-9]{4})[-/]([0-9]{1,2})[-/]([0-9]{1,2})(?:T00:00:00(?:\.0+)?Z?)?""")

private fun shareDay(value: String): LocalDate {
    textDay.matchEntire(value)?.let {
        val (y, m, d) = it.destructured
        return LocalDate.of(y.toInt(), m.toInt(), d.toInt())
    }
    if (value.matches(Regex("[0-9]{8}"))) return LocalDate.parse(value, DateTimeFormatter.BASIC_ISO_DATE)
    require(value.matches(Regex("""[0-9]{5}(?:\.0+)?""")))
    return LocalDate.of(1899, 12, 30).plusDays(value.take(5).toLong())
}

private fun statementChannel(raw: String): String? = when (
    raw.replace('（', '(').replace('）', ')').replace(" ", "")
) {
    "蚂蚁(杭州)基金销售有限公司", "蚂蚁(杭州)基金销售", "蚂蚁基金", "支付宝" -> "alipay"
    "上海天天基金销售有限公司", "上海天天基金销售", "天天基金" -> "ttfund"
    "腾安基金销售(深圳)", "腾安基金销售(深圳)有限公司" -> "tengan"
    else -> null
}

// Keep only the six required fields. Neither personal header rows nor account numbers enter the preview.
internal class ETable {
    private val today = LocalDate.now(ZoneId.of("Asia/Shanghai"))
    private var header = emptyMap<String, String>()
    private val rows = mutableListOf<EPosition>()
    private val issues = mutableListOf<String>()
    private val seen = mutableSetOf<Pair<String, String>>()
    private val duplicates = mutableSetOf<Pair<String, String>>()
    private var demo = false

    fun row(index: Int, values: Map<String, String>) {
        if (values.values.all { it.isBlank() }) return
        if (header.isEmpty()) {
            if ("财报速递 · 虚构持仓演示" in values.values) demo = true
            val found = values.mapValues { it.value.replace(" ", "").removeSuffix("（份）").removeSuffix("(份)") }
            if ("基金代码" !in found.values || "持有份额" !in found.values) return
            header = columns.associateWith { title ->
                found.keys.singleOrNull { found[it] == title }
                    ?: throw StatementError("缺少或重复「$title」列，请核对持有信息表。")
            }
            return
        }
        fun field(label: String) = values[header.getValue(label)].orEmpty()
        // The export ends with notes in column A and a print date outside the holding fields.
        if (columns.all { field(it).isBlank() } &&
            values["A"].orEmpty().substringBefore('：').substringBefore(':').trim() in
                setOf("总记录数", "数据来源", "说明", "数量单位", "免责声明")) return
        fun reject(why: String) { issues.add("第 $index 行 · $why") }
        val rawCode = field("基金代码").removeSuffix(".0")
        val name = field("基金名称")
        if (!rawCode.matches(Regex("[0-9]{1,6}"))) return reject("基金代码无效")
        val code = rawCode.padStart(6, '0')
        val channel = statementChannel(field("销售机构")) ?: return reject("$code 销售机构暂不支持")
        // A broken second row may represent another account. Never treat the first as a full balance.
        if (!seen.add(code to channel)) duplicates.add(code to channel)
        if (name.isBlank() || name.length > 100) return reject("$code 基金名称无效")
        if (field("结算币种") !in listOf("人民币", "人民币元", "CNY", "RMB"))
            return reject("$code 仅支持人民币份额")
        val raw = field("持有份额")
        val shares = if (raw.length <= 32 && sharePattern.matches(raw))
            raw.replace(",", "").toBigDecimal().stripTrailingZeros() else null
        if (shares == null || shares.signum() <= 0 || shares.scale() > 4 || shares.precision() - shares.scale() > 11)
            return reject("$code 持有份额须大于零，最多 11 位整数和 4 位小数")
        val day = runCatching { shareDay(field("份额日期")) }.getOrNull()
        if (day == null || day.year < 1990 || day > today) return reject("$code 份额日期无效或在未来")
        rows.add(EPosition(index, code, name, channel, shares, day))
    }

    fun finish(): EStatement {
        if (header.isEmpty()) throw StatementError("未找到持有信息表头，请选择包含基金代码和持有份额的 .xlsx 文件。")
        if (rows.isEmpty() && issues.isEmpty()) throw StatementError("表格没有持仓明细。")
        return EStatement(rows, issues, demo, duplicates)
    }
}

internal enum class Match(val label: String) {
    NEW("可建期初"), SAME("份额一致"), CHANGED("份额有差异"), DUPLICATE("同渠道多行"),
    STALE("账本有更新"), LEGACY("核对其他渠道"), UNSUPPORTED("场内基金")
}

internal data class ECheck(val item: EPosition, val status: Match, val current: BigDecimal, val demo: Boolean) {
    val difference: BigDecimal get() = item.shares - current
    val canOpen: Boolean get() = !demo && status == Match.NEW
}

internal fun reconcile(statement: EStatement, book: JSONObject): List<ECheck> {
    val positions = book.rows("positions").associateBy { it.getString("code") }
    return statement.positions.map { item ->
        val fund = positions[item.code]
        val lots = fund?.rows("lots").orEmpty()
        val owned = lots.filter { it.getString("channel") == item.channel }
        val current = owned.sumOf { it.getString("shares").toBigDecimal() }
        val status = when {
            (item.code to item.channel) in statement.duplicates -> Match.DUPLICATE
            fund?.optBoolean("etf") == true -> Match.UNSUPPORTED
            owned.any {
                val key = if (it.isNull("confirmed")) "bought" else "confirmed"
                it.getString(key) > item.day.toString()
            } -> Match.STALE
            owned.isNotEmpty() -> if (item.shares.compareTo(current) == 0) Match.SAME else Match.CHANGED
            lots.any { it.getString("channel") == "other" } -> Match.LEGACY
            else -> Match.NEW
        }
        ECheck(item, status, current, statement.demo)
    }
}

internal fun openingPayload(check: ECheck, amount: String): JSONObject {
    require(check.canOpen)
    require(amount.matches(Regex("""[0-9]{1,14}(?:\.[0-9]{1,2})?""")) && amount.toBigDecimal().signum() > 0)
    val item = check.item
    return JSONObject().put("code", item.code).put("channel", item.channel).put("action", "opening")
        .put("day", item.day.toString()).put("amount", amount).put("shares", item.shares.toPlainString())
}
