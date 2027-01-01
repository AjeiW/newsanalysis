package cn.newsanalysis.brief

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import java.math.BigDecimal

private val yuan = Regex("""[+-]?[0-9]{1,14}(?:\.[0-9]{1,2})?""")

private fun readMoney(text: String): BigDecimal {
    val raw = text.trim().replace('−', '-').replace('－', '-')
    require(yuan.matches(raw))
    return raw.toBigDecimal()
}

internal data class OpeningAmounts(val cost: String, val prior: String) {
    fun applyTo(body: JSONObject): JSONObject = body.put("amount", cost).put("prior_realized", prior)
}

internal data class OpeningInput(
    val cost: String = "", val prior: String = "",
    val byValue: Boolean = false, val value: String = "", val profit: String = "",
    val byTotal: Boolean = false, val total: String = ""
) {
    fun resolve(): OpeningAmounts {
        val gain = if (byValue) readMoney(profit) else BigDecimal.ZERO
        val basis = if (byValue) readMoney(value).also { require(it.signum() >= 0) } - gain
                    else readMoney(cost)
        val realized = if (byValue && byTotal) readMoney(total) - gain else readMoney(prior.ifBlank { "0" })
        require(basis.signum() > 0 && basis.precision() - basis.scale() <= 14)
        require(realized.precision() - realized.scale() <= 14)
        return OpeningAmounts(basis.setScale(2).toPlainString(), realized.setScale(2).toPlainString())
    }
}

@Composable
private fun AmountField(label: String, value: String, enabled: Boolean, signed: Boolean = false,
                        change: (String) -> Unit) {
    OutlinedTextField(value, { change(it.take(22)) }, Modifier.fillMaxWidth(), enabled = enabled,
        label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        trailingIcon = if (!signed) null else ({
            TextButton({
                val raw = value.trim()
                change(if (raw.startsWith("-")) raw.drop(1) else "-" + raw.removePrefix("+"))
            }, enabled = enabled) { Text("±") }
        }))
}

@Composable
internal fun OpeningFields(input: OpeningInput, enabled: Boolean, allowPrior: Boolean,
                           change: (OpeningInput) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Choices(mapOf("cost" to "直接填成本", "value" to "按持有金额反推"),
            if (input.byValue) "value" else "cost") { if (enabled) change(input.copy(byValue = it == "value")) }
        if (input.byValue) {
            Hint("按同一渠道、同一份额的资产详情填写。亏损用负数，可点 ± 切换。")
            AmountField("持有金额（元）", input.value, enabled) { change(input.copy(value = it)) }
            AmountField("持有收益（元）", input.profit, enabled, true) { change(input.copy(profit = it)) }
        } else {
            AmountField("剩余份额含费总成本（元）", input.cost, enabled) { change(input.copy(cost = it)) }
        }
        if (allowPrior) {
            if (input.byValue) Choices(mapOf("prior" to "填历史盈亏", "total" to "从累计收益反推"),
                if (input.byTotal) "total" else "prior") { if (enabled) change(input.copy(byTotal = it == "total")) }
            if (input.byValue && input.byTotal) {
                AmountField("累计收益（元）", input.total, enabled, true) { change(input.copy(total = it)) }
                Hint("历史已实现盈亏 = 累计收益 − 持有收益。请用同日数据，已记过的交易不要重复计入。")
            } else {
                AmountField("历史已实现盈亏（元，选填）", input.prior, enabled, true) { change(input.copy(prior = it)) }
                Hint("只填期初前尚未记账的已实现盈亏和现金分红，亏损填负数，留空按 0。")
            }
        } else Hint("当前服务器暂不支持补录历史盈亏。")
        val amounts = runCatching { input.resolve() }.getOrNull()
        if (amounts != null) {
            Text("期初成本  ${amounts.cost} 元")
            if (allowPrior) Text("历史已实现盈亏  ${amounts.prior} 元")
        } else Hint("金额最多两位小数，持有金额减持有收益所得的成本须大于 0。")
    }
}
