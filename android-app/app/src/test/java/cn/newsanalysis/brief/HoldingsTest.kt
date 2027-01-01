package cn.newsanalysis.brief

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HoldingsTest {
    @Test
    fun openingFromAlipayUsesRemainingCostAndNeverSendsSnapshotAsTrade() {
        val input = OpeningInput(byValue = true, value = "388.65", profit = "−114.26",
            byTotal = true, total = "-176.23")
        assertEquals(OpeningAmounts("502.91", "-61.97"), input.resolve())
        val draft = JSONObject("""{"code":"026448","edit_revision":"v1","amount":"531.24"}""")
        val fields = mapOf("day" to "2026-12-24", "shares" to "443.76")
        val edit = openingTransaction(draft, fields, "alipay", input, false)
        assertEquals(setOf("day", "shares", "amount", "prior_realized", "edit_revision"), edit.keySet())
        assertEquals("502.91", edit.getString("amount"))
        assertEquals("-61.97", edit.getString("prior_realized"))
        assertEquals("v1", edit.getString("edit_revision"))
        draft.remove("edit_revision")
        val body = openingTransaction(draft, fields, "alipay", input, true)
        assertEquals("opening", body.getString("action"))
        assertEquals("alipay", body.getString("channel"))
        assertEquals("-61.97", body.getString("prior_realized"))
        assertFalse(body.has("value"))
        assertFalse(body.has("profit"))
    }

    @Test
    fun openingValidatesMoneyAndIgnoresHiddenInputs() {
        val manual = OpeningInput(cost = "100", prior = "+3.25", total = "500", byTotal = true)
        assertEquals(OpeningAmounts("100.00", "3.25"), manual.resolve())
        assertEquals("0.00", manual.copy(prior = "").resolve().prior)
        val valued = manual.copy(byValue = true, value = "122.03", profit = "22.01", byTotal = false)
        assertEquals(OpeningAmounts("100.02", "3.25"), valued.resolve())
        assertTrue(runCatching { valued.copy(value = "22.01").resolve() }.isFailure)
        assertTrue(runCatching { valued.copy(profit = "0.001").resolve() }.isFailure)
        assertTrue(runCatching { manual.copy(prior = "1e2").resolve() }.isFailure)
        assertTrue(runCatching { valued.copy(byTotal = true, total = "").resolve() }.isFailure)
        assertTrue(runCatching { valued.copy(value = "-10", profit = "-12").resolve() }.isFailure)
    }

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
