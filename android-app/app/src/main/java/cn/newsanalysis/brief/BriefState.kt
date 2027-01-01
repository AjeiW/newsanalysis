package cn.newsanalysis.brief

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder

internal enum class MainTab(val title: String) {
    HOME("首页"), WATCHLIST("自选"), FUNDS("基金"), HOLDINGS("持仓"), NEWS("新闻"), PROFILE("我的")
}

class BriefState(app: Application) : AndroidViewModel(app) {
    private val vault = Vault(app)
    var session by mutableStateOf(vault.session())
        private set
    var prefs by mutableStateOf(Prefs())
    var model by mutableStateOf(Model())
        private set
    var busy by mutableStateOf(false)
        private set
    internal var foregroundVersion by mutableStateOf(0)
    var message by mutableStateOf("")
    var watch by mutableStateOf(false)
        private set
    var category by mutableStateOf("")
        private set
    var earningsPage by mutableStateOf(false)
    var settings by mutableStateOf(false)
    internal var tab by mutableStateOf(MainTab.HOME)
        private set
    var fundQuery by mutableStateOf("")
    var fundWatch by mutableStateOf(true)
        private set
    var fundResults by mutableStateOf<JSONObject?>(null)
        private set
    var fund by mutableStateOf<JSONObject?>(null)
        private set
    var items by mutableStateOf(listOf<JSONObject>())
        private set
    var cursor by mutableStateOf("")
        private set
    var article by mutableStateOf<JSONObject?>(null)
    internal var analysis by mutableStateOf<Explanation?>(null)
        private set
    internal var legacyAnalysis by mutableStateOf<String?>(null)
        private set
    var sources by mutableStateOf(listOf<JSONObject>())
        private set
    private var pendingId: String? = null
    var ready by mutableStateOf(false)
        private set
    internal var service by mutableStateOf<ServiceStatus?>(null)
        private set
    var feedIssue by mutableStateOf<String?>(null)
        private set
    var feedUpdated by mutableLongStateOf(0L)
        private set
    var resendAfter by mutableLongStateOf(0L)
        private set
    var sentTo by mutableStateOf("")
        private set

    init {
        if (session != null) refresh()
    }

    private fun action(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = ""
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: RequestError) {
                if (e.status == 401 && session != null) clearSession()
                message = e.message.orEmpty()
            } catch (e: IOException) {
                message = "请求未完成，请检查网络和服务地址"
            } catch (e: Exception) {
                message = "数据格式异常或本机存储不可用"
            } finally {
                busy = false
                if (ready && pendingId != null) {
                    val id = pendingId!!
                    pendingId = null
                    open(id)
                }
            }
        }
    }

    fun checkService() = action {
        service = null
        service = try {
            withContext(Dispatchers.IO) { serviceStatus(api("/health")) }
        } catch (e: IOException) {
            ServiceStatus(false, connectionHint(e, backendUrl.startsWith("http://")))
        } catch (_: org.json.JSONException) {
            ServiceStatus(false, "服务返回格式异常，请核对后端地址。")
        }
    }

    fun requestCode(email: String) = action {
        if (!validEmail(email)) return@action
        withContext(Dispatchers.IO) {
            api("/auth/code", method = "POST", data = JSONObject().put("email", email.trim()))
        }
        sentTo = email.trim().lowercase()
        resendAfter = android.os.SystemClock.elapsedRealtime() + 60000
        message = "验证码已发送，5 分钟内有效"
    }

    fun login(email: String, code: String) = action {
        session = withContext(Dispatchers.IO) {
            val body = JSONObject().put("email", email.trim()).put("code", code.trim())
                .put("installation", vault.installation)
            vault.setSession(api("/auth/login", method = "POST", data = body))
            checkNotNull(vault.session())
        }
        load()
    }

    private fun clearSession() {
        vault.setSession(null)
        session = null
        ready = false
        items = emptyList()
        article = null
        cursor = ""
        feedIssue = null
        feedUpdated = 0
        service = null
        model = Model()
        analysis = null
        legacyAnalysis = null
        sources = emptyList()
        tab = MainTab.HOME
        fundWatch = true
        fundQuery = ""
        fundResults = null
        fund = null
        earningsPage = false
        settings = false
        watch = false
        category = ""
        prefs = Prefs()
        pendingId = null
        DigestJob.schedule(getApplication(), false)
    }

    fun logout() = action {
        val current = session
        clearSession()
        withContext(Dispatchers.IO) { api("/auth/session", current, "DELETE") }
    }

    private suspend fun load(more: Boolean = false) {
        val current = session ?: return
        try {
            if (!ready) {
                prefs = withContext(Dispatchers.IO) { api("/me/preferences", current).prefs() }
                model = vault.model(current.email)
                DigestJob.schedule(getApplication(), prefs.enabled)
                ready = true
            }
            if (tab == MainTab.NEWS) fetchPage(more)
        } catch (e: IOException) {
            if (e is RequestError && e.status == 401) throw e
            feedIssue = connectionHint(e, backendUrl.startsWith("http://"))
        } catch (_: org.json.JSONException) {
            feedIssue = "资讯数据格式异常，请检查服务版本。"
        }
    }

    private suspend fun fetchPage(more: Boolean) {
        val current = session ?: return
        val after = if (more) cursor else ""
        val page = withContext(Dispatchers.IO) { api("/reports?watch=$watch&category=$category&cursor=$after", current) }
        val rows = page.getJSONArray("items")
        val fresh = List(rows.length()) { rows.getJSONObject(it) }
        if (category.isNotEmpty() && fresh.any { it.optString("category") != category }) {
            feedIssue = "当前资讯服务未支持分类，请先更新后端"
            return
        }
        val next = page.getString("cursor")
        items = if (more) (items + fresh).distinctBy { it.getString("id") } else fresh
        cursor = next
        if (!more) feedUpdated = System.currentTimeMillis() / 1000
        feedIssue = null
    }

    fun refresh() = action { load() }
    internal fun selectTab(target: MainTab) {
        if (target == tab || busy || session == null) return
        tab = target
        if (target == MainTab.NEWS && feedUpdated == 0L) refresh()
        if (target == MainTab.FUNDS && fundResults == null) searchFunds(fundWatch)
    }

    fun searchFunds(watchOnly: Boolean) = action {
        article = null
        fund = null
        fundWatch = watchOnly
        fundResults = null
        if (watchOnly) fundQuery = ""
        val q = URLEncoder.encode(fundQuery.trim(), "UTF-8")
        fundResults = withContext(Dispatchers.IO) { api("/funds?watch=$watchOnly&q=$q", session) }
    }

    fun openFund(code: String) = action {
        val response = withContext(Dispatchers.IO) { api("/funds/$code", session) }
        if (tab == MainTab.FUNDS) fund = response
    }

    internal suspend fun homeBook(): JSONObject {
        val owner = checkNotNull(session)
        return try {
            withContext(Dispatchers.IO) { api("/me/holdings", owner) }
        } catch (e: RequestError) {
            if (e.status == 401 && session === owner) clearSession()
            throw e
        }
    }

    fun personal(path: String, method: String = "GET", body: JSONObject? = null,
                 done: (JSONObject) -> Unit) = action {
        val owner = session ?: return@action
        val source = tab
        val result = withContext(Dispatchers.IO) {
            val response = api("/me/$path", owner, method, body)
            if (method == "DELETE" && path.startsWith("reviews/"))
                vault.clearReviewCache(owner.email, path.substringAfter('/'))
            response
        }
        if (session === owner && tab == source) done(result)
    }

    internal fun verifyOpening(item: EPosition, done: (String) -> Unit) = action {
        val owner = session ?: return@action
        val source = tab
        val name = withContext(Dispatchers.IO) {
            val rows = api("/funds?q=" + item.code, owner).rows("items")
            val fund = rows.firstOrNull { it.getString("code") == item.code &&
                (it.optString("market") == "场外基金" || it.optBoolean("ledger_only")) }
                ?: throw RequestError(422, "未找到对应的场外基金，请核对基金代码和份额类别。")
            val history = api("/me/transactions", owner).rows("items")
            if (history.any { it.optString("code") == item.code && it.optString("channel") == item.channel &&
                    it.optString("status") == "done" })
                throw RequestError(409, "已有该渠道的交易历史，请核对后按实际交易补录。")
            fund.getString("name") + when {
                fund.optBoolean("nav_only") -> "（支持净值估算）"
                fund.optBoolean("ledger_only") -> "（仅记账，暂不估值）"
                else -> ""
            }
        }
        if (session === owner && tab == source) done(name)
    }

    fun loadMarket(code: String, path: String, done: (JSONObject) -> Unit) = action {
        val current = fund ?: return@action
        require(path in setOf("portfolio", "analysis", "backtest"))
        val result = withContext(Dispatchers.IO) { api("/funds/$code/$path", session) }
        if (fund === current && result.getString("code") == code) done(result)
    }

    fun checkTrade(code: String, input: JSONObject, done: (JSONObject) -> Unit) = action {
        val current = fund ?: return@action
        val result = withContext(Dispatchers.IO) {
            api("/funds/$code/trade-check", session, "POST", input)
        }
        if (fund === current && result.getString("code") == code) done(result)
    }

    fun toggleFund() = action {
        val current = fund ?: return@action
        val code = current.getString("code")
        val enabled = !current.getBoolean("watched")
        val saved = withContext(Dispatchers.IO) {
            api("/funds/$code/watch?enabled=$enabled", session, "PUT").getBoolean("watched")
        }
        if (fund === current) fund = JSONObject().apply {
            current.keys().forEach { put(it, current.get(it)) }
            put("watched", saved)
        }
        val results = fundResults ?: return@action
        val rows = results.getJSONArray("items")
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            if (row.getString("code") == code) {
                if (fundWatch && !saved) rows.remove(i) else row.put("watched", saved)
                break
            }
        }
        fundResults = JSONObject(results.toString())
    }

    internal fun navigateBack() {
        when {
            earningsPage -> earningsPage = false
            settings -> settings = false
            article != null -> article = null
            fund != null -> fund = null
            else -> tab = MainTab.HOME
        }
    }
    fun next() = action { load(more = true) }
    fun filter(selected: Boolean, section: String) = action {
        if (watch != selected || category != section) {
            article = null
            items = emptyList()
            cursor = ""
            feedUpdated = 0
            feedIssue = null
            watch = selected
            category = section
        }
        load()
    }

    fun saveStocks(entries: List<String>, onSaved: () -> Unit = {}) =
        save(prefs.withStocks(entries), "自选股票已保存", onSaved)

    fun saveReminders(industries: String, enabled: Boolean, time: String) =
        save(prefs.withReminders(industries, enabled, time), "行业与提醒已保存") {
            settings = false
        }

    private fun save(value: Prefs, success: String, onSaved: () -> Unit) = action {
        if (!ready) return@action
        prefs = withContext(Dispatchers.IO) { api("/me/preferences", session, "PUT", value.json()).prefs() }
        DigestJob.schedule(getApplication(), prefs.enabled)
        onSaved()
        items = emptyList()
        cursor = ""
        feedUpdated = 0
        load()
        message = success
    }

    fun saveModel(value: Model?) = action {
        val email = session!!.email
        vault.saveModel(email, value)
        model = value ?: Model()
        message = if (value == null) "已删除本机模型配置" else "模型配置已保存到本机"
        loadAnalysis()
    }

    private suspend fun loadAnalysis() {
        analysis = null
        legacyAnalysis = null
        val row = article?.takeIf { it.canExplain() } ?: return
        val owner = session ?: return
        val config = model.takeIf { it.valid() } ?: return
        val (answer, legacy) = withContext(Dispatchers.IO) {
            val document = row.optJSONObject("document")
            val cached = if (document == null) vault.analysis(row.newsCacheKey(owner.email, config)) else null
            val old = if (cached == null) vault.legacyAnalysis(hash(listOf(owner.email, row.getString("id"),
                document?.optString("checksum") ?: row.optString("content"),
                config.base, config.name).joinToString("\u0000"))) else null
            cached to old
        }
        if (article === row && session === owner && model == config) {
            analysis = answer
            legacyAnalysis = legacy
        }
    }

    fun checkSources() = action {
        val rows = withContext(Dispatchers.IO) { api("/sources", session).getJSONArray("items") }
        sources = List(rows.length()) { rows.getJSONObject(it) }
    }

    fun fromNotification(id: String) {
        if (!id.matches(Regex("[a-f0-9]{64}")) || session == null) return
        if (busy || !ready) pendingId = id else open(id)
    }

    fun open(id: String) = action {
        earningsPage = false
        val row = withContext(Dispatchers.IO) { api("/reports/$id", session) }
        settings = false
        showArticle(row)
    }

    private suspend fun showArticle(row: JSONObject) {
        article = row
        loadAnalysis()
    }

    fun requestDocument() = action {
        val row = article ?: return@action
        val path = "/reports/" + row.getString("id")
        val current = session ?: return@action
        val fresh = withContext(Dispatchers.IO) {
            api("$path/document", current, "POST")
            api(path, current)
        }
        if (article === row) showArticle(fresh)
    }

    suspend fun pollDocument(row: JSONObject) {
        val current = session ?: return
        val path = "/reports/" + row.getString("id")
        repeat(15) {
            delay(3000)
            if (article !== row || current != session) return
            val fresh = try {
                withContext(Dispatchers.IO) { api(path, current) }
            } catch (_: IOException) {
                return
            } catch (_: org.json.JSONException) {
                return
            }
            if (article !== row || current != session) return
            if (fresh.optJSONObject("document")?.optString("status") !in listOf("queued", "processing")) {
                showArticle(fresh)
                return
            }
        }
    }

    internal suspend fun cachedExplanation(id: String) = withContext(Dispatchers.IO) { vault.analysis(id) }

    private fun requestExplanation(
        request: (String, Model) -> Explanation,
        done: (Explanation?, String?) -> Unit
    ) = action {
        val owner = session ?: return@action
        val config = model
        val (answer, failure) = try {
            withContext(Dispatchers.IO) { request(owner.email, config) } to null
        } catch (e: CancellationException) {
            throw e
        } catch (e: RequestError) {
            null to e.message
        } catch (_: IOException) {
            null to "连接或本机缓存失败，请先核对服务和用量。不会自动重试。"
        } catch (_: Exception) {
            null to "返回格式或引用未通过校验，未采用解读。服务商可能已计费。"
        }
        if (session === owner && model == config) done(answer, failure)
    }

    internal fun explainEvidence(evidence: Evidence, question: String, done: (Explanation?, String?) -> Unit) =
        requestExplanation({ email, config ->
            val id = evidence.cacheKey(email, config, question)
            vault.analysis(id) ?: evidence.explain(config, question).also { vault.cache(id, it) }
        }, done)

    fun analyze() {
        val row = article ?: return
        if (!row.canExplain() || row.optJSONObject("document") != null) return
        requestExplanation({ email, config ->
            explain(config, row).also { vault.cache(row.newsCacheKey(email, config), it) }
        }) { answer, failure ->
            if (failure != null) message = failure
            if (article === row && answer != null) {
                analysis = answer
                legacyAnalysis = null
            }
        }
    }
}
