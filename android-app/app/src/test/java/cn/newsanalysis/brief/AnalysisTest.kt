package cn.newsanalysis.brief

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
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
        for (text in listOf("", "null", "{}", "invalid", """{"conclusion":" ", "sentiment":"neutral"}""",
                """{"conclusion":"内容","sentiment":"unknown"}""")) {
            assertTrue(runCatching { parseAnalysis(text) }.isFailure)
        }
        val valid = """{"conclusion":"营收增加","sentiment":"neutral","risks":["成本上升"]}"""
        val result = parseAnalysis("```json\n$valid\n```")
        assertTrue(result.contains("营收增加"))
        assertTrue(result.contains("成本上升"))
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
