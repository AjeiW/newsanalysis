package cn.newsanalysis.brief

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import java.time.LocalDate

internal val actions = linkedMapOf("buy" to "买入", "sell" to "卖出", "opening" to "现有持仓",
    "dividend" to "现金分红", "reinvest" to "红利再投", "split" to "份额折算")
internal val statuses = mapOf("done" to "已确认", "cancelled" to "已撤销", "failed" to "失败")
internal val channels = mapOf("ttfund" to "天天基金", "alipay" to "支付宝", "tengan" to "腾安基金", "other" to "其他渠道", "broker" to "券商")

@Composable
internal fun Choices(options: Map<String, String>, value: String, select: (String) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((key, label) in options) FilterChip(key == value, { select(key) }, { Text(label) })
    }
}

internal fun transactionPayload(draft: JSONObject, values: Map<String, String>): JSONObject {
    val result = JSONObject().put("code", draft.getString("code"))
    for ((key, value) in values) {
        val raw = value.trim()
        if (key in listOf("action", "status", "channel", "order")) result.put(key, raw)
        else if (key == "day" || key == "confirmed") result.put(key, LocalDate.parse(raw).toString())
        else if (raw.isNotBlank() || key != "fee") {
            require(raw.matches(Regex("[0-9]+(\\.[0-9]+)?")))
            result.put(key, raw)
        }
    }
    return result
}

internal fun openingTransaction(draft: JSONObject, input: Map<String, String>, channel: String,
                                opening: OpeningInput, allowPrior: Boolean): JSONObject {
    val amounts = opening.resolve()
    val body = transactionPayload(draft, input)
    if (draft.has("edit_revision")) {
        body.remove("code")
        return amounts.applyTo(body).put("edit_revision", draft.getString("edit_revision"))
    }
    body.put("channel", channel).put("action", "opening")
    return if (allowPrior) amounts.applyTo(body) else body.put("amount", amounts.cost)
}

@Composable
internal fun TransactionEditor(draft: JSONObject, busy: Boolean, allowPrior: Boolean, save: (JSONObject) -> Unit) {
    val editing = draft.has("edit_revision")
    var action by remember(draft) { mutableStateOf(draft.getString("action")) }
    var channel by remember(draft) { mutableStateOf(draft.getString("channel")) }
    var status by remember(action) { mutableStateOf("done") }
    val broker = channel == "broker"
    val trade = action == "buy" || action == "sell"
    val done = status == "done"
    val values = remember(draft, action, status, channel) {
        mutableStateMapOf<String, String>().apply {
            if (editing) for (key in listOf("day", "shares")) put(key, draft.getString(key))
        }
    }
    var opening by remember(draft, action, channel) {
        mutableStateOf(OpeningInput(draft.optString("amount"), draft.optString("prior_realized")))
    }
    var error by remember(action, status, channel) { mutableStateOf(false) }
    val fields = linkedMapOf("day" to when {
        action == "opening" -> "持仓截至日期"
        !trade -> "生效日期"
        broker && done -> "成交日期"
        else -> "申请日期"
    })
    if (trade && done && !broker) fields["confirmed"] = "实际确认日期"
    if (done && action != "dividend") fields["shares"] = when (action) {
        "opening" -> "当前持有份额"
        "sell" -> "实际卖出份额"
        "split" -> "折算后该渠道总份额"
        "reinvest" -> "新增份额"
        else -> "确认份额"
    }
    if (action !in listOf("split", "reinvest", "opening") && (done || action == "buy")) fields["amount"] = when (action) {
        "sell", "dividend" -> "实际到账金额（元）"
        else -> "买入金额（含费，元）"
    }
    if (!done && action == "sell") fields["shares"] = "申请卖出份额"
    if (done && action == "sell") fields["fee"] = "手续费（元，选填，已从到账金额中扣除）"
    LazyColumn(Modifier.imePadding(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Text(draft.getString("code") + " · " + draft.getString("name"))
            if (editing) {
                Text("持仓渠道 · " + channels[channel])
                Hint("这里修改原始期初。保存后自动重算该渠道后续交易和历史收益，请勿把后续交易计入期初。")
            } else {
                Choices(actions.entries.take(3).associate { it.toPair() }, action) { action = it }
                Choices(actions.entries.drop(3).associate { it.toPair() }, action) { action = it }
                if (broker) Text("券商 · ETF") else Choices(channels - "broker", channel) { channel = it }
            }
            if (trade) Choices(statuses, status) { status = it }
            Hint(when {
                !done -> "仅留记录，不改变持仓。"
                action == "opening" -> "期初当天不计算单日收益。持有期未知时赎回费待核实。"
                action == "split" -> "按各批原份额比例分配，含费总成本保持不变。"
                action == "reinvest" -> "再投资份额按零新增投入记录。"
                action == "dividend" -> "现金分红单独记账，不改变剩余成本。"
                else -> "按确认日期从早到晚录入。已有持仓只记后续交易。请从交易详情查份额，金额不能代替份额。"
            })
            if (!editing && channel == "alipay") Hint("按支付宝确认记录填写。原记在其他渠道的持仓未迁移，请勿重复录入。")
            if (channel == "other") Hint("同一基金的其他渠道合并记账，请勿混录不同平台。")
        }
        for ((key, label) in fields) item(key) {
            val date = key == "day" || key == "confirmed"
            if (date) {
                DateField(label, values[key].orEmpty(), future = key == "due",
                    earliest = if (key == "confirmed") values["day"] else null) { selected ->
                    values[key] = selected
                    if (key == "day" && values["confirmed"].orEmpty() < selected) values.remove("confirmed")
                    error = false
                }
            } else OutlinedTextField(values[key].orEmpty(), { values[key] = it.take(22); error = false },
                Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
        }
        if (action == "opening") item {
            OpeningFields(opening, !busy, allowPrior || editing) { opening = it; error = false }
        }
        if (action == "sell" && done) item {
            Hint("多批部分卖出请核对平台扣减顺序。单批或清仓可留空。")
            Choices(mapOf("" to "未指定", "oldest" to "先买先卖", "newest" to "后买先卖"),
                values["order"].orEmpty()) { values["order"] = it }
        }
        item {
            if (error) Hint("请核对日期、份额和金额。", warning)
            Button({
                runCatching {
                    val input = fields.keys.associateWith { values[it].orEmpty() }
                    if (action == "opening") openingTransaction(draft, input, channel, opening, allowPrior)
                    else transactionPayload(draft, input + mapOf("action" to action, "channel" to channel,
                        "status" to status, "order" to values["order"].orEmpty()))
                }.onSuccess(save).onFailure { error = true }
            }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text(if (editing) "保存并重算" else "保存记录") }
            Hint("仅在当前账号记账，不会提交交易委托。")
        }
    }
}

@Composable
internal fun TransactionRow(row: JSONObject, enabled: Boolean, edit: () -> Unit, undo: () -> Unit) {
    val status = row.getString("status")
    val action = row.getString("action")
    Text(row.getString("name") + " · " + actions[action])
    Hint(row.getString("day") + " · " + channels[row.getString("channel")] + " · " +
        (if (status == "archived") "已归档" else statuses[status] ?: "已撤回") +
            if (row.isNull("confirmed")) "" else " · 确认 " + row.getString("confirmed"))
    if (action != "dividend") Text(row.getString("shares") + " 份")
    if (action !in listOf("split", "reinvest")) Text(row.getString("amount") + " 元")
    if (action == "opening" && row.has("edit_revision")) {
        Hint("历史已实现盈亏 " + row.optString("prior_realized", "0.00") + " 元")
        TextButton(edit, enabled = enabled) { Text("修改期初") }
    }
    if (row.has("realized")) {
        Hint("手续费 " + row.getString("fee") + " 元 · 扣减成本 " + row.getString("removed") + " 元")
        if (status == "done") Text("已实现盈亏 " + row.getString("realized") + " 元")
    }
    if (row.optBoolean("undoable")) TextButton(undo, enabled = enabled) { Text("撤回这笔记录") }
    HorizontalDivider()
}
