package cn.newsanalysis.brief

import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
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

internal data class IncomeCurve(val values: List<Double?>, val connected: BooleanArray,
                               val top: Double, val bottom: Double)

internal fun incomeCurve(points: List<JSONObject>): IncomeCurve {
    val values = points.map { it.optDouble("total", it.optDouble("partial_total")).takeIf(Double::isFinite) }
    val valid = values.filterNotNull()
    val missing = points.map { it.optString("missing") }
    val connected = BooleanArray(points.size) { i ->
        i > 0 && values[i] != null && values[i - 1] != null && missing[i] == missing[i - 1]
    }
    return IncomeCurve(values, connected, maxOf(0.0, valid.maxOrNull() ?: 0.0), minOf(0.0, valid.minOrNull() ?: 0.0))
}

@Composable
internal fun EarningsCard(points: List<JSONObject>, selected: Int, onSelect: (Int) -> Unit) {

    if (points.isEmpty()) return

    val point = points[selected]
    val curve = remember(points) { incomeCurve(points) }
    val selection = rememberUpdatedState(selected)
    val ink = MaterialTheme.colorScheme.primary
    val grid = MaterialTheme.colorScheme.outlineVariant
    fun amount(key: String) = when {
        !point.isNull(key) -> point.getString(key) + " 元"
        point.has("partial_$key") -> point.getString("partial_$key") + " 元（部分）"
        else -> "—"
    }
    fun codes(key: String) = point.optJSONArray(key)?.join("、")?.replace("\"", "").orEmpty()
    Section("收益总览 · " + point.getString("day")) {
        FundLine("当日收益", amount("daily"))
        FundLine("累计收益", amount("total"))
        val missing = codes("missing")
        val excluded = codes("daily_missing")
        if (missing.isNotEmpty()) Hint("累计收益未计入（缺行情或仅记账）  $missing")
        if (excluded.isNotEmpty()) {
            Hint("当日收益未计入（期初或缺相邻估值）  $excluded")
        } else if (point.isNull("daily")) {
            Hint("期初余额或缺少前一交易日估值，当日收益待核实。")
        }
        if (points.size > 1 && curve.values.any { it != null }) {
            Hint("累计收益曲线（元） · 点击查看各日收益")
            Spacer(Modifier.fillMaxWidth().height(128.dp).padding(6.dp).pointerInput(points) {
                detectTapGestures { tap ->
                    onSelect((tap.x / size.width * points.lastIndex).roundToInt().coerceIn(points.indices))
                }
            }.drawWithCache {
                fun x(i: Int) = size.width * i / points.lastIndex
                fun y(v: Double) = if (curve.top == curve.bottom) size.height / 2
                    else size.height * ((curve.top - v) / (curve.top - curve.bottom)).toFloat()
                val path = Path()
                val dots = curve.values.mapIndexed { i, value ->
                    value?.let {
                        val dot = Offset(x(i), y(it))
                        if (curve.connected[i]) path.lineTo(dot.x, dot.y) else path.moveTo(dot.x, dot.y)
                        dot
                    }
                }
                val stroke = Stroke(2.dp.toPx())
                onDrawBehind {
                    val index = selection.value
                    drawLine(grid, Offset(0f, y(0.0)), Offset(size.width, y(0.0)))
                    drawLine(grid, Offset(x(index), 0f), Offset(x(index), size.height))
                    drawPath(path, ink, style = stroke)
                    dots.forEachIndexed { i, dot ->
                        if (dot != null) drawCircle(ink, if (index == i) 4.dp.toPx() else 1.dp.toPx(), dot)
                    }
                }
            })
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Hint(points.first().getString("day"))
                Hint(points.last().getString("day"))
            }
            Row {
                TextButton({ onSelect(selected - 1) }, enabled = selected > 0) { Text("前一日") }
                TextButton({ onSelect(selected + 1) }, enabled = selected < points.lastIndex) { Text("后一日") }
                TextButton({ onSelect(points.lastIndex) }, enabled = selected != points.lastIndex) { Text("最新") }
            }
        }
        Hint("累计收益含已补录的期初历史盈亏、后续卖出盈亏和现金分红。期初不计入当日收益，行情缺失处断开。")
    }
}
