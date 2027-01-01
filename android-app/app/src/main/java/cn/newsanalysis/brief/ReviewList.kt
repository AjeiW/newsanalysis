package cn.newsanalysis.brief

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

internal enum class ReviewTab(val label: String) { FUNDS("持有基金"), HISTORY("历史评估") }

internal fun JSONObject.reviewUnavailable() = when {
    optBoolean("ledger_only") -> "仅支持记账"
    optBoolean("nav_only") -> "仅支持净值估算"
    else -> null
}

private val reviewTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneOffset.ofHours(8))
internal fun JSONObject.reviewCreated(): String = reviewTime.format(Instant.ofEpochSecond(getLong("created")))

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ReviewList(
    tab: ReviewTab, data: JSONObject?, busy: Boolean, scroll: LazyListState,
    select: (ReviewTab) -> Unit, assess: (String) -> Unit, editPlan: () -> Unit, open: (String) -> Unit
) {
    Column {
        PrimaryTabRow(selectedTabIndex = tab.ordinal, containerColor = MaterialTheme.colorScheme.background) {
            ReviewTab.entries.forEach { option ->
                Tab(tab == option, onClick = { select(option) }, enabled = !busy,
                    selectedContentColor = accent, unselectedContentColor = muted) {
                    Text(option.label, Modifier.padding(vertical = 13.dp), style = MaterialTheme.typography.titleMedium)
                }
            }
        }
        if (data == null) {
            if (!busy) Text("未读取到数据，请刷新。", Modifier.padding(16.dp))
            return@Column
        }
        val history = tab == ReviewTab.HISTORY
        val rows = remember(data, tab) {
            if (history) data.rows("items")
            else data.rows("positions").sortedBy { it.reviewUnavailable() != null }
        }
        LazyColumn(state = scroll, contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                when {
                    history && rows.isEmpty() -> Text("暂无历史评估。选择一只持有基金，评估后可在这里回看。")
                    history -> Hint("最近 20 份快照，仅反映生成时的情况。删除持仓后仍可回看。")
                    rows.isEmpty() -> Text("暂无持仓。先在基金详情中记一笔交易。")
                    else -> {
                        val plan = data.optJSONObject("plan")
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                if (plan == null) Hint("未设置个人风险上限", warning)
                                else {
                                    Text("仓位上限 " + plan.getString("max_weight") + "%", style = MaterialTheme.typography.bodyMedium)
                                    Text("回撤上限 " + plan.getString("max_loss") + "%", style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                            TextButton(editPlan, enabled = !busy) { Text("风险设置") }
                        }
                        Hint("评估会保存当时的组合持仓与风险设置，仅本账号可见。")
                        if (!data.optBoolean("complete")) Hint("缺少同日估值，组合占比暂不可用。", warning)
                    }
                }
            }
            items(rows, key = { it.getString(if (history) "id" else "code") }) { row ->
                if (history) {
                    Surface(onClick = { open(row.getString("id")) }, enabled = !busy,
                        shape = MaterialTheme.shapes.medium) {
                        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(row.getString("name"), style = MaterialTheme.typography.titleMedium)
                                Hint(row.getString("code") + "  ·  " + row.reviewCreated())
                                Text(row.getString("action"), style = MaterialTheme.typography.bodyMedium)
                            }
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = muted)
                        }
                    }
                } else ReviewFund(row, !busy) { assess(row.getString("code")) }
            }
        }
    }
}

@Composable
private fun ReviewFund(pos: JSONObject, enabled: Boolean, assess: () -> Unit) {
    val reason = pos.reviewUnavailable()
    Surface(shape = MaterialTheme.shapes.medium) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(16.dp)) {
            val stacked = maxWidth.value < 290 * LocalDensity.current.fontScale
            @Composable fun label(modifier: Modifier) {
                Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(pos.getString("name"), style = MaterialTheme.typography.titleMedium)
                    val weight = if (pos.isNull("weight")) "占比待核实" else "占比 " + pos.getString("weight") + "%"
                    Hint(pos.getString("code") + "  ·  " + (reason ?: weight))
                    if (pos.optBoolean("over")) Hint("超过单基金上限", warning)
                }
            }
            @Composable fun action() {
                if (reason == null) FilledTonalButton(assess, enabled = enabled,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) { Text("评估并保存") }
            }
            if (stacked) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                label(Modifier.fillMaxWidth())
                action()
            } else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                label(Modifier.weight(1f))
                action()
            }
        }
    }
}
