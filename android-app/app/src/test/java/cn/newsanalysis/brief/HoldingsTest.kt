package cn.newsanalysis.brief

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HoldingsTest {
    @Test
    fun saleKeepsNetAmountAndSharesSeparate() {
        val draft = JSONObject().put("code", "110022")
        val values = mapOf("action" to "sell", "amount" to "148.76", "shares" to "100.01",
            "day" to "2026-10-19", "confirmed" to "2026-10-21", "fee" to "", "order" to "oldest")
        val body = transactionPayload(draft, values)
        assertEquals("148.76", body.getString("amount"))
        assertEquals("100.01", body.getString("shares"))
        assertFalse(body.has("fee"))
        assertTrue(runCatching { transactionPayload(draft, values + ("shares" to "")) }.isFailure)
    }

    @Test
    fun lotFieldsDoNotEchoPricesOrOldServerState() {
        val draft = JSONObject("""{"version":3,"code":"510300","price":"2"}""")
        val fields = mapOf("channel" to "broker", "bought" to "2026-12-18",
            "shares" to "100", "cost" to "300.50", "confirmed" to "2026-12-19")
        val body = holdingPayload(draft, false, fields)
        assertFalse(body.has("confirmed"))
        assertFalse(body.has("price"))
        assertEquals("300.50", body.getString("cost"))
        assertEquals(3, body.getInt("version"))
        assertTrue(runCatching { holdingPayload(draft, false, fields + ("bought" to "2026-02-30")) }.isFailure)
    }

    @Test
    fun plannedNeedRequiresDateAndNoNeedDropsOldDate() {
        val fields = mapOf("months" to "24", "cash" to "2000", "need" to "0",
            "max_loss" to "15", "max_weight" to "30")
        assertFalse(holdingPayload(JSONObject(), true, fields).has("due"))
        assertTrue(runCatching { holdingPayload(JSONObject(), true, fields + ("need" to "200")) }.isFailure)
    }

    @Test
    fun expiryBoundary() {
        val report = JSONObject().put("expires", 100)
        assertFalse(report.reviewExpired(99))
        assertTrue(report.reviewExpired(100))
    }
}
