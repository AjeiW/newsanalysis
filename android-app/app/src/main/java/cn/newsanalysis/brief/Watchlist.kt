package cn.newsanalysis.brief

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp

@Composable
internal fun Watchlist(state: BriefState) {
    val focus = LocalFocusManager.current
    val saved = remember(state.prefs.stocks) { keywords(state.prefs.stocks) }
    var input by rememberSaveable { mutableStateOf("") }
    var removing by remember { mutableStateOf<String?>(null) }
    val merged = (saved + keywords(input)).distinct()
    val error = when {
        input.isBlank() -> null
        merged.size > 100 -> "最多可添加 100 项"
        merged.any { it.codePointCount(0, it.length) > 32 } -> "每项最多 32 个字符"
        merged.size == saved.size -> "没有新的股票代码或名称"
        else -> null
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        item { RootTitle("自选股票") }
        if (!state.ready) {
            item {
                Column(Modifier.padding(horizontal = 16.dp)) {
                    Hint(if (state.busy) "正在读取自选股票…" else "未能读取自选股票，请重新加载。")
                    if (!state.busy) TextButton(state::refresh) { Text("重新加载") }
                }
            }
            return@LazyColumn
        }
        item {
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(input, { input = it }, enabled = !state.busy,
                    modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp),
                    label = { Text("股票代码或名称") }, singleLine = true, isError = error != null)
                if (error != null) Hint(error, warning) else Hint("多只股票用逗号或空格分隔。添加后自动保存。")
                Button({
                    focus.clearFocus()
                    state.saveStocks(merged) { input = "" }
                }, Modifier.fillMaxWidth(), enabled = !state.busy && input.isNotBlank() && error == null,
                    shape = RoundedCornerShape(10.dp), colors = actionColors()) { Text("添加自选") }
                Spacer(Modifier.height(4.dp))
                Text("已关注  ${saved.size} / 100", style = MaterialTheme.typography.titleMedium)
                Hint("新闻「仅自选」同时匹配这里的股票和设置中的行业。")
                Spacer(Modifier.height(4.dp))
            }
        }
        items(saved, key = { it }) { stock ->
            Surface(Modifier.fillMaxWidth().pointerInput(stock, state.busy) {
                if (!state.busy) detectTapGestures(onLongPress = { removing = stock })
            }) {
                Column(Modifier.padding(start = 16.dp, end = 8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stock, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        TextButton({ removing = stock }, enabled = !state.busy) { Text("移除") }
                    }
                    HorizontalDivider()
                }
            }
        }
    }
    removing?.let { stock ->
        AlertDialog(onDismissRequest = { removing = null },
            title = { Text("从自选中移除？") }, text = { Text(stock) },
            confirmButton = { TextButton({
                removing = null
                state.saveStocks(saved - stock)
            }, enabled = !state.busy) { Text("移除", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton({ removing = null }) { Text("取消") } })
    }
}
