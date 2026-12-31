package cn.newsanalysis.brief

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import org.json.JSONObject


internal fun tradePayload(channel: String, buy: Boolean, additional: Boolean,
                          inputs: Map<String, String>): JSONObject {
    val listed = channel == "broker"
    val data = JSONObject().put("side", if (buy) "buy" else "sell").put("channel", channel)
    if (!listed && channel != "ttfund") return data
    val names = when {
        listed -> listOf("shares", "price", "commission", "minimum")
        buy -> listOf("amount", "used")
        else -> listOf("shares", "days")
    }
    if (buy && !listed) data.put("additional", additional)
    for (key in if (buy) names else names + "available") {
        inputs[key]?.takeIf { it.isNotBlank() }?.let { data.put(key, it) }
    }
    return data
}

@Composable
internal fun TradeScreen(item: JSONObject, state: BriefState, back: () -> Unit) {
    val code = item.getString("code")
    val listed = item.getString("market") == "场内 ETF"
    val scroll = rememberLazyListState()
    val focus = LocalFocusManager.current
    var buy by remember(code) { mutableStateOf(true) }
    val options = if (listed) mapOf("broker" to "券商普通竞价", "other" to "其他渠道") else channels - "broker"
    var channel by remember(code) { mutableStateOf(options.keys.first()) }
    val canEstimate = channel == "broker" || channel == "ttfund"
    var additional by remember(code) { mutableStateOf(false) }
    val inputs = remember(code) { mutableStateMapOf<String, String>() }
    var result by remember(code) { mutableStateOf<JSONObject?>(null) }
    var expired by remember(code) { mutableStateOf(false) }
    fun check() {
        focus.clearFocus()
        expired = false
        result = null
        state.checkTrade(code, tradePayload(channel, buy, additional, inputs)) { result = it }
    }
    fun clear() {
        focus.clearFocus()
        result = null
        inputs.clear()
        additional = false
    }
    LaunchedEffect(code) { check() }
    LaunchedEffect(result) {
        val checked = result
        if (checked != null) {
            if (inputs.isNotEmpty()) scroll.scrollToItem(2) else scroll.scrollToItem(0)
            delay((checked.getLong("expires") * 1000 - System.currentTimeMillis()).coerceIn(0L, 900000L))
            expired = true
            result = null
        }
    }
    Column {
        PageHeader("交易核对", back)
        LazyColumn(state = scroll, contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Text(item.getString("name"), fontSize = 21.sp, fontWeight = FontWeight.Bold)
                Text(code + "  ·  仅试算，不提交订单", color = muted, fontSize = 13.sp)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((key, label) in options) {
                        FilterChip(channel == key, { if (channel != key) { clear(); channel = key; check() } },
                            { Text(label) }, enabled = !state.busy)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(buy, { if (!buy) { clear(); buy = true; check() } },
                        { Text(if (listed) "买入" else "申购") }, enabled = !state.busy)
                    FilterChip(!buy, { if (buy) { clear(); buy = false; check() } },
                        { Text(if (listed) "卖出" else "赎回") }, enabled = !state.busy)
                }
            }
            item {
                Section(if (canEstimate) "本次试算" else "渠道核对") {
                    if (canEstimate) {
                        if (!listed && buy) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilterChip(!additional, { additional = false; result = null },
                                    { Text("首次购买") }, enabled = !state.busy)
                                FilterChip(additional, { additional = true; result = null },
                                    { Text("追加购买") }, enabled = !state.busy)
                            }
                        }
                        val fields = when {
                            listed -> listOf("shares" to "委托份额（整数）", "price" to "委托价（元，最多三位小数）",
                                "commission" to "佣金万分之几（选填）", "minimum" to "最低佣金（元，无则填 0）")
                            buy -> listOf("amount" to "申购金额（元）", "used" to "同一申请日已申购（元，无则填 0）")
                            else -> listOf("shares" to "本批次赎回份额", "days" to "渠道认定的本批持有天数")
                        }
                        for ((key, label) in if (buy) fields else fields + ("available" to "当前可用份额（已扣除冻结）")) {
                            val integer = key == "days" || listed && key in listOf("shares", "available")
                            OutlinedTextField(inputs[key].orEmpty(), { value ->
                                if (value.length <= 18 && value.all { it in '0'..'9' || !integer && it == '.' }
                                    && value.count { it == '.' } <= 1) {
                                    inputs[key] = value
                                    result = null
                                }
                            }, enabled = !state.busy, singleLine = true, label = { Text(label, fontSize = 13.sp) },
                                keyboardOptions = KeyboardOptions(keyboardType =
                                    if (integer) KeyboardType.Number else KeyboardType.Decimal),
                                modifier = Modifier.padding(bottom = 6.dp).fillMaxWidth())
                        }
                    }
                    Button(::check, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
                        Text(if (state.busy) "正在核对…" else "核对规则与费用")
                    }
                }
            }
            if (expired) item { Text("核对结果已过期，请重新核对。", color = muted) }
            val response = result
            if (response != null) {
                item {
                    val status = response.getString("status")
                    val title = when (status) {
                        "blocked" -> "当前条件不满足"
                        "conditional" -> "符合已核对条件"
                        else -> "待核实"
                    }
                    Section(title) {
                        for (reason in response.strings("reasons"))
                            Text("· " + reason, color = warning, fontSize = 14.sp)
                        val facts = response.getJSONObject("facts")
                        for (key in facts.keys()) FundLine(key, facts.getString(key))
                        HorizontalDivider(Modifier.padding(vertical = 9.dp))
                        Text(if (listed) "仅检查普通竞价委托。请核对券商可卖份额、委托价格和佣金约定。"
                            else "以该份额的基金公告和渠道实际受理为准。按普通开放日估算，特殊开放安排、锁定期、优惠及到账时间请另行核实。",
                            color = muted, fontSize = 13.sp)
                    }
                }
            }
        }
    }
}
