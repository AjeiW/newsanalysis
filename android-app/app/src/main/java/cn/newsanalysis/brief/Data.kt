package cn.newsanalysis.brief

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class Session(val email: String, val token: String)
data class Model(val base: String = "", val name: String = "", val key: String = "")
data class Prefs(val stocks: String = "", val industries: String = "",
                 val enabled: Boolean = false, val time: String = "08:30") {
    fun withStocks(entries: List<String>) = copy(stocks = entries.joinToString("、"))
    fun withReminders(industries: String, enabled: Boolean, time: String) =
        copy(industries = industries, enabled = enabled, time = time)
}

fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
    .joinToString("") { "%02x".format(it) }

class Vault(context: Context) {
    private val root = context.noBackupFilesDir
    private val alias = "brief-v1"
    private val key: SecretKey by lazy {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }
    val installation = File(root, "installation").run {
        if (!exists()) writeText(UUID.randomUUID().toString())
        readText()
    }

    private fun read(name: String): JSONObject? {
        val file = AtomicFile(File(root, name))
        return runCatching {
            val bytes = file.readFully()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
            cipher.updateAAD(name.toByteArray())
            JSONObject(String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8))
        }.getOrNull()
    }

    private fun write(name: String, value: JSONObject?) {
        val file = AtomicFile(File(root, name))
        if (value == null) return file.delete()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(name.toByteArray())
        val data = cipher.iv + cipher.doFinal(value.toString().toByteArray())
        val stream = file.startWrite()
        try {
            stream.write(data)
            file.finishWrite(stream)
        } catch (e: IOException) {
            file.failWrite(stream)
            throw e
        }
    }

    fun session() = read("session")?.let { Session(it.getString("email"), it.getString("token")) }
    fun setSession(value: JSONObject?) = write("session", value)
    fun model(user: String) = read("model-" + hash(user))?.let {
        Model(it.getString("base"), it.getString("name"), it.getString("key"))
    } ?: Model()
    fun saveModel(user: String, model: Model?) = write("model-" + hash(user), model?.let {
        JSONObject().put("base", it.base).put("name", it.name).put("key", it.key)
    })
    internal fun legacyAnalysis(id: String) = read("analysis-" + id)?.opt("text") as? String
    internal fun analysis(id: String) = read("analysis-" + id)?.let { runCatching { Explanation.fromCache(it) }.getOrNull() }
    internal fun cache(id: String, answer: Explanation) = write("analysis-" + id, answer.json())
    fun clearReviewCache(email: String, id: String) {
        val prefix = "analysis-" + reviewPrefix(email, id)
        root.listFiles()?.filter { it.name.startsWith(prefix) }?.forEach { it.delete() }
    }
}

class RequestError(val status: Int, message: String) : IOException(message)

private fun request(address: String, method: String, token: String, body: JSONObject?,
                    model: Boolean = false): JSONObject {
    val connection = URL(address).openConnection() as HttpURLConnection
    try {
        connection.requestMethod = method
        val probe = !model && address.endsWith("/api/v1/health")
        connection.connectTimeout = if (probe) 4000 else 10000
        connection.readTimeout = when {
            probe -> 5000
            model && method == "GET" -> 15000
            model -> 60000
            address.contains("/me/reviews/") || address.endsWith("/refresh") -> 45000
            address.endsWith("/analysis") || address.endsWith("/portfolio") || address.endsWith("/backtest") -> 30000
            else -> 15000
        }
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        if (token.isNotEmpty()) connection.setRequestProperty("Authorization", "Bearer $token")
        if (body != null) {
            val bytes = body.toString().toByteArray()
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(bytes) }
        }
        val status = connection.responseCode
        if (status !in 200..299) {
            val message = if (model) {
                when (status) {
                    401, 403 -> "请检查模型 API Key 和访问权限"
                    402, 429 -> "模型额度不足或请求过于频繁"
                    404, 405 -> if (method == "GET") "请核对服务地址的版本路径。服务不支持模型列表时可手动填写。" else "请核对模型名称和服务地址"
                    else -> "模型请求失败（$status）"
                }
            } else {
                val error = connection.errorStream?.bufferedReader()?.use { it.readText() }
                val detail = runCatching { JSONObject(error ?: "{}").opt("detail") as? String }.getOrNull()
                detail ?: if (status == 422) "请检查填写的内容" else "服务请求失败（$status）"
            }
            throw RequestError(if (model) 0 else status, message)
        }
        return JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
    } finally {
        connection.disconnect()
    }
}

internal val backendUrl: String by lazy {
    val configured = BuildConfig.API_BASE
    if (BuildConfig.DEBUG && configured == "http://10.0.2.2:8787" &&
        !android.os.Build.MODEL.contains("sdk_gphone") && !android.os.Build.HARDWARE.startsWith("ranchu")) {
        "http://127.0.0.1:8787"
    } else configured
}

fun api(path: String, session: Session? = null, method: String = "GET", data: JSONObject? = null) =
    request(backendUrl + "/api/v1" + path, method, session?.token.orEmpty(), data)

internal fun keywords(value: String) = value.split(Regex("[、,，\\s]+"))
    .filter { it.isNotBlank() }.distinct()

fun Prefs.json() = JSONObject().put("stocks", JSONArray(keywords(stocks))).put("industries", JSONArray(keywords(industries)))
    .put("enabled", enabled).put("remind_at", time)

fun JSONObject.strings(key: String): List<String> {
    val array = getJSONArray(key)
    return List(array.length()) { array.getString(it) }
}

fun JSONObject.prefs() = Prefs(strings("stocks").joinToString("、"),
    strings("industries").joinToString("、"), getBoolean("enabled"), getString("remind_at"))

fun Model.valid() = name.isNotBlank() && canListModels()

internal fun Model.canListModels(): Boolean = runCatching {
    val uri = URI(base)
    uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null &&
        uri.query == null && uri.fragment == null && key.isNotBlank()
}.getOrDefault(false)

internal fun Model.listModels(
    get: (String, String) -> JSONObject = { url, token -> request(url, "GET", token, null, model = true) }
): List<String> {
    require(canListModels())
    val response = get(base.trimEnd('/') + "/models", key)
    val data = response.optJSONArray("data")
        ?: throw RequestError(0, "服务未返回兼容的模型列表，可手动填写模型名称。")
    return (0 until data.length()).mapNotNull { i ->
        (data.optJSONObject(i)?.opt("id") as? String)?.trim()?.takeIf { it.isNotEmpty() }
    }.distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)
}

private const val PROMPT = """你是财经资讯解读助手。
$ACTION_GUIDE
先区分计划、已落实的事实和仍待确认的结果。比如只有回购计划，可写“先看后续进展公告里实际回购了多少。”不要把计划当成成交。正文截断或只有标题时说明局限。
格式 {"action":"下一步","conclusion":"发生了什么","impact":"这对经营或行业意味着什么","sentiment":"neutral","risks":["哪些情况会改变判断"],"financials":{"revenue":"","netProfit":"","grossMargin":""}}
conclusion 用一句话说出支持这一步的关键事实或变化，impact 解释它为什么重要，无法判断影响时说清缺口。sentiment 只表示消息影响，取 bullish、bearish 或 neutral。
risks 最多两条，不确定性已说明则留空数组。财报数字只摘原文，保留正负号、单位和期间，未提及留空。"""

fun JSONObject.canExplain(): Boolean {
    val content = optString("content").trim()
    val document = optJSONObject("document")
    if (document != null && (document.optString("status") != "ready" ||
        (document.optJSONArray("missing_pages")?.length() ?: 0) > 0)) return false
    if (content.isBlank()) return false
    return content != optString("title").trim() ||
        (document == null && optString("source") != "东方财富公告" && !optString("source").startsWith("巨潮资讯"))
}

fun JSONObject.modelExcerpt(): String = optString("content").replace('\u000c', '\n').take(4000)

private fun JSONObject.newsInput() = JSONObject().put("title", getString("title"))
    .put("source", getString("source")).put("stocks", getJSONArray("stocks"))
    .put("content", modelExcerpt()).put("truncated", optString("content").length > 4000).toString()

internal fun JSONObject.newsCacheKey(email: String, model: Model) =
    hash(listOf(email, getString("id"), model.base, model.name, PROMPT, newsInput()).joinToString("\u0000"))

internal fun explain(
    model: Model, report: JSONObject, send: (Model, String, String) -> String = ::chatCompletion
): Explanation {
    require(model.valid() && report.canExplain() && report.optJSONObject("document") == null)
    return parseAnalysis(send(model, PROMPT, report.newsInput()))
}

private fun postChat(url: String, key: String, body: JSONObject) =
    request(url, "POST", key, body, true)

internal fun Model.testConnection(post: (String, String, JSONObject) -> JSONObject = ::postChat) {
    val text = chatCompletion(this, "Reply with JSON only.", """Return {"ok":true}""", 64, post)
    if (JSONObject(text).opt("ok") != true) throw RequestError(0, "服务已响应，但未返回预期的测试结果。")
}

internal fun chatCompletion(model: Model, prompt: String, input: String) =
    chatCompletion(model, prompt, input, 900, ::postChat)

private fun chatCompletion(model: Model, prompt: String, input: String, maxTokens: Int,
                           post: (String, String, JSONObject) -> JSONObject): String {
    require(model.valid())
    val messages = JSONArray()
        .put(JSONObject().put("role", "system").put("content", prompt))
        .put(JSONObject().put("role", "user").put("content", input))
    val body = JSONObject().put("model", model.name).put("messages", messages)
        .put("temperature", 0.3).put("max_tokens", maxTokens)
        .put("response_format", JSONObject().put("type", "json_object"))
    val response = post(model.base.trimEnd('/') + "/chat/completions", model.key, body)
    val text = response.getJSONArray("choices").getJSONObject(0)
        .getJSONObject("message").getString("content").trim()
    return text
}

internal fun parseAnalysis(text: String): Explanation {
    val result = modelObject(text)
    val action = result.nextStep()
    val summary = (result.get("conclusion") as String).checkedExplanation(200, allowNumbers = true)
    val sentiment = when (result.getString("sentiment")) {
        "bullish" -> "利好"
        "bearish" -> "利空"
        "neutral" -> "中性"
        else -> error("sentiment")
    }
    val points = mutableListOf(ExplanationPoint(summary))
    fun addPoint(value: Any?, risk: Boolean = false) {
        if (value is String && value.isNotBlank()) {
            val line = value.checkedExplanation(200, allowNumbers = true)
            if (points.none { it.text == line }) points += ExplanationPoint(line, risk = risk)
        }
    }
    addPoint(result.opt("impact"))
    result.optJSONArray("risks")?.let { risks ->
        repeat(minOf(2, risks.length())) { addPoint(risks.opt(it), risk = true) }
    }
    val figures = mutableListOf("消息倾向　$sentiment")
    val finance = result.optJSONObject("financials")
    for ((key, label) in listOf("revenue" to "营收", "netProfit" to "净利润", "grossMargin" to "毛利率")) {
        val value = finance?.opt(key) as? String ?: continue
        if (value.isNotBlank()) figures += "$label　" + value.checkedExplanation(100, allowNumbers = true)
    }
    return Explanation(action, points, figures)
}
