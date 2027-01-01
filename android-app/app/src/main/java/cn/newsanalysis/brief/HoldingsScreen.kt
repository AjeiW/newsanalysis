package cn.newsanalysis.brief

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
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
    var reviewTab by remember { mutableStateOf<ReviewTab?>(null) }
    val history = reviewTab == ReviewTab.HISTORY
    val holdingsScroll = rememberLazyListState()
    val fundsScroll = rememberLazyListState()
    val historyScroll = rememberLazyListState()
    var report by remember { mutableStateOf<JSONObject?>(null) }
    var removal by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<JSONObject?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    fun reset() {
        state.message = ""
        book = null
        draft = null
        report = null
        reload++
    }
    fun showReviews(tab: ReviewTab?) {
        if (history != (tab == ReviewTab.HISTORY)) reset()
        reviewTab = tab
    }
    fun assess(code: String) {
        state.personal("reviews/$code", "POST") { report = it }
    }
    fun editPlan() {
        plan = true
        draft = book?.optJSONObject("plan") ?: JSONObject()
    }
    fun leave() {
        when {
            importing && state.busy -> return
            importing -> { importing = false; reset() }
            state.busy -> back()
            report != null -> if (history) report = null else reset()
            draft != null && book != null -> draft = null
            transactions -> { transactions = false; reset() }
            reviewTab != null -> showReviews(null)
            else -> back()
        }
    }
    BackHandler { leave() }
    LaunchedEffect(reload, state.foregroundVersion) {
        if (draft == null && report == null && !importing && removal == null && deleting == null &&
            (book == null || (!transactions && !history)))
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
        report != null -> if (history) "历史快照" else "评估详情"
        draft?.has("edit_revision") == true -> "修改期初持仓"
        draft != null -> if (plan) "资金与风险设置" else if (draft?.has("action") == true) "记交易" else "持仓批次"
        transactions -> "交易记录"
        reviewTab != null -> "基金评估"
        else -> "我的持仓"
    }
    val root = fund == null && draft == null && report == null && !transactions && reviewTab == null && !importing
    @Composable
    fun body() {
        Column {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                if (root) RootTitle(title, Modifier.weight(1f))
                else Box(Modifier.weight(1f)) { PageHeader(title, ::leave) }
                if (draft == null && report == null && !importing)
                    TextButton(::reset, enabled = !state.busy) { Text("刷新") }
            }
            val editor = draft
            val review = report
            val tab = reviewTab
            val data = book
            when {
                editor != null -> ReadingColumn {
                    if (!plan && editor.has("action")) TransactionEditor(editor, state.busy,
                        data?.optBoolean("opening_edit_enabled") == true) { body ->
                        val suffix = if (editor.has("edit_revision")) "/opening" else ""
                        state.personal("transactions/" + editor.getString("id") + suffix, "PUT", body) { reset() }
                    } else HoldingEditor(editor, plan, state.busy) { body ->
                        val path = if (plan) "risk-plan" else "holdings/" + editor.getString("id")
                        state.personal(path, "PUT", body) { reset() }
                    }
                }
                review != null -> ReadingColumn {
                    key(review.getString("id")) {
                        ReviewScreen(review, history, state) { removal = "reviews/" + review.getString("id") }
                    }
                }
                tab != null -> ReadingColumn {
                    ReviewList(tab, data, state.busy, if (history) historyScroll else fundsScroll,
                        select = ::showReviews, assess = ::assess, editPlan = ::editPlan,
                        open = { id -> state.personal("reviews/$id") { report = it } })
                }
                data == null -> if (!state.busy) Text("未读取到数据，请刷新。", Modifier.padding(16.dp))
                importing -> EAccountScreen(data, state)
                transactions -> LazyColumn(contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item { Hint("按录入时间倒序。每只基金各渠道可从最近一笔有效记录开始撤回。") }
                    if (data.rows("items").isEmpty()) item { Text("暂无交易记录") }
                    for (entry in data.rows("items")) item(key = entry.getString("id")) {
                        TransactionRow(entry, !state.busy, edit = { plan = false; draft = entry }) {
                            removal = "transactions/" + entry.getString("id")
                        }
                    }
                }
                else -> BoxWithConstraints(Modifier.fillMaxSize()) {
                    val split = splitWindow(maxWidth.value.toInt(), LocalDensity.current.fontScale)
                    val positions = remember(data) { data.rows("positions") }
                    val ledger = data.optBoolean("transactions_enabled")
                    var expanded by remember(data) { mutableStateOf(emptySet<String>()) }
                    val lotWidth = (maxWidth.value * (if (split) .6f else 1f) - 56f) / LocalDensity.current.fontScale
                    val edit: (JSONObject) -> Unit = { plan = false; draft = it }
                    val delete: (JSONObject) -> Unit = {
                        removal = "holdings/" + it.getString("id") + "?version=" + it.getInt("version")
                    }
                    @Composable
                    fun summary() {
                        val width = maxWidth.value * (if (split) .4f else 1f) - 32
                        val paired = width >= 286 * LocalDensity.current.fontScale
                        ActionPair(paired, { modifier ->
                            OutlinedButton({ state.earningsPage = true }, modifier) { Text("查看收益 ›") }
                            if (!paired) Spacer(Modifier.height(8.dp))
                        }, { modifier ->
                            OutlinedButton({ showReviews(ReviewTab.FUNDS) }, modifier, enabled = !state.busy) {
                                Text("基金评估 ›")
                            }
                        })
                        Spacer(Modifier.height(8.dp))
                        val overview = remember(data) { readHomeBook(data) }
                        Section("基金组合 · 最新估值") {
                            FundLine("含费总成本", data.getString("cost") + " 元")
                            FundLine("参考市值", overview.value?.let { "$it 元" } ?: "—")
                            FundLine("浮动盈亏", overview.profit?.let { "$it 元" } ?: "—")
                            ValuationStatus(overview)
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
                                TextButton(::editPlan, enabled = !state.busy) {
                                    Text("资金与风险设置")
                                }
                                TextButton({ showReviews(ReviewTab.HISTORY) }, enabled = !state.busy) { Text("历史评估") }
                            }
                            Hint("从基金详情录入新基金。长按基金卡片可评估或删除持仓。")
                        }
                    }
                    Row {
                        if (split) Column(Modifier.fillMaxWidth(.4f).verticalScroll(rememberScrollState()).padding(16.dp)) {
                            summary()
                        }
                        LazyColumn(Modifier.weight(1f), state = holdingsScroll, contentPadding = PaddingValues(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (!split) item { summary() }
                            if (positions.isEmpty()) item {
                                Hint("暂无持仓。在基金详情选择「记交易」即可添加。")
                            }
                            for (pos in positions) {
                                val code = pos.getString("code")
                                val open = code in expanded
                                item(key = code, contentType = "position") {
                                    PositionCard(pos, !state.busy, ledger, open,
                                        remove = { deleting = pos },
                                        toggle = { expanded = if (open) expanded - code else expanded + code },
                                        edit = edit,
                                        update = { state.personal("holdings/$code/refresh", "POST") { reset() } },
                                        assess = { assess(code) })
                                }
                                if (open) {
                                    val lots = pos.getJSONArray("lots")
                                    items(lots.length(), key = { "lot:" + lots.getJSONObject(it).getString("id") },
                                        contentType = { "lot" }) { index ->
                                        LotCard(lots.getJSONObject(index), lotWidth, !state.busy, edit, delete)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (fund == null) TabLayout(state, root) { body() } else body()
    deleting?.let { pos ->
        val code = pos.getString("code")
        AlertDialog(onDismissRequest = { deleting = null },
            title = { Text("删除持仓？") },
            text = {
                Text("$code · ${pos.getString("name")}\n\n将删除全部 ${pos.getJSONArray("lots").length()} 批持仓，归档对应渠道的已确认流水，并从历史收益中移除。这项操作无法撤销，不会提交卖出委托。")
            },
            confirmButton = {
                TextButton({
                    deleting = null
                    state.personal("holdings/by-code/$code?revision=" + pos.getString("revision"), "DELETE") { reset() }
                }, enabled = !state.busy) { Text("删除持仓", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton({ deleting = null }) { Text("取消") } })
    }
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
                if (broker) Text("券商 · ETF") else Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PositionCard(pos: JSONObject, enabled: Boolean, ledger: Boolean, expanded: Boolean,
                         remove: () -> Unit, toggle: () -> Unit, edit: (JSONObject) -> Unit,
                         update: () -> Unit, assess: () -> Unit) {
    var showActions by remember(pos) { mutableStateOf(false) }
    val canAssess = pos.reviewUnavailable() == null
    val canDelete = !pos.isNull("revision")
    val gestures = Modifier.combinedClickable(enabled = enabled, onClick = toggle,
        onClickLabel = if (expanded) "收起批次" else "查看批次",
        onLongClickLabel = "打开持仓操作菜单",
        onLongClick = if (canAssess || canDelete) ({ showActions = true }) else null)
    if (showActions) {
        PositionActions(pos, enabled, dismiss = { showActions = false },
            assess = if (canAssess) assess else null, remove = if (canDelete) remove else null)
    }
    Section(pos.getString("code") + " · " + pos.getString("name"), gestures) {
        val lots = pos.getJSONArray("lots")
        FundLine("持有份额", pos.getString("shares") + " 份 · " + lots.length() + " 批")
        FundLine("总成本 / 每份", pos.getString("cost") + " / " + pos.getString("average"))
        val etf = pos.getBoolean("etf")
        val stale = pos.has("warning")
        if (stale) Hint(pos.getString("warning"), warning)
        val q = if (stale) pos.optJSONObject("latest") else pos.optJSONObject("quote")
        val amounts = if (stale) q else pos
        if (q != null) {
            val label = if (etf) "收盘价" else "单位净值"
            FundLine(if (stale) "最近$label" else label, q.getString("price") + " · " + q.getString("day"))
        }
        if (!pos.optBoolean("ledger_only")) {
            fun metric(row: JSONObject?, key: String, unit: String = " 元") =
                if (row == null || row.isNull(key)) "—" else row.getString(key) + unit
            FundLine("持有金额", metric(amounts, "value"))
            FundLine("昨日收益", metric(pos, "yesterday"))
            FundLine("持有收益", metric(amounts, "profit"))
            FundLine("持有收益率", metric(amounts, "gain", "%"))
            FundLine("累计收益", metric(pos.optJSONObject("latest"), "total"))
            if (pos.has("yesterday_day") && pos.isNull("yesterday"))
                Hint(pos.getString("yesterday_day") + " 非交易日或缺少可比估值，昨日收益暂空。")
        }
        if (!stale) {
            if (pos.has("weight")) FundLine("组合占比", pos.getString("weight") + "%")
            if (pos.optBoolean("over")) Hint("超过个人单基金上限", warning)
            if (!etf) FundLine("赎回费估算", if (pos.has("fee")) pos.getString("fee") + " 元" else "待核实")
        }
        if (q != null) {
            val source = if (etf) "行情来源" else "净值来源"
            Hint("$source · " + q.getString("source") + "，持仓渠道见批次。")
            if (stale && q.has("value")) Hint("按当前份额和最近价格估算，累计收益含已记账的历史盈亏。")
        }
        pos.optJSONObject("nav_result")?.let { nav ->
            val day = nav.getString("day")
            if (pos.has("warning") && !pos.has("latest")) {
                FundLine("最近净值 · $day", nav.getString("price"))
                FundLine("该日市值", nav.getString("value") + " 元")
            }
            if (nav.has("interval")) {
                FundLine("区间收益", nav.getString("interval") + " 元")
                Hint(nav.getString("from_day") + " 至 " + day + "，中间缺少净值")
            } else if (nav.has("daily")) {
                if (day != pos.optString("yesterday_day") || pos.isNull("yesterday"))
                    FundLine("$day 收益", nav.getString("daily") + " 元")
            } else Hint("缺少可比较的期初估值，暂不计算单日收益。")
            if (nav.getString("total") != pos.optJSONObject("latest")?.optString("total"))
                FundLine("截至 $day 累计收益", nav.getString("total") + " 元")
        }
        if (ledger) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (action in listOf("buy", "sell")) OutlinedButton({
                val draft = lotDraft(pos).put("action", action)
                pos.rows("lots").map { it.getString("channel") }.distinct().singleOrNull()?.let { draft.put("channel", it) }
                edit(draft)
            }, enabled = enabled) { Text("记" + actions[action]) }
        }
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            TextButton(toggle) { Text(if (expanded) "收起批次" else "查看批次") }
            TextButton(update, enabled = enabled && !pos.optBoolean("ledger_only")) { Text("更新数据") }
        }
        if (expanded && !ledger) OutlinedButton({
            edit(lotDraft(pos).apply { remove("action") })
        }, enabled = enabled) { Text("增加批次") }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PositionActions(pos: JSONObject, enabled: Boolean, dismiss: () -> Unit,
                            assess: (() -> Unit)?, remove: (() -> Unit)?) {
    ModalBottomSheet(onDismissRequest = dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 8.dp)) {
            Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 12.dp)) {
                Text(pos.getString("name"), style = MaterialTheme.typography.titleMedium)
                Hint(pos.getString("code"))
            }
            HorizontalDivider()
            if (assess != null) {
                ListItem(
                    headlineContent = { Text("评估并保存") },
                    leadingContent = { Icon(painterResource(R.drawable.nav_funds), null) },
                    modifier = Modifier.clickable(enabled = enabled, role = Role.Button) { dismiss(); assess() }
                )
            }
            if (remove != null) {
                val error = MaterialTheme.colorScheme.error
                ListItem(
                    headlineContent = { Text("删除持仓", color = error) },
                    leadingContent = { Icon(Icons.Default.Delete, null, tint = error) },
                    modifier = Modifier.clickable(enabled = enabled, role = Role.Button) { dismiss(); remove() }
                )
            }
        }
    }
}

@Composable
private fun LotCard(lot: JSONObject, available: Float, enabled: Boolean,
                    edit: (JSONObject) -> Unit, delete: (JSONObject) -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LotSummary(lot, available)
            if (!lot.isNull("confirmed")) Hint("申购确认 " + lot.getString("confirmed"))
            if (lot.has("fee")) {
                Hint("预计赎回确认 " + lot.getString("redeem_day") + " · 持有 " + lot.getInt("held_days") + " 天")
                Hint("费率 " + lot.getString("rate") + " · 约 " + lot.getString("fee") + " 元 · 核对 " + lot.stamp("rules_at"))
            }
            if (lot.has("fee_note")) Hint(lot.getString("fee_note"))
            lot.optJSONObject("opening")?.let { original ->
                Hint("历史已实现盈亏 " + original.optString("prior_realized", "0.00") + " 元")
                OutlinedButton({ edit(original) }, enabled = enabled) { Text("修改期初") }
            }
            if (!lot.optBoolean("managed") && !lot.has("origin")) Row {
                TextButton({ edit(lot) }, enabled = enabled) { Text("编辑") }
                TextButton({ delete(lot) }, enabled = enabled) { Text("删除") }
            }
        }
    }
}

@Composable
private fun LotSummary(lot: JSONObject, available: Float) {
    val channel = channels[lot.getString("channel")] ?: "其他渠道"
    val date = (if (lot.optString("origin") == "opening") "期初截至 " else "买入 ") + lot.getString("bought")
    val metrics = listOf(
        "持有份额" to lot.getString("shares"),
        "成本（元）" to lot.getString("cost"),
        "浮盈亏（元）" to if (lot.isNull("profit")) "—" else lot.getString("profit")
    )
    val stacked = available < 276 || metrics.any { it.second.length * 9 > (available - 16) / 3 }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (stacked) {
            Column {
                Text(channel, style = MaterialTheme.typography.titleSmall)
                Hint(date)
            }
            metrics.forEach { (label, value) -> FundLine(label, value) }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(channel, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Hint(date)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                metrics.forEach { (label, value) ->
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Hint(label)
                        Text(value, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
    }
}
