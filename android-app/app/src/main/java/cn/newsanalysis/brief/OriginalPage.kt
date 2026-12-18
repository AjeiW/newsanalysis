package cn.newsanalysis.brief

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.math.roundToInt

private const val MAX_PDF = 32L * 1024 * 1024
private val attachment = Regex("https://static\\.cninfo\\.com\\.cn/finalpage/\\d{4}-\\d{2}-\\d{2}/\\d{6,20}\\.[pP][dD][fF]")

internal fun trustedOriginal(url: String, checksum: String) =
    attachment.matches(url) && checksum.matches(Regex("[a-f0-9]{64}"))

private fun digest(file: File): String {
    val hash = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input ->
        val buffer = ByteArray(65536)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            hash.update(buffer, 0, n)
        }
    }
    return hash.digest().joinToString("") { "%02x".format(it) }
}

// Cache just one verified public attachment. Never send the app session or model key here.
@Synchronized
private fun renderOriginal(cache: File, url: String, checksum: String, page: Int): Bitmap {
    require(trustedOriginal(url, checksum))
    val recent = File(cache, "last-disclosure.pdf")
    if (!recent.isFile || recent.length() > MAX_PDF || digest(recent) != checksum) {
        val temp = File.createTempFile("disclosure-", ".pdf", cache)
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10000
            connection.readTimeout = 15000
            check(connection.responseCode == 200 && connection.contentLengthLong <= MAX_PDF)
            connection.inputStream.use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(65536)
                    var total = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        check(total <= MAX_PDF)
                        output.write(buffer, 0, n)
                    }
                }
            }
            check(digest(temp) == checksum && temp.renameTo(recent))
        } finally {
            connection.disconnect()
            temp.delete()
        }
    }
    val descriptor = ParcelFileDescriptor.open(recent, ParcelFileDescriptor.MODE_READ_ONLY)
    val renderer = try { PdfRenderer(descriptor) } catch (e: Exception) {
        descriptor.close()
        throw e
    }
    return renderer.use {
        it.openPage(page).use { sheet ->
            val scale = 2400f / maxOf(sheet.width, sheet.height)
            val bitmap = Bitmap.createBitmap((sheet.width * scale).roundToInt(),
                (sheet.height * scale).roundToInt(), Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.WHITE)
            sheet.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            bitmap
        }
    }
}

@Composable
internal fun OriginalPage(document: JSONObject, index: Int, close: () -> Unit) {
    BackHandler(onBack = close)
    val cache = LocalContext.current.cacheDir
    var image by remember { mutableStateOf<Bitmap?>(null) }
    var failed by remember { mutableStateOf(false) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val transform = rememberTransformableState { zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 4f)
        offset = if (scale == 1f) Offset.Zero else offset + pan
    }
    LaunchedEffect(document, index) {
        try {
            image = withContext(Dispatchers.IO) {
                renderOriginal(cache, document.getString("pdf_url"), document.getString("checksum"), index)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    Column(Modifier.fillMaxSize()) {
        PageHeader("原版 · 第 ${index + 1} 页", close)
        Box(Modifier.fillMaxWidth().weight(1f).clipToBounds(), contentAlignment = Alignment.Center) {
            val bitmap = image
            if (bitmap != null) {
                Image(bitmap.asImageBitmap(), "公告原版页面", Modifier.fillMaxSize()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = offset.y
                    }.transformable(transform))
            } else if (failed) Text("无法获取或校验此版本，请返回详情查看原件。", Modifier.padding(20.dp))
            else CircularProgressIndicator()
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("双指缩放 · 拖动查看", Modifier.weight(1f))
            TextButton({ scale = 1f; offset = Offset.Zero }) { Text("复位") }
        }
    }
}
