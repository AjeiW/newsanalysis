package cn.newsanalysis.brief

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

@Composable
internal fun Login(state: BriefState) {
    var email by rememberSaveable { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    val valid = validEmail(email)
    var remaining by remember { mutableIntStateOf(0) }
    LaunchedEffect(state.resendAfter) {
        do {
            remaining = ((state.resendAfter - SystemClock.elapsedRealtime() + 999) / 1000)
                .coerceIn(0, 60).toInt()
            if (remaining > 0) delay(1000)
        } while (remaining > 0)
    }
    val cooldown = if (email.trim().lowercase() == state.sentTo) remaining else 0
    @Composable
    fun form() {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("邮箱登录", fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Hint("首次验证成功后自动创建账号")
            OutlinedTextField(email, {
                if (email.trim().lowercase() != it.trim().lowercase()) code = ""
                email = it.take(254)
            }, Modifier.fillMaxWidth(), singleLine = true, enabled = !state.busy,
                shape = RoundedCornerShape(9.dp), label = { Text("邮箱地址") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email))
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val paired = maxWidth >= 268.dp * LocalDensity.current.fontScale
                @Composable
                fun codeField(modifier: Modifier) {
                    OutlinedTextField(code, { code = it.filter { c -> c in '0'..'9' }.take(6) },
                        modifier, singleLine = true, enabled = !state.busy,
                        shape = RoundedCornerShape(9.dp), label = { Text("6 位验证码") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                }
                @Composable
                fun requestCode() {
                    TextButton({ state.requestCode(email) }, enabled = valid && !state.busy && cooldown == 0) {
                        Text(if (cooldown > 0) "${cooldown} 秒后重发" else "获取验证码")
                    }
                }
                if (paired) Row(verticalAlignment = Alignment.CenterVertically) {
                    codeField(Modifier.weight(1f))
                    requestCode()
                } else Column(horizontalAlignment = Alignment.End) {
                    codeField(Modifier.fillMaxWidth())
                    requestCode()
                }
            }
            Button({ state.login(email, code) }, Modifier.fillMaxWidth().heightIn(min = 52.dp),
                shape = RoundedCornerShape(9.dp), colors = actionColors(),
                enabled = valid && !state.busy && code.length == 6) {
                Text("登录", fontSize = 17.sp, fontWeight = FontWeight.Bold)
            }
            HorizontalDivider()
            ServiceCheck(state)
            if (BuildConfig.DEBUG && backendUrl.startsWith("http://"))
                Hint("本地调试版 · 开发模式的验证码显示在电脑服务终端。")
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val split = splitWindow(maxWidth.value.toInt(), LocalDensity.current.fontScale)
        Column(Modifier.widthIn(max = if (split) 1060.dp else 504.dp)
            .verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(28.dp)) {
            if (split) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(48.dp)) {
                    Box(Modifier.weight(1f)) { Welcome(true) }
                    Box(Modifier.weight(1f)) { form() }
                }
            } else {
                Welcome(false)
                form()
            }
        }
    }
}

@Composable
private fun Welcome(wide: Boolean) {
    Surface(shape = RoundedCornerShape(14.dp)) {
        Column(Modifier.fillMaxWidth().padding(if (wide) 36.dp else 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Surface(color = androidx.compose.ui.graphics.Color.White, shape = RoundedCornerShape(10.dp)) {
                    BriefMark(Modifier.padding(4.dp).size(if (wide) 44.dp else 34.dp))
                }
                Text("财报速递", color = MaterialTheme.colorScheme.onSurface, fontSize = if (wide) 36.sp else 26.sp,
                    lineHeight = if (wide) 46.sp else 35.sp, fontWeight = FontWeight.Bold)
            }
            Text("读公告，查基金，核对持仓风险", color = muted)
            if (wide) {
                Spacer(Modifier.height(36.dp))
                Canvas(Modifier.fillMaxWidth().height(178.dp)) {
                    for (i in 0..4) {
                        val y = size.height * i / 4
                        drawLine(gold.copy(alpha = .18f), Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
                    }
                    val values = listOf(.84f, .71f, .76f, .56f, .61f, .35f, .44f, .27f, .33f, .09f)
                    val path = Path()
                    values.forEachIndexed { i, v ->
                        val x = size.width * i / values.lastIndex
                        if (i == 0) path.moveTo(x, v * size.height) else path.lineTo(x, v * size.height)
                    }
                    drawPath(path, gold, style = Stroke(3.dp.toPx()))
                    drawCircle(gold, 6.dp.toPx(), Offset(size.width, size.height * values.last()))
                }
            }
        }
    }
}

@Composable
internal fun ServiceCheck(state: BriefState) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { Hint("财报速递  " + BuildConfig.VERSION_NAME) }
            TextButton(state::checkService, enabled = !state.busy) { Text("检查连接") }
        }
        if (BuildConfig.DEBUG) Hint("后端  $backendUrl")
        state.service?.let {
            Hint(it.detail, if (it.available) MaterialTheme.colorScheme.primary else warning)
        }
    }
}
