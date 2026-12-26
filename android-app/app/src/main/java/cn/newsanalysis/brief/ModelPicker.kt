package cn.newsanalysis.brief

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URI

@Composable
internal fun ModelPicker(config: Model, enabled: Boolean, select: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var models by remember { mutableStateOf(emptyList<String>()) }
    val valid = config.canListModels()
    OutlinedButton({
        if (loading) return@OutlinedButton
        loading = true
        error = null
        scope.launch {
            try {
                models = withContext(Dispatchers.IO) { config.listModels() }
                if (models.isEmpty()) error = "未找到可用模型，请检查密钥权限或手动填写。"
            } catch (e: CancellationException) {
                throw e
            } catch (e: RequestError) {
                error = e.message
            } catch (_: IOException) {
                error = "连接模型服务失败，请检查地址和网络。"
            } catch (_: org.json.JSONException) {
                error = "模型列表格式异常，请检查地址或手动填写。"
            } finally {
                loading = false
            }
        }
    }, enabled = valid && enabled && !loading) {
        Text(if (loading) "获取中…" else "获取模型")
    }
    if (valid) Hint("使用密钥直连 " + URI(config.base).host + "，仅查询列表，不发送资讯和持仓。")
    error?.let { Hint(it, Color(0xff914420)) }
    if (models.isEmpty()) return
    var query by remember { mutableStateOf("") }
    val matches = remember(models, query) { models.filter { it.contains(query.trim(), ignoreCase = true) } }
    AlertDialog(
        onDismissRequest = { models = emptyList() },
        title = { Text("选择模型 · " + models.size) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Hint("请选择支持聊天和 JSON 回复的模型，选定后点击「保存模型」。")
                Field("搜索模型", query) { query = it }
                if (matches.isEmpty()) Hint("没有匹配的模型")
                LazyColumn(Modifier.heightIn(max = 340.dp)) {
                    items(matches, key = { it }) { id ->
                        Text(id, Modifier.fillMaxWidth().clickable {
                            select(id)
                            models = emptyList()
                        }.padding(vertical = 15.dp),
                            color = if (config.name == id) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface)
                        HorizontalDivider()
                    }
                }
            }
        },
        confirmButton = { TextButton({ models = emptyList() }) { Text("取消") } }
    )
}
