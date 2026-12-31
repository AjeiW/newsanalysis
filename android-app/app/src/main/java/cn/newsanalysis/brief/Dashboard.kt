package cn.newsanalysis.brief

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

internal enum class HomeModule(val title: String) {
    BOOK("持仓"), RETURN("收益"), POSITIONS("持仓明细"), WATCH("自选股票"), PLAN("资金计划")
}

internal fun homeModules(raw: String?): List<HomeModule> {
    val names = raw.orEmpty().split(",")
    return HomeModule.entries.filter { it.name in names }.ifEmpty {
        HomeModule.entries.filterNot { it == HomeModule.PLAN }
    }
}

internal data class HomeBook(val positions: List<JSONObject>, val cost: String, val value: String?,
    val profit: String?, val date: String, val plan: JSONObject?, val latest: JSONObject?,
    val priced: Int)

internal fun readHomeBook(data: JSONObject): HomeBook {
    val positions = data.getJSONArray("positions").let { rows -> List(rows.length()) { rows.getJSONObject(it) } }
    val complete = positions.isNotEmpty() && data.getBoolean("complete") &&
        !data.isNull("value") && !data.isNull("profit")
    val estimate = data.optJSONObject("latest") ?: data.takeIf { complete }
    return HomeBook(positions, data.getString("cost"), estimate?.getString("value"),
        estimate?.getString("profit"),
        data.optString("expected").ifBlank { "日期待核实" }, data.optJSONObject("plan"),
        data.optJSONArray("earnings")?.let { it.optJSONObject(it.length() - 1) },
        estimate?.optInt("count", positions.size) ?: 0)
}

@Composable
internal fun ValuationStatus(book: HomeBook) {
    val pending = book.positions.filter { !it.optBoolean("ledger_only") && !it.has("value") }
    val ledger = book.positions.count { it.optBoolean("ledger_only") }
    if (pending.isNotEmpty()) {
        Hint("待更新 ${pending.size} 只 · 目标日 ${book.date}", warning)
        pending.forEach { pos ->
            val price = pos.optJSONObject("latest")
            val status = when {
                price == null -> "暂无行情"
                !price.has("value") -> "折算后待更新 · 上次 " + price.getString("day")
                else -> "按 " + price.getString("day") + if (pos.optBoolean("etf")) " 收盘价" else " 净值"
            }
            Hint(pos.optString("code") + " · " + status)
        }
    } else if (book.priced > 0) Hint("估值日期  " + book.date)
    if (ledger > 0) Hint("另有 $ledger 只仅记账，未计入估值。")
    if (book.priced < book.positions.size) Hint("已估值 ${book.priced} / ${book.positions.size} 只", warning)
}

@Composable
internal fun Dashboard(state: BriefState) {
    val user = state.session?.email ?: return
    val context = LocalContext.current
    val storage = remember(context) { context.getSharedPreferences("home_modules", Context.MODE_PRIVATE) }
    val id = remember(user) { hash(user) }
    var modules by remember(id) { mutableStateOf(homeModules(storage.getString(id, null))) }
    var editing by rememberSaveable { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var book by remember(id) { mutableStateOf<HomeBook?>(null) }
    var failed by remember { mutableStateOf(false) }
    val needsBook = modules.any { it != HomeModule.WATCH }
    LaunchedEffect(id, needsBook, refresh, state.foregroundVersion) {
        if (!needsBook) return@LaunchedEffect
        failed = false
        book = null
        try {
            book = readHomeBook(state.homeBook())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    val current = book
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            RootTitle("首页", Modifier.weight(1f))
            TextButton({ editing = true }) { Text("自定义") }
            IconButton({
                refresh++
                if (!state.ready) state.refresh()
            }, enabled = !state.busy && (current != null || failed || !needsBook)) {
                Icon(Icons.Default.Refresh, "刷新首页")
            }
        }
        LazyVerticalGrid(GridCells.Adaptive(340.dp), contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, 24.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (needsBook && current == null) item(span = { GridItemSpan(maxLineSpan) }) {
                if (failed) TextButton({ refresh++ }) { Text("持仓读取失败，点击重试") }
                else LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            val visible = modules.filter { it == HomeModule.WATCH || current != null }
            items(visible, key = { it.name }) { module ->
                if (module == HomeModule.WATCH || current != null) {
                    Surface(onClick = {
                        if (module == HomeModule.RETURN) state.earningsPage = true
                        else state.selectTab(if (module == HomeModule.WATCH) MainTab.WATCHLIST else MainTab.HOLDINGS)
                    }, enabled = !state.busy, shape = RoundedCornerShape(16.dp)) {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(module.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                                Text(when (module) {
                                    HomeModule.WATCH -> "管理 ›"
                                    HomeModule.RETURN -> "查看收益 ›"
                                    else -> "查看持仓 ›"
                                },
                                    color = muted, style = MaterialTheme.typography.bodySmall)
                            }
                            if (module == HomeModule.WATCH) {
                                val stocks = keywords(state.prefs.stocks)
                                if (!state.ready) Hint(if (state.busy) "正在读取自选…" else "自选未加载，请刷新首页")
                                else if (stocks.isEmpty()) Hint("还没有自选股票，点击添加")
                                else {
                                    Text(stocks.take(5).joinToString("  ·  "))
                                    Hint("共 ${stocks.size} 项")
                                }
                            } else if (current != null) BookContent(module, current)
                        }
                    }
                }
            }
        }
    }
    if (editing) {
        var selected by remember { mutableStateOf(modules) }
        AlertDialog(onDismissRequest = { editing = false }, title = { Text("自定义首页") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Hint("至少选择一个模块，仅对本机当前账号生效。")
                    HomeModule.entries.forEach { option ->
                        val checked = option in selected
                        Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox) {
                            selected = if (it) selected + option else selected - option
                        }.heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(option.title, Modifier.weight(1f))
                            Checkbox(checked, null)
                        }
                    }
                }
            },
            confirmButton = {
                Button({
                    val raw = selected.joinToString(",") { it.name }
                    storage.edit().putString(id, raw).apply()
                    modules = homeModules(raw)
                    editing = false
                }, enabled = selected.isNotEmpty(), colors = actionColors()) { Text("保存") }
            },
            dismissButton = { TextButton({ editing = false }) { Text("取消") } })
    }
}

@Composable
private fun BookContent(module: HomeModule, book: HomeBook) {
    if (module == HomeModule.PLAN) {
        val plan = book.plan
        if (plan == null) Hint("前往持仓设置资金计划")
        else {
            FundLine("可用现金", plan.optString("cash", "—") + " 元")
            FundLine("计划用款", plan.optString("need", "—") + " 元")
            FundLine("投资期限", plan.optString("months", "—") + " 个月")
        }
        return
    }
    if (module == HomeModule.RETURN && book.latest != null) {
        val point = book.latest
        Hint("当日收益（元）  ·  " + point.optString("day"))
        Text(if (point.isNull("daily")) point.optString("partial_daily", "—") else point.getString("daily"),
            fontSize = 30.sp, lineHeight = 38.sp, fontWeight = FontWeight.Bold)
        val total = if (point.isNull("total")) point.optString("partial_total", "") else point.getString("total")
        Text("累计收益  " + if (total.isBlank()) "—" else "$total 元")
        if (point.isNull("daily") || point.isNull("total")) Hint("仅显示可计算部分，净值日期见持仓页", warning)
        return
    }
    if (book.positions.isEmpty()) {
        Hint("还没有持仓，可在基金详情中记交易")
        return
    }
    when (module) {
        HomeModule.BOOK, HomeModule.RETURN -> {
            val income = module == HomeModule.RETURN
            val amount = if (income) book.profit else book.value
            Hint(if (income) "持仓浮动盈亏（元）" else "参考市值（元）")
            Text(amount ?: "—", fontSize = 30.sp, lineHeight = 38.sp, fontWeight = FontWeight.Bold)
            if (!income && book.profit != null) Text("浮动盈亏  ${book.profit} 元")
            if (income) Hint("不含已实现收益、现金分红和退出费用")
            else Text("含费成本  ${book.cost} 元  ·  ${book.positions.size} 只基金")
            ValuationStatus(book)
        }
        HomeModule.POSITIONS -> {
            Hint("按持仓成本列出前 3 只基金（元）")
            book.positions.sortedByDescending { it.optString("cost").toBigDecimalOrNull() }.take(3).forEach { pos ->
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(pos.optString("name", pos.optString("code")), Modifier.weight(1f))
                    Text(pos.optString("cost", "—"), Modifier.widthIn(max = 140.dp), fontWeight = FontWeight.Medium)
                }
            }
        }
        else -> Unit
    }
}
