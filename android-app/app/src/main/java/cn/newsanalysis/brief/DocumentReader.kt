package cn.newsanalysis.brief

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import org.json.JSONObject

internal fun documentPages(content: String) = content.split('\u000c')
internal fun matchingPages(pages: List<String>, query: String): List<Int> =
    pages.indices.filter { pages[it].contains(query.trim(), ignoreCase = true) }

private fun highlighted(text: String, query: String) = buildAnnotatedString {
    append(text)
    if (query.isNotEmpty()) {
        var start = text.indexOf(query, ignoreCase = true)
        while (start >= 0) {
            val end = start + query.length
            addStyle(SpanStyle(color = Color(0xff302200), background = Color(0xffffe09b)), start, end)
            start = text.indexOf(query, end, ignoreCase = true)
        }
    }
}

@Composable
internal fun DocumentReader(row: JSONObject, close: () -> Unit) {
    BackHandler(onBack = close)
    val doc = row.getJSONObject("document")
    val pages = remember(row) { documentPages(row.getString("content")) }
    val ocr = remember(row) {
        val listed = doc.getJSONArray("ocr_pages")
        List(listed.length()) { listed.getInt(it) }.toSet()
    }
    val unit = if (doc.optString("kind") == "pdf") "页" else "段"
    var original by rememberSaveable(row.getString("id")) { mutableIntStateOf(-1) }
    val available = unit == "页" && trustedOriginal(doc.optString("pdf_url"), doc.optString("checksum"))
    var search by rememberSaveable { mutableStateOf("") }
    var jump by rememberSaveable { mutableStateOf("") }
    val query = search.trim()
    val indices = remember(row, query) { matchingPages(pages, query) }
    val scroll = rememberLazyListState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(query) {
        if (query.isNotEmpty() && indices.isNotEmpty()) scroll.scrollToItem(0)
    }
    if (available && original in pages.indices) {
        OriginalPage(doc, original) { original = -1 }
        return
    }
    Column(Modifier.fillMaxSize()) {
        PageHeader("公告全文 · ${pages.size} $unit", close)
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(row.getString("title"), fontSize = 15.sp, maxLines = 2, fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(search, { search = it.take(60) }, singleLine = true,
                    label = { Text("搜索全文") }, modifier = Modifier.weight(1f))
                if (query.isEmpty()) {
                    OutlinedTextField(jump, { jump = it.filter(Char::isDigit).take(4) }, singleLine = true,
                        label = { Text(unit + "码") }, modifier = Modifier.width(84.dp))
                    val target = (jump.toIntOrNull() ?: 0) - 1
                    TextButton(onClick = { scope.launch { scroll.scrollToItem(target) } },
                        enabled = target in pages.indices, modifier = Modifier.height(64.dp)) { Text("跳转") }
                } else {
                    TextButton({ search = "" }, Modifier.height(64.dp)) { Text("清空") }
                }
            }
            val caption = if (query.isEmpty()) "可长按选取文字 · 表格与数值请核对原件"
                else "匹配 ${indices.size} $unit · 共 ${pages.size} $unit"
            Text(caption, fontSize = 13.sp, color = MaterialTheme.colorScheme.primary)
        }
        LazyColumn(Modifier.fillMaxSize(), state = scroll, contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(indices, key = { it }) { i ->
                Surface(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        val label = "第 ${i + 1} $unit" +
                            if (i + 1 in ocr) "  ·  OCR 识别，请核对原件" else ""
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Text(label, Modifier.weight(1f), color = MaterialTheme.colorScheme.primary, fontSize = 13.sp)
                            if (available) TextButton({ original = i }) { Text("查看本页原版") }
                        }
                        if (pages[i].isBlank()) Text("本页未能提取文字，请查看原始 PDF。")
                        else SelectionContainer {
                            Text(remember(i, query, row) { highlighted(pages[i], query) },
                                fontSize = 16.sp, lineHeight = 26.sp)
                        }
                    }
                }
            }
        }
    }
}
