package cn.newsanalysis.brief

import androidx.compose.foundation.layout.*
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp

// Use the actual app window, including split-screen and freeform resizing.
internal fun splitWindow(widthDp: Int, fontScale: Float) =
    widthDp >= 840 * fontScale.coerceAtLeast(1f)

@Composable
internal fun ListAndDetail(
    selected: Boolean,
    list: @Composable () -> Unit,
    detail: @Composable () -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val split = splitWindow(maxWidth.value.toInt(), LocalDensity.current.fontScale)
        Row(Modifier.widthIn(max = if (selected && !split) 720.dp else 1360.dp).fillMaxSize()) {
            if (split || !selected) {
                val width = if (selected) Modifier.fillMaxWidth(0.40f) else Modifier.fillMaxWidth()
                Box(width.fillMaxHeight()) { list() }
                if (selected) VerticalDivider()
            }
            if (selected) Box(Modifier.weight(1f).fillMaxHeight()) { detail() }
        }
    }
}

@Composable
internal fun ActionPair(paired: Boolean, first: @Composable (Modifier) -> Unit, second: @Composable (Modifier) -> Unit) {
    if (paired) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        first(Modifier.weight(1f))
        second(Modifier.weight(1f))
    } else {
        first(Modifier.fillMaxWidth())
        second(Modifier.fillMaxWidth())
    }
}

@Composable
internal fun ReadingColumn(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Box(Modifier.widthIn(max = 720.dp).fillMaxSize()) { content() }
    }
}
