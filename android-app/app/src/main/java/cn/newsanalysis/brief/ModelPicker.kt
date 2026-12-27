package cn.newsanalysis.brief

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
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
internal fun ModelPicker(config: Model, name: String, enabled: Boolean, select: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var models by remember { mutableStateOf(emptyList<String>()) }
    val valid = config.canListModels()
    var testing by remember(config.name) { mutableStateOf(false) }
    fun fetch() {
        if (loading) return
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
            } catch (_: IllegalArgumentException) {
                error = "请检查模型地址和密钥格式。"
            } catch (_: org.json.JSONException) {
                error = "模型列表格式异常，请检查地址或手动填写。"
            } finally {
                loading = false
            }
        }
    }
    OutlinedTextField(name, select, singleLine = true, label = { Text("模型名称") },
        modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp),
        trailingIcon = {
            IconButton(::fetch, enabled = valid && enabled && !loading && !testing) {
                if (loading) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                else Icon(Icons.Default.ArrowDropDown, "获取模型并选择")
            }
        })
    if (valid) Hint("列表从 " + URI(config.base).host + " 获取，不发送资讯和持仓。")
    error?.let { Hint(it, Color(0xff914420)) }
    key(config.name) {
        ConnectionTest(config, enabled && !loading, testing) { testing = it }
    }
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

@Composable
private fun ConnectionTest(config: Model, enabled: Boolean, testing: Boolean, setTesting: (Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var passed by remember { mutableStateOf(false) }
    OutlinedButton({ confirm = true }, enabled = enabled && config.valid() && !testing) {
        Text(if (testing) "测试中…" else "测试连通")
    }
    if (passed) Hint("连接成功，模型已按要求返回 JSON。")
    failure?.let { Hint(it, Color(0xff914420)) }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("测试模型连通性") },
        text = { Text("将向 ${URI(config.base).host} 的 ${config.name} 发送一条简短测试消息，可能消耗模型额度。不发送资讯或持仓，也不会保存配置。") },
        dismissButton = { TextButton({ confirm = false }) { Text("取消") } },
        confirmButton = {
            TextButton({
                if (testing || !confirm) return@TextButton
                confirm = false
                setTesting(true)
                passed = false
                failure = null
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { config.testConnection() }
                        passed = true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: RequestError) {
                        failure = e.message
                    } catch (_: java.net.SocketTimeoutException) {
                        failure = "测试超时，请检查网络或稍后重试。"
                    } catch (_: IOException) {
                        failure = "连接失败，请检查服务地址和网络。"
                    } catch (_: IllegalArgumentException) {
                        failure = "请检查模型地址和密钥格式。"
                    } catch (_: org.json.JSONException) {
                        failure = "服务已响应，但未返回兼容的 JSON 聊天结果。"
                    } finally {
                        setTesting(false)
                    }
                }
            }) { Text("发送测试") }
        })
}
