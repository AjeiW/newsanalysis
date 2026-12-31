package cn.newsanalysis.brief

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DashboardTest {
    private fun sample() = JSONObject("""{"positions":[{"name":"示例","cost":"100"}],"cost":"100",
        "expected":"2026-12-28","complete":true,"profit":"-5.00","value":"95.00"}""")

    @Test fun selectionsAreStableAcrossUnknownAndRepeatedKeys() {
        assertEquals(listOf(HomeModule.RETURN, HomeModule.WATCH), homeModules("WATCH,OLD,RETURN,WATCH"))
        assertEquals(homeModules(null), homeModules("OLD"))
        assertEquals(listOf(HomeModule.PLAN), homeModules("PLAN"))
    }

    @Test fun missingValuationsNeverShowZeroOrPartialTotals() {
        val result = readHomeBook(sample().put("complete", false))
        assertNull(result.value)
        assertNull(result.profit)
        assertEquals("100", result.cost)
        assertNull(readHomeBook(sample().put("positions", org.json.JSONArray())).profit)
    }

    @Test fun delayedNavContributesOnlyToLatestValuation() {
        val data = sample().put("complete", false)
            .put("latest", JSONObject("""{"value":"103.00","profit":"3.00","count":1}"""))
            .put("earnings", org.json.JSONArray("""[{"daily":null,"missing":["016453"]}]"""))
        val book = readHomeBook(data)
        assertEquals("103.00", book.value)
        assertEquals("3.00", book.profit)
        assertEquals(1, book.priced)
        assertTrue(book.latest!!.isNull("daily"))
    }

    @Test fun unrealizedAndDailyAmountsAreDistinct() {
        assertEquals("-5.00", readHomeBook(sample()).profit)
        assertNull(readHomeBook(sample()).latest)
        val history = org.json.JSONArray("""[{"daily":"2.00"},{"daily":null,"total":"7.00"}]""")
        val last = readHomeBook(sample().put("earnings", history)).latest!!
        assertTrue(last.isNull("daily"))
        assertEquals("7.00", last.getString("total"))
    }
}
