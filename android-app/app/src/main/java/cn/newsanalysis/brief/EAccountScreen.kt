package cn.newsanalysis.brief

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID

// The built-in statement is always compared against invented lots, even if opened via the picker.
internal fun exampleBook() = JSONObject("""
    {"positions":[
      {"code":"000001","lots":[
        {"channel":"alipay","shares":"700","confirmed":"2026-12-01"},
        {"channel":"alipay","shares":"300","confirmed":"2026-12-08"},
        {"channel":"ttfund","shares":"80.00","confirmed":"2026-11-30"}]},
      {"code":"110022","lots":[{"channel":"alipay","shares":"250","bought":"2026-12-03"}]},
      {"code":"000006","lots":[{"channel":"alipay","shares":"40","confirmed":"2026-12-16"}]}
    ]}
""")

@Composable
internal fun EAccountScreen(book: JSONObject, state: BriefState) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var reading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var statement by remember { mutableStateOf<EStatement?>(null) }
    var checks by remember { mutableStateOf(emptyList<ECheck>()) }
    var pending by remember { mutableStateOf<Pair<ECheck, String>?>(null) }
    val saved = remember { mutableStateMapOf<Pair<String, String>, Boolean>() }
    fun load(uri: Uri?) {
        if (reading || state.busy || saved.isNotEmpty()) return
        reading = true
        statement = null
        checks = emptyList()
        error = ""
        scope.launch {
            try {
                val (file, result) = withContext(Dispatchers.IO) {
                    val stream = when {
                        uri == null -> context.assets.open("efund_demo.xlsx")
                        uri.scheme == "content" -> context.contentResolver.openInputStream(uri)
                        else -> null
                    } ?: throw StatementError("无法打开文件，请从系统文件选择器重试。")
                    val source = stream.use { readEAccountFile(it) }
                    val parsed = if (uri == null) source.copy(demo = true) else source
                    parsed to reconcile(parsed, if (parsed.demo) exampleBook() else book)
                }
                statement = file
                checks = result
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = if (e is StatementError) e.message.orEmpty()
                    else "无法读取表格，请确认文件完整、未加密，且为 .xlsx 格式。"
            } finally {
                reading = false
            }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) load(uri)
    }
    val file = statement
    val idle = !reading && !state.busy
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Section("导入持有信息") {
                Hint("选择基金E账户导出的 .xlsx 文件。原表只在本机读取，按基金代码、销售机构和份额日期核对。")
                Button({
                    picker.launch(arrayOf("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                        "application/octet-stream"))
                }, enabled = idle && saved.isEmpty(), modifier = Modifier.fillMaxWidth()) { Text("选择 Excel 文件") }
                OutlinedButton({ load(null) }, enabled = idle && saved.isEmpty(), modifier = Modifier.fillMaxWidth()) {
                    Text("试用模拟数据")
                }
                if (reading && !state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (error.isNotEmpty()) Hint(error, warning)
            }
        }
        if (file != null) {
            item {
                Section(if (file.demo) "模拟对账 · 只读" else "对账预览") {
                    if (file.demo) Hint("文件和账本均为虚构数据，不会写入你的持仓。", warning)
                    val changed = checks.count { it.status == Match.CHANGED }
                    val same = checks.count { it.status == Match.SAME }
                    val fresh = checks.count { it.status == Match.NEW }
                    val skipped = checks.size - changed - same - fresh + file.issues.size
                    Text("可建期初 ${fresh - saved.size}  ·  一致 $same  ·  差异 $changed  ·  待核对 $skipped")
                    Hint("仅核对表内记录。差额可能来自买卖、分红再投或折算，不自动改账。")
                    if (!file.demo) {
                        Hint("仅新持仓可补填实际成本。点核对时向服务器查询基金代码，确认后才保存期初。")
                        if (saved.isNotEmpty()) Hint("已保存 ${saved.size} 笔。换文件前请先返回持仓页刷新余额。")
                    }
                }
            }
            items(checks) { check ->
                val row = check.item
                val key = row.code to row.channel
                val recorded = !file.demo && saved[key] == true
                Section("${row.code}  ${row.name}") {
                    val source = channels.getValue(row.channel)
                    Hint("$source · 份额日期 ${row.day} · 第 ${row.row} 行")
                    Text("表内 ${row.shares.toPlainString()} 份 · " + if (recorded) "已保存期初" else check.status.label)
                    when (check.status) {
                        Match.CHANGED -> {
                            val delta = check.difference
                            val sign = if (delta.signum() > 0) "+" else ""
                            Hint("账本 ${check.current.toPlainString()} 份，差额 $sign${delta.toPlainString()} 份。", warning)
                        }
                        Match.DUPLICATE -> Hint("可能重复或涉及多个账户，请逐项核对。未合并份额。", warning)
                        Match.LEGACY -> Hint("其他渠道已有同一基金，请先排除重复记账。", warning)
                        Match.STALE -> Hint("该渠道有更晚的记录，请用最新文件核对。", warning)
                        Match.UNSUPPORTED -> Hint("暂不支持场内持仓。", warning)
                        Match.NEW -> if (check.canOpen && !recorded) {
                            OutlinedButton({
                                state.verifyOpening(row) { name -> pending = check to name }
                            }, enabled = idle) { Text("核对基金并补填成本") }
                        }
                        Match.SAME -> Unit
                    }
                }
            }
            if (file.issues.isNotEmpty()) {
                item { Text("已跳过 ${file.issues.size} 行") }
                items(file.issues) { Hint(it, warning) }
            }
        }
    }
    pending?.let { (check, name) ->
        val row = check.item
        var cost by remember(check) { mutableStateOf("") }
        val id = remember(check) { UUID.randomUUID().toString() }
        val body = runCatching { openingPayload(check, cost) }.getOrNull()
        AlertDialog(onDismissRequest = { if (idle) pending = null },
            title = { Text("确认新增期初持仓") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${row.code}  $name")
                    Hint("表内名称 · ${row.name}")
                    Text("${channels.getValue(row.channel)} · ${row.day} · ${row.shares.toPlainString()} 份")
                    Hint("请核对基金名称和份额类别。填写剩余份额的含费总成本，不能用当前市值代替。")
                    OutlinedTextField(cost, { cost = it.take(18) }, enabled = idle,
                        label = { Text("含费总成本（元）") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                    if (cost.isNotBlank() && body == null) Hint("金额须大于 0，最多两位小数。", warning)
                }
            }, confirmButton = {
                TextButton({
                    if (body != null) state.personal("transactions/$id", "PUT", body) {
                        saved[row.code to row.channel] = true
                        pending = null
                    }
                }, enabled = idle && body != null) { Text("确认保存") }
            }, dismissButton = { TextButton({ pending = null }, enabled = idle) { Text("取消") } })
    }
}
