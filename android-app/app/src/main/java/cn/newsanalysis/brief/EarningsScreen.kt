package cn.newsanalysis.brief

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.YearMonth

internal data class FundIncome(val name: String, val amount: BigDecimal?, val sourceIndex: Int = 0) {
    val text: String get() = amount?.let { (if (it.signum() > 0) "+" else "") + it.toPlainString() } ?: "—"
}

internal fun incomeAmount(raw: String) = raw.toBigDecimalOrNull()?.setScale(2, RoundingMode.HALF_UP)

internal fun rankedIncome(rows: List<FundIncome>, descending: Boolean) =
    rows.sortedWith(compareBy<FundIncome> { it.amount == null }
        .thenBy { if (descending) it.amount?.negate() else it.amount })

@Composable
private fun incomeColor(amount: BigDecimal?): Color = when (amount?.signum()) {
    1 -> if (isSystemInDarkTheme()) Color(0xffff8383) else Color(0xffc52b36)
    -1 -> if (isSystemInDarkTheme()) Color(0xff48d69e) else Color(0xff00794f)
    else -> muted
}

@Composable
internal fun EarningsScreen(state: BriefState) {
    var points by remember { mutableStateOf<List<JSONObject>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var day by rememberSaveable { mutableStateOf<String?>(null) }
    var descending by rememberSaveable { mutableStateOf(true) }
    LaunchedEffect(refresh, state.foregroundVersion) {
        failed = false
        points = null
        try {
            points = state.homeBook().rows("earnings")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PageHeader("收益", state::navigateBack)
            Spacer(Modifier.weight(1f))
            TextButton({ refresh++ }, enabled = failed || points != null) { Text("刷新") }
        }
        val data = points
        when {
            failed -> Hint("收益加载失败，请点击刷新重试。")
            data == null -> if (!state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            data.isEmpty() -> Hint("暂无收益记录，录入持仓后可查看收益。")
            else -> {
                val dates = remember(data) { data.map { LocalDate.parse(it.getString("day")) } }
                val selected = data.indexOfFirst { it.getString("day") == day }.takeIf { it >= 0 } ?: data.lastIndex
                val point = data[selected]
                val select: (Int) -> Unit = { day = dates[it].toString() }
                val rows = remember(point, descending) {
                    rankedIncome(point.rows("funds").mapIndexed { index, fund ->
                        FundIncome(fund.getString("name"), incomeAmount(fund.optString("daily")), index)
                    }, descending)
                }
                val summary: @Composable () -> Unit = {
                    EarningsCard(data, selected, select)
                    Spacer(Modifier.height(12.dp))
                    IncomeCalendar(data, dates, selected, select)
                    Spacer(Modifier.height(12.dp))
                    Section("收益明细") {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("${dates[selected]} · 元", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            OutlinedButton({ descending = !descending }) {
                                Text(if (descending) "收益从高到低 ↓" else "收益从低到高 ↑")
                            }
                        }
                        if (!point.has("funds")) Hint("当前服务器暂未提供每日基金明细。")
                        else if (rows.isEmpty()) Hint("当日没有持仓或交易。")
                    }
                }
                // Keep the calendar mounted for short reports. Long reports still virtualize fund rows.
                if (rows.size <= 8) {
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
                        summary()
                        rows.forEach { IncomeRow(it) }
                    }
                } else {
                    LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                        item { summary() }
                        items(rows, key = { it.sourceIndex }, contentType = { "income" }) { IncomeRow(it) }
                    }
                }
            }
        }
    }
}

@Composable
private fun IncomeRow(row: FundIncome) {
    Surface {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(Modifier.fillMaxWidth().padding(vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(row.name, Modifier.weight(1f))
                Text(row.text, color = incomeColor(row.amount), fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun IncomeCalendar(points: List<JSONObject>, dates: List<LocalDate>, selected: Int, select: (Int) -> Unit) {
    val month = YearMonth.from(dates[selected])
    val first = dates.indexOfFirst { YearMonth.from(it) == month }
    val last = dates.indexOfLast { YearMonth.from(it) == month }
    val indices = remember(dates) { dates.indices.associateBy { dates[it] } }
    Section("收益日历") {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            TextButton({ select(first - 1) }, enabled = first > 0) { Text("上月") }
            Text("${month.year}年${month.monthValue}月", fontWeight = FontWeight.SemiBold)
            TextButton({ select(last + 1) }, enabled = last < dates.lastIndex) { Text("下月") }
        }
        val offset = month.atDay(1).dayOfWeek.value - 1
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val minWidth = 36.dp * LocalDensity.current.fontScale
            val overflow = maxWidth < minWidth * 7
            val width = if (overflow) minWidth else maxWidth / 7
            Column(if (overflow) Modifier.horizontalScroll(rememberScrollState()) else Modifier) {
                Row {
                    "一二三四五六日".forEach {
                        Box(Modifier.width(width).heightIn(min = 32.dp), contentAlignment = Alignment.Center) {
                            Text(it.toString(), style = MaterialTheme.typography.labelMedium, color = muted)
                        }
                    }
                }
                for (week in 0 until (offset + month.lengthOfMonth() + 6) / 7) {
                    Row {
                        for (weekday in 0..6) {
                            val number = week * 7 + weekday - offset + 1
                            val cell = Modifier.width(width).heightIn(min = 48.dp)
                            if (number !in 1..month.lengthOfMonth()) {
                                Spacer(cell)
                                continue
                            }
                            val date = month.atDay(number)
                            val i = indices[date]
                            val value = i?.let { incomeAmount(points[it].optString("daily")) }
                            val active = i == selected
                            val background = if (active) cell.background(gold, RoundedCornerShape(10.dp)) else cell
                            val action = if (i != null) background.clickable { select(i) } else background
                            Column(action.semantics { contentDescription = "$date " + (value?.toPlainString() ?: "暂无完整收益") },
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center) {
                                Text(number.toString(), color = when {
                                    active -> masthead
                                    i == null -> muted.copy(alpha = 0.55f)
                                    else -> MaterialTheme.colorScheme.onSurface
                                })
                                Spacer(Modifier.height(4.dp))
                                val dot = Modifier.size(6.dp)
                                Spacer(if (value == null) dot else dot.background(incomeColor(value), RoundedCornerShape(50)))
                            }
                        }
                    }
                }
            }
        }
        Hint("红点盈利，绿点亏损，灰点持平。无点表示暂无完整收益。")
    }
}
