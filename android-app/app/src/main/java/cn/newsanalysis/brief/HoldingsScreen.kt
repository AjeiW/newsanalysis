package cn.newsanalysis.brief

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import java.time.LocalDate
import java.util.UUID


private fun lotDraft(item: JSONObject) = JSONObject().put("action", "buy")
    .put("id", UUID.randomUUID().toString()).put("code", item.getString("code"))
    .put("name", item.getString("name")).put("version", 0)
    .put("channel", if (item.optBoolean("etf") || item.optString("market") == "场内 ETF") "broker" else "other")

internal fun holdingPayload(draft: JSONObject, plan: Boolean, values: Map<String, String>): JSONObject {
    val body = JSONObject().put("version", draft.optInt("version"))
    val fields = if (plan) listOf("cash", "need", "months", "due", "max_loss", "max_weight")
        else listOf("bought", "confirmed", "shares", "cost")
    if (!plan) body.put("code", draft.getString("code")).put("channel", values.getValue("channel"))
    for (field in fields) {
        if (field == "confirmed" && values["channel"] == "broker") continue
        val raw = values[field].orEmpty().trim()
        if (field == "due" && values["need"]?.toBigDecimalOrNull()?.signum() == 0) continue
        if (field in listOf("bought", "confirmed", "due")) {
            body.put(field, LocalDate.parse(raw).toString())
        } else {
            require(raw.matches(Regex("[0-9]+(\\.[0-9]+)?")))
            if (field == "months") body.put(field, raw.toInt()) else body.put(field, raw)
        }
    }
    return body
}

@Composable
internal fun HoldingsScreen(state: BriefState, fund: JSONObject?, back: () -> Unit) {
    var draft by remember { mutableStateOf<JSONObject?>(null) }
    var pendingFund by remember { mutableStateOf(fund) }
    var plan by remember { mutableStateOf(false) }
    var book by remember { mutableStateOf<JSONObject?>(null) }
    var transactions by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<JSONObject?>(null) }
    var removal by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    fun reset() {
        state.message = ""
        book = null
        draft = null
        report = null
        reload++
    }
    fun leave() {
        when {
            importing && state.busy -> return
            importing -> { importing = false; reset() }
            state.busy -> back()
            report != null -> reset()
            draft != null && book != null -> draft = null
            transactions -> { transactions = false; reset() }
            history -> { history = false; reset() }
            else -> back()
        }
    }
    BackHandler { leave() }
    LaunchedEffect(reload) {
        if (draft == null && report == null)
            state.personal(if (transactions) "transactions" else if (history) "reviews" else "holdings") { result ->
                book = result
                pendingFund?.let {
                    draft = lotDraft(it).apply {
                        if (!result.optBoolean("transactions_enabled")) remove("action")
                    }
                    pendingFund = null
                }
            }
    }
    val title = when {
        importing -> "基金E账户对账"
        report != null -> "评估快照"
        draft != null -> if (plan) "资金与风险设置" else if (draft?.has("action") == true) "记交易" else "持仓批次"
        transactions -> "交易记录"
        history -> "历史评估"
        else -> "我的持仓"
    }
    val root = fund == null && draft == null && report == null && !transactions && !history && !importing
    @Composable
    fun body() {
        Column {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                if (root) RootTitle(title, Modifier.weight(1f))
                else Box(Modifier.weight(1f)) { PageHeader(title, ::leave) }
                if (draft == null && report == null && !importing)
                    TextButton(::reset, enabled = !state.busy) { Text("刷新") }
            }
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            val editor = draft
            val review = report
            val data = book
            when {
                editor != null -> ReadingColumn {
                    if (!plan && editor.has("action")) TransactionEditor(editor, state.busy) { body ->
                        state.personal("transactions/" + editor.getString("id"), "PUT", body) { reset() }
                    } else HoldingEditor(editor, plan, state.busy) { body ->
                        val path = if (plan) "risk-plan" else "holdings/" + editor.getString("id")
                        state.personal(path, "PUT", body) { reset() }
                    }
                }
                review != null -> ReadingColumn {
                    ReviewScreen(review, history, state) { removal = "reviews/" + review.getString("id") }
                }
                data == null -> if (!state.busy) Text("未读取到数据，请刷新。", Modifier.padding(16.dp))
                importing -> EAccountScreen(data, state)
                transactions -> LazyColumn(contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item { Hint("按录入时间倒序。每只基金各渠道可从最近一笔有效记录开始撤回。") }
                    if (data.rows("items").isEmpty()) item { Text("暂无交易记录") }
                    for (entry in data.rows("items")) item(key = entry.getString("id")) {
                        TransactionRow(entry, !state.busy) { removal = "transactions/" + entry.getString("id") }
                    }
                }
                history -> LazyColumn(contentPadding = PaddingValues(16.dp)) {
                    item { Hint("最近 20 份评估，按当时输入留存。删除持仓不会删除历史快照。") }
                    if (data.rows("items").isEmpty()) item { Text("暂无评估记录") }
                    for (r in data.rows("items")) item {
                        TextButton({
                            state.personal("reviews/" + r.getString("id")) { report = it }
                        }, enabled = !state.busy) {
                            Text(r.stamp("created") + "  " + r.getString("code") + "  " + r.getString("action"))
                        }
                    }
                }
                else -> BoxWithConstraints(Modifier.fillMaxSize()) {
                    val split = splitWindow(maxWidth.value.toInt(), LocalDensity.current.fontScale)
                    @Composable
                    fun summary() {
                        EarningsCard(data)
                        Section("基金组合 · " + data.optString("expected").ifBlank { "日历待核实" }) {
                            FundLine("含费总成本", data.getString("cost") + " 元")
                            if (data.getBoolean("complete")) {
                                FundLine("参考市值", data.getString("value") + " 元")
                                FundLine("浮动盈亏", data.getString("profit") + " 元")
                            } else Hint("估值不齐，暂不汇总市值、盈亏及仓位。请逐只更新。", warning)
                            Hint("不含已实现收益、现金分红和退出费用。仓位按已录入基金市值计算，不含现金。")
                            if (data.optBoolean("transactions_enabled")) {
                                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton({ transactions = true; reset() }, enabled = !state.busy) { Text("交易记录") }
                                    OutlinedButton({ importing = true }, enabled = !state.busy) { Text("导入基金E账户") }
                                }
                            } else Hint("服务器尚未启用交易记录，可继续按批次管理持仓。")
                            val profile = data.optJSONObject("plan")
                            if (profile != null) {
                                FundLine("投资期限", profile.getString("months") + " 个月")
                                FundLine("可用现金", profile.getString("cash") + " 元")
                                FundLine("计划用款", profile.getString("need") + " 元" +
                                    if (profile.isNull("due")) "" else " · " + profile.getString("due"))
                                FundLine("现金缺口", data.getString("gap") + " 元")
                                FundLine("回撤容忍度", profile.getString("max_loss") + "%")
                                FundLine("单基金上限", profile.getString("max_weight") + "%")
                            }
                            Row {
                                TextButton({ plan = true; draft = profile ?: JSONObject() }, enabled = !state.busy) {
                                    Text("资金与风险设置")
                                }
                                TextButton({ history = true; reset() }, enabled = !state.busy) { Text("历史评估") }
                            }
                            Hint("从基金详情录入新基金。评估会保存当时的持仓与设置，仅供本账号复查。")
                        }
                    }
                    Row {
                        if (split) Column(Modifier.fillMaxWidth(.4f).verticalScroll(rememberScrollState()).padding(16.dp)) {
                            summary()
                        }
                        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (!split) item { summary() }
                            if (data.rows("positions").isEmpty()) item {
                                Hint("暂无持仓。在基金详情选择「记交易」即可添加。")
                            }
                            for (pos in data.rows("positions")) item(key = pos.getString("code")) {
                                val code = pos.getString("code")
                                PositionCard(pos, !state.busy, data.optBoolean("transactions_enabled"),
                                    edit = { plan = false; draft = it },
                                    delete = { removal = "holdings/" + it.getString("id") + "?version=" + it.getInt("version") },
                                    update = { state.personal("holdings/$code/refresh", "POST") { reset() } },
                                    assess = { state.personal("reviews/$code", "POST") { report = it } })
                            }
                        }
                    }
                }
            }
        }
    }
    if (fund == null) TabLayout(state, root) { body() } else body()
    removal?.let { path ->
        AlertDialog(onDismissRequest = { removal = null }, title = { Text(if (path.startsWith("transactions")) "确认撤回？" else "确认删除？") },
            text = { Text(if (path.startsWith("transactions")) "将恢复该笔记录之前的持仓，不影响平台实际交易。"
                else if (path.startsWith("reviews")) "永久删除这份评估快照。"
                else "只删除这一批持仓记录，不会提交卖出委托。已保存的评估快照仍可单独删除。") },
            confirmButton = { TextButton({
                removal = null
                state.personal(path, "DELETE") { reset() }
            }, enabled = !state.busy) { Text("删除") } },
            dismissButton = { TextButton({ removal = null }) { Text("取消") } })
    }
}

@Composable
private fun HoldingEditor(draft: JSONObject, plan: Boolean, busy: Boolean, submit: (JSONObject) -> Unit) {
    val values = remember(draft) {
        mutableStateMapOf<String, String>().apply {
            for (key in draft.keys()) if (!draft.isNull(key)) put(key, draft.optString(key))
        }
    }
    var error by remember { mutableStateOf(false) }
    val broker = values["channel"] == "broker"
    val fields = if (plan) listOf("months" to "投资期限（月）", "cash" to "可用现金（元）",
        "need" to "计划用款（元，无则填 0）", "due" to "用款日期（无用款可留空）",
        "max_loss" to "最大可接受回撤（%）", "max_weight" to "单基金仓位上限（%）")
    else listOf("shares" to "剩余份额", "cost" to "剩余份额含费总成本（元）",
        "bought" to "买入日期", "confirmed" to "申购确认日期")
    LazyColumn(Modifier.imePadding(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            if (plan) Hint("按个人实际情况填写。金额以人民币计，比例范围为大于 0 至 100。")
            else {
                Text(draft.getString("code") + " · " + draft.getString("name"), fontWeight = FontWeight.Bold)
                if (draft.optInt("version") == 0) Hint("服务器尚未启用交易记录，当前按持仓批次录入。")
                Hint("只记录当前仍持有的份额。分红再投、折算或部分赎回后请同步更新份额与成本。")
                if (broker) Text("券商 · ETF") else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((channel, label) in channels - "broker")
                        FilterChip(values["channel"] == channel, { values["channel"] = channel }, { Text(label) })
                }
            }
        }
        for ((key, label) in fields) {
            if (key == "confirmed" && broker) continue
            val date = key in listOf("due", "bought", "confirmed")
            item(key) {
                if (date) {
                    DateField(label, values[key].orEmpty(), future = key == "due",
                        earliest = if (key == "confirmed") values["bought"] else null) { selected ->
                        values[key] = selected
                        if (key == "bought" && values["confirmed"].orEmpty() < selected) values.remove("confirmed")
                        error = false
                    }
                } else OutlinedTextField(values[key].orEmpty(), { values[key] = it.take(22); error = false },
                    Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
            }
        }
        item {
            Hint("记录保存在当前后端账号内，不会发送给模型。")
            if (error) Hint("请补全数字并选择所需日期。", warning)
            Button({
                runCatching { holdingPayload(draft, plan, values) }.onSuccess(submit).onFailure { error = true }
            }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text(if (plan) "保存设置" else "保存批次") }
        }
    }
}

@Composable
private fun PositionCard(pos: JSONObject, enabled: Boolean, ledger: Boolean, edit: (JSONObject) -> Unit,
                         delete: (JSONObject) -> Unit, update: () -> Unit, assess: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Section(pos.getString("code") + " · " + pos.getString("name")) {
        val lots = pos.rows("lots")
        FundLine("持有份额", pos.getString("shares") + " 份 · " + lots.size + " 批")
        FundLine("总成本 / 每份", pos.getString("cost") + " / " + pos.getString("average"))
        if (pos.has("warning")) Hint(pos.getString("warning"), warning)
        else {
            val q = pos.getJSONObject("quote")
            FundLine(if (pos.getBoolean("etf")) "收盘价" else "单位净值", q.getString("price") + " · " + q.getString("day"))
            FundLine("参考市值 / 盈亏", pos.getString("value") + " / " + pos.getString("profit") + " 元")
            if (!pos.isNull("gain")) FundLine("浮盈亏比例", pos.getString("gain") + "%")
            if (pos.has("weight")) FundLine("组合占比", pos.getString("weight") + "%")
            if (pos.optBoolean("over")) Hint("超过个人单基金上限", warning)
            if (!pos.getBoolean("etf")) FundLine("赎回费估算", if (pos.has("fee")) pos.getString("fee") + " 元" else "待核实")
            Hint(q.getString("source") + " · 估值为参考值，更新后再核对费用。")
        }
        if (ledger) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (action in listOf("buy", "sell")) OutlinedButton({
                val draft = lotDraft(pos).put("action", action)
                lots.map { it.getString("channel") }.distinct().singleOrNull()?.let { draft.put("channel", it) }
                edit(draft)
            }, enabled = enabled) { Text("记" + actions[action]) }
        }
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            TextButton({ expanded = !expanded }) { Text(if (expanded) "收起批次" else "查看批次") }
            TextButton(update, enabled = enabled) { Text("更新数据") }
            Button(assess, enabled = enabled) { Text("评估并保存") }
        }
        if (expanded) {
            if (!ledger) OutlinedButton({
                edit(lotDraft(pos).apply { remove("action") })
            }, enabled = enabled) { Text("增加批次") }
            for (lot in lots) {
                HorizontalDivider()
                val channel = channels[lot.getString("channel")] ?: "其他渠道"
                Text((if (lot.optString("origin") == "opening") "期初截至 " else "") + lot.getString("bought") + " · " + channel + " · " + lot.getString("shares") + " 份")
                Hint("成本 " + lot.getString("cost") + " 元" +
                    if (lot.has("profit")) " · 浮盈亏 " + lot.getString("profit") + " 元" else "")
                if (!lot.isNull("confirmed")) Hint("申购确认 " + lot.getString("confirmed"))
                if (lot.has("fee")) {
                    Hint("预计赎回确认 " + lot.getString("redeem_day") + " · 持有 " + lot.getInt("held_days") + " 天")
                    Hint("费率 " + lot.getString("rate") + " · 约 " + lot.getString("fee") + " 元 · 核对 " + lot.stamp("rules_at"))
                }
                if (lot.has("fee_note")) Hint(lot.getString("fee_note"))
                if (!lot.optBoolean("managed") && !lot.has("origin")) Row {
                    TextButton({ edit(lot) }, enabled = enabled) { Text("编辑") }
                    TextButton({ delete(lot) }, enabled = enabled) { Text("删除") }
                }
            }

        }
    }
}
