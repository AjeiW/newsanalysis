package cn.newsanalysis.brief

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import kotlin.math.roundToInt

@Composable
internal fun EarningsCard(book: JSONObject) {
    val points = remember(book) { book.rows("earnings") }
    if (points.isEmpty()) return
    var selected by remember(book) { mutableIntStateOf(points.lastIndex) }
    val point = points[selected]
    val values = remember(points) {
        points.map { if (it.isNull("total")) null else it.getDouble("total") }
    }
    val valid = values.filterNotNull()
    val top = maxOf(0.0, valid.maxOrNull() ?: 0.0)
    val bottom = minOf(0.0, valid.minOrNull() ?: 0.0)
    val ink = MaterialTheme.colorScheme.primary
    val grid = MaterialTheme.colorScheme.outlineVariant
    fun amount(key: String) = if (point.isNull(key)) "—" else point.getString(key) + " 元"
    Section("组合收益 · " + point.getString("day")) {
        FundLine("当日收益", amount("daily"))
        FundLine("累计收益", amount("total"))
        if (point.isNull("total")) {
            Hint("行情待更新  " + point.getJSONArray("missing").join("、").replace("\"", ""))
        } else if (point.isNull("daily")) {
            Hint("期初余额或缺少前一交易日估值，当日收益待核实。")
        }
        if (points.size > 1 && valid.isNotEmpty()) {
            Hint("累计收益曲线（元） · 点击查看各日收益")
            Canvas(Modifier.fillMaxWidth().height(128.dp).padding(6.dp).pointerInput(points) {
                detectTapGestures { tap ->
                    selected = (tap.x / size.width * points.lastIndex).roundToInt().coerceIn(points.indices)
                }
            }) {
                fun x(i: Int) = size.width * i / points.lastIndex
                fun y(v: Double) = if (top == bottom) size.height / 2
                    else size.height * ((top - v) / (top - bottom)).toFloat()
                drawLine(grid, Offset(0f, y(0.0)), Offset(size.width, y(0.0)))
                drawLine(grid, Offset(x(selected), 0f), Offset(x(selected), size.height))
                var last: Offset? = null
                values.forEachIndexed { i, v ->
                    val current = v?.let { Offset(x(i), y(it)) }
                    if (current != null) {
                        last?.let { drawLine(ink, it, current, 2.dp.toPx()) }
                        drawCircle(ink, if (selected == i) 4.dp.toPx() else 1.dp.toPx(), current)
                    }
                    last = current
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Hint(points.first().getString("day"))
                Hint(points.last().getString("day"))
            }
            Row {
                TextButton({ selected-- }, enabled = selected > 0) { Text("前一日") }
                TextButton({ selected++ }, enabled = selected < points.lastIndex) { Text("后一日") }
                TextButton({ selected = points.lastIndex }, enabled = selected != points.lastIndex) { Text("最新") }
            }
        }
        Hint("按确认或生效日记账，含已录入的卖出净额和分红。期初按剩余成本计，行情缺失处断开。")
    }
}
