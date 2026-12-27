package cn.newsanalysis.brief

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class TradeTest {
    private val inputs = mapOf("amount" to "200", "used" to "0", "shares" to "100",
        "available" to "220", "days" to "7", "price" to "1.239", "minimum" to "")

    @Test
    fun noFieldsLeakBetweenSidesOrChannels() {
        val buy = tradePayload("ttfund", true, true, inputs)
        assertEquals("ttfund", buy.getString("channel"))
        assertEquals("200", buy.getString("amount"))
        assertEquals("0", buy.getString("used"))
        assertFalse(buy.has("available"))
        val sell = tradePayload("ttfund", false, false, inputs)
        assertEquals("7", sell.getString("days"))
        assertFalse(sell.has("amount"))
        val other = tradePayload("other", false, false, inputs)
        assertEquals(2, other.length())
    }

    @Test
    fun alipayOnlySendsChannelAndSide() {
        val data = tradePayload("alipay", false, false, inputs)
        assertEquals("支付宝", channels[data.getString("channel")])
        assertEquals("sell", data.getString("side"))
        assertEquals(2, data.length())
    }

    @Test
    fun brokerReceivesOrderPriceAndOnlySpecifiedFees() {
        val order = tradePayload("broker", false, false, inputs)
        assertEquals("broker", order.getString("channel"))
        assertEquals("1.239", order.getString("price"))
        assertEquals("220", order.getString("available"))
        assertFalse(order.has("minimum"))
        assertFalse(order.has("days"))
    }
}
