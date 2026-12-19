package cn.newsanalysis.brief

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class TradeTest {
    private val inputs = mapOf("amount" to "200", "used" to "0", "shares" to "100",
        "available" to "220", "days" to "7", "price" to "1.239", "minimum" to "")

    @Test
    fun noFieldsLeakBetweenSidesOrChannels() {
        val buy = tradePayload(false, true, false, true, inputs)
        assertEquals("ttfund", buy.getString("channel"))
        assertEquals("200", buy.getString("amount"))
        assertEquals("0", buy.getString("used"))
        assertFalse(buy.has("available"))
        val sell = tradePayload(false, false, false, false, inputs)
        assertEquals("7", sell.getString("days"))
        assertFalse(sell.has("amount"))
        val other = tradePayload(false, false, true, false, inputs)
        assertEquals(2, other.length())
    }

    @Test
    fun brokerReceivesOrderPriceAndOnlySpecifiedFees() {
        val order = tradePayload(true, false, false, false, inputs)
        assertEquals("broker", order.getString("channel"))
        assertEquals("1.239", order.getString("price"))
        assertEquals("220", order.getString("available"))
        assertFalse(order.has("minimum"))
        assertFalse(order.has("days"))
    }
}
