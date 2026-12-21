package cn.newsanalysis.brief

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BacktestTest {
    @Test
    fun noOrdersIsDifferentFromFlatReturn() {
        val result = JSONObject("""{"trades":0,"gain":0.0}""")
        assertEquals("未成交", result.netResult())
        assertEquals("0.00%", result.put("trades", 2).netResult())
        assertEquals("-1.23%", result.put("gain", -1.234).netResult())
    }

    @Test
    fun curveKeepsInitialValueAndNegativeReturns() {
        val report = JSONObject("""{"scenarios":null,"results":[{"curve":[0,-3.2,2.9]}]}""")
        assertTrue(report.rows("scenarios").isEmpty())
        assertEquals(listOf(0.0, -3.2, 2.9), report.rows("results").single().returnCurve())
    }
}
