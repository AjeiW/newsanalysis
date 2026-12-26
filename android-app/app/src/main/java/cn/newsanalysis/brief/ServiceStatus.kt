package cn.newsanalysis.brief

import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException

private val address = Regex("[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}")
internal fun validEmail(value: String) = value.trim().let { it.length <= 254 && address.matches(it) }

internal fun connectionHint(error: IOException, local: Boolean): String = when {
    error is RequestError && error.status == 503 -> "服务暂时不可用，请稍后重试。"
    error is RequestError && error.status == 404 -> "服务未提供检查接口，请核对后端版本。"
    error is RequestError -> error.message.orEmpty()
    error is SSLException -> "无法建立安全连接，请核对设备时间和服务证书。"
    error is SocketTimeoutException -> "服务响应超时，请稍后重试。"
    local -> "未能连接本机后端。请确认电脑端服务已启动，USB 真机还需设置端口转发。"
    else -> "无法连接服务，请检查网络或稍后重试。"
}

internal data class ServiceStatus(val available: Boolean, val detail: String)

internal fun serviceStatus(data: JSONObject): ServiceStatus =
    if (data.optString("service") == "brief" && data.optString("status") == "ok" &&
        data.optInt("api") == 1)
        ServiceStatus(true, "连接正常，服务和数据库可用")
    else ServiceStatus(false, "未识别到兼容的财报速递服务，请核对后端地址和版本。")
