package cn.newsanalysis.brief

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class EvidenceTest {
    private val model = Model("https://example.org/v1", "demo", "never-send-in-body")
    private val snapshot = JSONObject("""{
        "code":"026448","name":"大摩沪港深科技混合A","cutoff":"2026-12-18","version":"risk-v1",
        "id":"local-id","created":1797757080,"expires":1797757100,"status":"有批次受限","action":"仅观察",
        "study":{"version":"trial","observations":2,"scenarios":[],"paper":[],"warnings":["数据过期"]},
        "book":{"gap":"19789","plan":{"max_weight":"30","max_loss":"12","cash":"19789","due":"2027-03-02"},
        "positions":[{"code":"026448","shares":"19789","cost":"19789","weight":"37.45","lots":[{"id":"batch"}]},
        {"code":"654321","shares":"19789"}]},"risks":["现金缺口19789元"],"reasons":["19789元"],
        "limits":["部分批次赎回费待核实","新字段含金额19789元"],"checks":[{"id":"batch"}],"rules":{"secret":"account"},
        "exposure":{"drawdowns":{"026448":-7.1,"654321":-55},"overlap":[{"funds":["654321"]}]}
    }""")

    @Test fun personalSummaryRequiresOptInAndNeverSendsRawLots() {
        assertNull(reviewEvidence(snapshot, false).assessment)
        assertEquals("仅观察", reviewEvidence(snapshot, true).assessment)
        val public = reviewEvidence(snapshot, false).input("")
        val personal = reviewEvidence(snapshot, true).input("")
        for (text in listOf(public, personal)) {
            for (raw in listOf("local-id", "batch", "19789", "2027-03-02", "654321", "account")) {
                assertFalse(text.contains(raw))
            }
            assertTrue(text.contains("2026-12-18"))
            assertTrue(text.contains("-7.10%"))
            assertTrue(text.contains("数据过期"))
            assertTrue(text.contains("无可用结果"))
        }
        for (privateText in listOf("仅观察", "37.45%", "12.00%", "有批次受限", "现金缺口 有", "赎回费待核实")) {
            assertFalse(public.contains(privateText))
            assertTrue(personal.contains(privateText))
        }
    }

    @Test fun questionsAndEvidenceMustMatchTheActualRequest() {
        val evidence = Evidence(listOf("指数日期不全", "缺少有效净值"))
        val answer = evidence.explain(model, "为什么没有相对收益？") { _, prompt, input ->
            assertEquals(evidence.input("为什么没有相对收益？"), input)
            assertFalse(input.contains(model.key))
            assertTrue(prompt.contains("交易指令") && prompt.contains("先说怎么做"))
            """{"action":"先核对基金与指数的日期。","points":[
                {"ref":1,"quote":"指数日期不全","text":"对照收益无法核实。"},
                {"ref":2,"quote":"缺少有效净值","text":"净值不全会影响比较。","risk":true}]}"""
        }
        assertEquals("先核对基金与指数的日期。", answer.action)
        assertEquals(ExplanationPoint("对照收益无法核实。", "[1] 「指数日期不全」"), answer.points.first())
        assertEquals(ExplanationPoint("净值不全会影响比较。", "[2] 「缺少有效净值」", true), answer.points.last())
        assertEquals(answer, Explanation.fromCache(JSONObject(answer.json().toString())))
    }

    @Test fun validatesActionsAndExplanationsBeforeCaching() {
        val evidence = Evidence(listOf("指数日期不全", "缺少有效净值"))
        fun parse(raw: String) = evidence.explain(model, "") { _, _, _ -> raw }
        for (points in listOf("[]",
            """[{"ref":3,"quote":"缺少有效净值","text":"无依据"}]""",
            """[{"ref":1,"quote":"缺少有效净值","text":"无依据"}]""",
            """[{"ref":1,"quote":"指数日期不全","text":"收益有50%"}]""",
            """[{"ref":1,"quote":"指数日期不全","text":"建议买入"}]""",
            """[{"ref":1,"quote":"指数日期不全","text":"没说明原因","risk":true}]""")) {
            assertTrue(runCatching { parse("""{"action":"先核对日期","points":$points}""") }.isFailure)
        }
        val raw = JSONObject("""{"points":[{"ref":1,"quote":"指数日期不全","text":"不能直接比较。"}]}""")
        assertTrue(runCatching { parse(raw.toString()) }.isFailure)
        for (action in listOf(" ", "买入", "立即减仓", "先等3天", "先核对日期\n建议买入", "持续关注。", "谨慎操作")) {
            assertTrue(runCatching { parse(raw.put("action", action).toString()) }.isFailure)
        }
        assertEquals("先核对赎回费率。", modelObject("""{"action":"先核对赎回费率。"}""").nextStep())
        assertEquals("先核对申购和赎回限制。", modelObject("""{"action":"先核对申购和赎回限制。"}""").nextStep())
    }

    @Test fun cacheSeparatesAccountQuestionScopeModelAndInputVersions() {
        val public = reviewEvidence(snapshot, false)
        val key = public.cacheKey("alice", model, "")
        assertTrue(key.startsWith(reviewPrefix("alice", "local-id")))
        assertEquals(key, public.cacheKey("alice", model.copy(key = "rotated"), " "))
        for (other in listOf(public.cacheKey("bob", model, ""), public.cacheKey("alice", model, "风险"),
            public.cacheKey("alice", model.copy(base = "https://other.org/v1"), ""),
            public.cacheKey("alice", model.copy(name = "new"), ""),
            reviewEvidence(snapshot, true).cacheKey("alice", model, ""),
            public.copy(revision = "risk-v2").cacheKey("alice", model, ""),
            public.copy(reviewId = "another").cacheKey("alice", model, ""),
            public.copy(lines = public.lines + "新数据").cacheKey("alice", model, ""))) assertNotEquals(key, other)
        snapshot.getJSONObject("study").put("version","new")
        assertNotEquals(key, reviewEvidence(snapshot, false).cacheKey("alice", model, ""))
    }

    @Test fun disclosureKeepsSelectedPageOcrAndTruncationAndRejectsGaps() {
        val doc = JSONObject("""{"status":"ready","page_count":2,"kind":"pdf","ocr_pages":[2],"checksum":"one"}""")
        val row = JSONObject().put("title","季报").put("source","披露平台").put("published",1797757080)
            .put("document",doc).put("content","前页\u000c" + "文".repeat(4000) + "截去")
        val evidence = documentEvidence(row, 2)!!
        val text = evidence.input("")
        assertEquals("第 2 页 / 共 2 页 · OCR，数字须核对原件 · 仅前 4000 字符，已截断", evidence.scope)
        for (s in listOf("第 2 页","OCR","已截断","2026-12-20")) assertTrue(text.contains(s))
        assertFalse(text.contains("前页") || text.contains("截去"))
        assertNull(documentEvidence(row, 3))
        doc.put("kind", "text")
        assertTrue(documentEvidence(row, 1)!!.input("").contains("第 1 段"))
        doc.put("missing_pages", JSONArray().put(2))
        assertNull(documentEvidence(row, 1))
        doc.put("missing_pages", JSONArray()).put("status","partial")
        assertNull(documentEvidence(row, 2))
    }

    @Test fun verifiedPeriodAndFilingKeepDatesAndUnits() {
        val data = JSONObject("""{"code":"026448","expected":"2026-12-18","last":"2026-12-18",
            "reference":"沪深300","index_source":"指数源","source":"净值源","periods":[
            {"days":60,"start":"2026-09-18","gain":2.51,"drawdown":-4,"volatility":18.02}],
            "announcement":"notice-id","period":"2026-09-30","published":"2026-10-26",
            "stocks":[{"name":"示例公司","weight":2.7}]}""")
        val market = marketEvidence(data, false).input("")
        assertTrue(market.contains("对照收益 待核实") && market.contains("-4.00%"))
        val report = marketEvidence(data, true).input("")
        assertTrue(report.contains("2026-09-30") && report.contains("2026-10-26"))
        assertTrue(report.contains("notice-id") && report.contains("示例公司 2.70%"))
    }

    @Test fun publicInputsKeepGapsAndDistinguishHistoricalAndForwardRuns() {
        val data = JSONObject("""{"code":"026448","expected":"2026-12-18","last":"2026-12-17",
            "reference":"沪深300","index_source":"指数源","source":"净值源","periods":[],"warnings":["缺少数据"],
            "version":"test-v1","observations":0,"private":"never"}""")
        val market = marketEvidence(data, false).input("")
        assertTrue(market.contains("暂停区间计算") && market.contains("2026-12-17"))
        assertFalse(market.contains("never"))
        assertTrue(marketEvidence(data, true).input("").contains("缺少可核实"))
        val observed = backtestEvidence(data, null, true).input("")
        assertTrue(observed.contains("逐日观察") && observed.contains("无法回放"))
        val run = JSONObject("""{"name":"留出段","start":"2026-10-01","end":"2026-12-18","results":[
            {"name":"候选","trades":0,"gain":99,"drawdown":0,"skipped":{"暂停":1}}]}""")
        val history = backtestEvidence(data, run, false).input("")
        assertTrue(history.contains("留出段") && history.contains("未成交") && history.contains("跳过交易"))
        assertFalse(history.contains("99%") || history.contains("逐日观察"))
    }
}
