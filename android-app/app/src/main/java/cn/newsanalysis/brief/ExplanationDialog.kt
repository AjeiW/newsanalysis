package cn.newsanalysis.brief

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.net.URI

@Composable
internal fun ExplainButton(
    state: BriefState, title: String, allowPersonal: Boolean = false,
    pages: Int = 0, unit: String = "页", evidence: (Boolean, Int) -> Evidence?
) {
    var open by remember { mutableStateOf(false) }
    OutlinedButton({ open = true }, Modifier.fillMaxWidth(), enabled = !state.busy) {
        Text("AI 解读与提问 · $title")
    }
    if (!open) return
    val owner = state.session ?: return
    val model = state.model
    // Consent and question are deliberately discarded when the preview closes.
    var personal by remember(owner) { mutableStateOf(false) }
    var number by remember { mutableStateOf("1") }
    var question by remember { mutableStateOf("") }
    val source = remember(evidence, personal, number) { evidence(personal, number.toIntOrNull() ?: 0) }
    val ready = model.valid()
    val id = remember(owner, model, source, question) {
        if (ready) source?.cacheKey(owner.email, model, question) else null
    }
    var answer by remember(id) { mutableStateOf<String?>(null) }
    var error by remember(id) { mutableStateOf<String?>(null) }
    var checking by remember(id) { mutableStateOf(id != null) }
    val scroll = rememberScrollState()
    LaunchedEffect(id) {
        if (id != null) answer = state.cachedExplanation(id)
        checking = false
    }
    LaunchedEffect(answer, error) {
        if (answer != null || error != null) scroll.scrollTo(0)
    }
    AlertDialog(
        onDismissRequest = { if (!state.busy) open = false },
        title = { Text(title + " · " + if (answer == null) "发送预览" else "解读") },
        text = {
            Column(Modifier.verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (state.busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Hint("正在请求模型，请勿重复提交。")
                }
                error?.let { Hint(it, Color(0xff934219)) }
                answer?.let {
                    Text(it)
                    Hint("已加密缓存，重复查看不扣额度。请对照下方编号核实，模型解释可能有误，不作为交易指令。")
                    HorizontalDivider()
                }
                if (ready) {
                    Text(model.name + " · " + URI(model.base).host, fontWeight = FontWeight.SemiBold)
                    if (answer == null) Hint("确认后由本机直连，服务商按你的账户计费。")
                } else Hint("尚未配置模型。可先查看输入，配置后重新打开本页。")
                if (allowPersonal) {
                    Hint("这是当时的评估快照，不能据此判断当前交易状态。默认只发基金与策略数据。")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(personal, { personal = it }, enabled = !state.busy)
                        Text("本次附带个人风险摘要")
                    }
                    if (personal) Hint("包含仓位占比、上限、是否有现金缺口和评估限制。不会自动附加金额、份额或其他基金代码。",
                        Color(0xff934219))
                }
                if (pages > 0) OutlinedTextField(number,
                    { number = it.filter(Char::isDigit).take(5) }, singleLine = true, enabled = !state.busy,
                    label = { Text("选择第几$unit · 共 $pages $unit") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                OutlinedTextField(question, { question = it.take(200) }, enabled = !state.busy,
                    label = { Text("针对材料提问（选填）") }, maxLines = 4)
                Hint("问题也会发送，请勿填写密钥、账号或个人金额。每次只使用下方材料。")
                Text("问题与证据", fontWeight = FontWeight.SemiBold)
                Text(source?.input(question) ?: "请检查页码或段号。正文不完整时暂停解读。")
            }
        },
        confirmButton = {
            if (!ready) TextButton({ open = false; state.settings = true }) { Text("配置我的模型") }
            else if (answer == null) Button({
                if (source != null) {
                    error = null
                    state.explainEvidence(source, question) { result, failure ->
                        answer = result
                        error = failure
                    }
                }
            }, enabled = !state.busy && source != null && !checking) {
                Text(if (checking) "核对缓存…" else if (state.busy) "解读中…" else "确认发送")
            }
        },
        dismissButton = { TextButton({ open = false }, enabled = !state.busy) { Text("关闭") } }
    )
}
