package cn.newsanalysis.brief

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.json.JSONObject
import org.junit.Test

class AnalysisTest {
    @Test
    fun connectionTestUsesTypedModelWithoutListingOrSendingUserData() {
        val model = Model("https://example.org/v1/", "custom/id", "test-key")
        var calls = 0
        model.testConnection { url, key, body ->
            calls++
            assertEquals("https://example.org/v1/chat/completions", url)
            assertEquals(model.key, key)
            assertEquals(model.name, body.getString("model"))
            assertEquals(64, body.getInt("max_tokens"))
            assertEquals("json_object", body.getJSONObject("response_format").getString("type"))
            val messages = body.getJSONArray("messages")
            assertEquals(2, messages.length())
            assertEquals("""Return {"ok":true}""", messages.getJSONObject(1).getString("content"))
            JSONObject("""{"choices":[{"message":{"content":"{\"ok\":true}"}}]}""")
        }
        assertEquals(1, calls)
        assertTrue(runCatching { model.testConnection { _, _, _ ->
            JSONObject("""{"choices":[{"message":{"content":"{}"}}]}""")
        } }.exceptionOrNull() is RequestError)
        assertTrue(runCatching { model.testConnection { _, _, _ -> JSONObject() } }.isFailure)
        assertTrue(runCatching { model.copy(name = "").testConnection { _, _, _ ->
            error("unexpected request")
        } }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun modelListUsesOnlyBaseAndKeyAndKeepsProviderIds() {
        val model = Model("https://example.org/compatible/v1/", "", "test-key")
        assertFalse(model.valid())
        assertTrue(model.canListModels())
        val result = model.listModels { url, key ->
            assertEquals("https://example.org/compatible/v1/models", url)
            assertEquals("test-key", key)
            JSONObject("""{"data":[{"id":"z-1"},{"id":"a/b"},{"id":"z-1"},null,{"id":42},{"id":" "}]}""")
        }
        assertEquals(listOf("a/b", "z-1"), result)
        assertTrue(model.listModels { _, _ -> JSONObject("""{"data":[]}""") }.isEmpty())
        assertTrue(runCatching { model.listModels { _, _ -> JSONObject() } }.exceptionOrNull() is RequestError)
        assertFalse(model.copy(key = "").canListModels())
        assertFalse(model.copy(base = "http://example.org").canListModels())
    }

    @Test
    fun onlyOriginalIssuerAttachmentsCanBeRendered() {
        val url = "https://static.cninfo.com.cn/finalpage/2026-12-18/1225732746.PDF"
        val checksum = "b".repeat(64)
        assertTrue(trustedOriginal(url, checksum))
        assertFalse(trustedOriginal(url, ""))
        assertFalse(trustedOriginal(url.replace("https:", "http:"), checksum))
        assertFalse(trustedOriginal(url.replace(".cn/", ".cn.example/"), checksum))
        assertFalse(trustedOriginal(url + "?next=other", checksum))
    }

    @Test
    fun pagesRetainGapsAndSearchUsesOriginalNumbers() {
        val pages = documentPages("正文\u000c\u000c净利润 -2,746.12\u000c汇总净利润\u000c")
        assertEquals(5, pages.size)
        assertEquals(listOf(2, 3), matchingPages(pages, " 净利润 "))
        assertEquals(listOf(2), matchingPages(pages, "-2,746.12"))
        assertTrue(matchingPages(pages, "资产负债率").isEmpty())
    }

    @Test
    fun incompleteDisclosuresAreNotSentToModel() {
        val row = JSONObject().put("source", "东方财富公告").put("content", "回购").put("title", "回购")
        assertFalse(row.canExplain())
        val doc = JSONObject().put("status", "partial")
        row.put("document", doc).put("content", "首页\u000c" + "正文".repeat(3000))
        assertFalse(row.canExplain())
        doc.put("status", "ready")
        assertTrue(row.canExplain())
        assertEquals(4000, row.modelExcerpt().length)
        assertTrue(row.modelExcerpt().startsWith("首页\n正文"))
    }

    @Test
    fun rejectsEmptyAndInvalidAnalysis() {
        for (text in listOf("", "null", "{}", "invalid", """{"action":"先查公告","conclusion":" ", "sentiment":"neutral"}""",
                """{"action":"先查公告","conclusion":"内容","sentiment":"unknown"}""",
                """{"conclusion":"营收增加","sentiment":"neutral"}""")) {
            assertTrue(runCatching { parseAnalysis(text) }.isFailure)
        }
        val response = JSONObject("""{"conclusion":"营收增加","sentiment":"neutral"}""")
        for (action in listOf(" ", "核对\n公告", "查".repeat(81), "立即 买入", "清仓", "先加仓再看", "卖出一半", "建议赎回")) {
            assertTrue(runCatching { parseAnalysis(response.put("action", action).toString()) }.isFailure)
        }
        response.put("action", "先查公告").put("impact", "建议立即买入")
        assertTrue(runCatching { parseAnalysis(response.toString()) }.isFailure)
    }

    @Test
    fun newsSeparatesActionReasonsRisksAndFiguresRegardlessOfFieldOrder() {
        val valid = """{"conclusion":"营收增加","sentiment":"neutral","risks":["成本上升","成本上升"],
            "financials":{"revenue":"本季 2 亿元","netProfit":"-30 万元","grossMargin":""},
            "impact":"收入增长还没带来盈利。","action":"先核对本季成本增长的原因。"}"""
        val result = parseAnalysis("```json\n$valid\n```")
        assertEquals("先核对本季成本增长的原因。", result.action)
        assertEquals(listOf(ExplanationPoint("营收增加"), ExplanationPoint("收入增长还没带来盈利。"),
            ExplanationPoint("成本上升", risk = true)), result.points)
        assertEquals(listOf("消息倾向　中性", "营收　本季 2 亿元", "净利润　-30 万元"), result.figures)
        assertEquals(result, Explanation.fromCache(JSONObject(result.json().toString())))
    }

    @Test
    fun newsUsesOnlyVisibleInputsAndSeparatesPromptBasedCacheFromOldSummaries() {
        val model = Model("https://example.org/v1", "demo", "never-send-in-body")
        val row = JSONObject("""{"id":"news","title":"回购","source":"快讯","stocks":[],"private":"secret"}""")
            .put("content", "文".repeat(4000) + "未发送部分")
        val key = row.newsCacheKey("alice", model)
        assertNotEquals(hash(listOf("alice", "news", row.getString("content"), model.base, model.name)
            .joinToString("\u0000")), key)
        assertEquals(key, row.newsCacheKey("alice", model.copy(key = "rotated")))
        assertNotEquals(key, row.newsCacheKey("bob", model))
        assertNotEquals(key, row.newsCacheKey("alice", model.copy(name = "another")))
        var calls = 0
        val result = explain(model, row) { _, prompt, input ->
            calls++
            assertTrue(prompt.contains("先说怎么做") && prompt.contains("不预测涨跌"))
            assertFalse(input.contains(model.key) || input.contains("secret") || input.contains("未发送部分"))
            assertTrue(JSONObject(input).getBoolean("truncated"))
            assertEquals(4000, JSONObject(input).getString("content").length)
            """{"action":"先核对原文。","conclusion":"正文已截断。","sentiment":"neutral"}"""
        }
        assertEquals("先核对原文。", result.action)
        assertEquals(1, calls)
        row.put("content", "文".repeat(4000))
        assertNotEquals(key, row.newsCacheKey("alice", model))
        row.put("document", JSONObject().put("status", "ready"))
        assertTrue(runCatching { explain(model, row) { _, _, _ -> calls++; "" } }.isFailure)
        assertEquals(1, calls)
    }

    @Test
    fun restrictsModelDestination() {
        val model = Model("https://example.org/v1", "demo", "mock")
        assertTrue(model.valid())
        for (url in listOf("http://example.org", "https://user@example.org", "https://example.org/?q=1")) {
            assertFalse(model.copy(base = url).valid())
        }
    }
}
