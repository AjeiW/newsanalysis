package cn.newsanalysis.brief

import android.view.ViewGroup
import android.widget.NumberPicker
import androidx.compose.foundation.layout.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.ZoneId

@Composable
internal fun DateField(
    label: String, value: String, future: Boolean = false, earliest: String? = null,
    onChange: (String) -> Unit
) {
    var open by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small, contentPadding = PaddingValues(16.dp)) {
        Text(label, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurface)
        Text(value.ifBlank { "选择日期" })
    }
    if (!open) return
    val today = LocalDate.now(ZoneId.of("Asia/Shanghai"))
    val start = earliest?.takeIf { it.isNotBlank() }?.let(LocalDate::parse)
    val min = if (future) today else start?.coerceAtMost(today) ?: LocalDate.of(1990, 1, 1)
    val max = if (future) today.plusYears(100) else today
    var selected by remember(value, min, max) {
        mutableStateOf((value.takeIf { it.isNotBlank() }?.let(LocalDate::parse) ?: start ?: today)
            .coerceIn(min, max))
    }
    val monthMin = if (selected.year == min.year) min.monthValue else 1
    val monthMax = if (selected.year == max.year) max.monthValue else 12
    val dayMin = if (selected.withDayOfMonth(1) == min.withDayOfMonth(1)) min.dayOfMonth else 1
    val dayMax = if (selected.withDayOfMonth(1) == max.withDayOfMonth(1)) max.dayOfMonth else selected.lengthOfMonth()
    AlertDialog(onDismissRequest = { open = false }, title = { Text(label) }, text = {
        Row(Modifier.fillMaxWidth()) {
            DateWheel("年", min.year..max.year, selected.year, Modifier.weight(1.45f)) {
                selected = selected.withYear(it).coerceIn(min, max)
            }
            DateWheel("月", monthMin..monthMax, selected.monthValue, Modifier.weight(1f)) {
                selected = selected.withMonth(it).coerceIn(min, max)
            }
            DateWheel("日", dayMin..dayMax, selected.dayOfMonth, Modifier.weight(1f)) {
                selected = selected.withDayOfMonth(it.coerceAtMost(selected.lengthOfMonth())).coerceIn(min, max)
            }
        }
    }, confirmButton = {
        TextButton({ onChange(selected.toString()); open = false }) { Text("确定") }
    }, dismissButton = {
        Row {
            if (future && value.isNotEmpty()) TextButton({ onChange(""); open = false }) { Text("清空") }
            TextButton({ open = false }) { Text("取消") }
        }
    })
}

@Composable
private fun DateWheel(unit: String, range: IntRange, current: Int, modifier: Modifier, select: (Int) -> Unit) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        AndroidView(modifier = Modifier.weight(1f).height(180.dp), factory = { context ->
            NumberPicker(context).apply {
                descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                contentDescription = unit
            }
        }, update = { wheel ->
            wheel.minValue = range.first
            wheel.maxValue = range.last
            wheel.wrapSelectorWheel = false
            if (wheel.value != current) wheel.value = current
            wheel.setOnValueChangedListener { _, _, next -> select(next) }
        })
        Text(unit, style = MaterialTheme.typography.titleMedium)
    }
}
