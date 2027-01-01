package cn.newsanalysis.brief

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReviewTest {
    private fun snapshot() = JSONObject("""
        {"code":"000002","book":{"complete":true,
          "plan":{"max_weight":"30","max_loss":"12"},
          "positions":[{"code":"000001","weight":"70.00"},
                       {"code":"000002","weight":"30.00","over":true}]},
          "exposure":{"drawdowns":{"000001":-8,"000002":-12.02}}}
    """)

    @Test
    fun usesTargetFundAndPreservesServerVerdictAtRoundingBoundary() {
        val (weight, loss) = reviewMetrics(snapshot())
        assertEquals(ReviewMetric(30.0, 30.0, true), weight)
        assertEquals(ReviewMetric(-12.02, 12.0, true), loss)
        assertEquals(0.1202f, loss.fraction!!, 0.00001f)
    }

    @Test
    fun missingPricesAndSamplesDoNotBecomeZero() {
        val review = snapshot()
        review.getJSONObject("book").put("complete", false)
        review.getJSONObject("exposure").getJSONObject("drawdowns").remove("000002")
        val (weight, loss) = reviewMetrics(review)
        assertEquals(ReviewMetric(null, 30.0, false), weight)
        assertEquals(ReviewMetric(null, 12.0, false), loss)
        assertNull(weight.fraction)
    }

    @Test
    fun exactLimitAndMissingPlanDoNotTriggerAnAlert() {
        val review = snapshot()
        review.getJSONObject("exposure").getJSONObject("drawdowns").put("000002", -12)
        assertFalse(reviewMetrics(review).second.over)
        review.getJSONObject("book").put("plan", JSONObject.NULL)
        val (weight, loss) = reviewMetrics(review)
        assertEquals(ReviewMetric(30.0, null, false), weight)
        assertEquals(ReviewMetric(-12.0, null, false), loss)
    }

    @Test
    fun unsupportedHoldingsStayReadOnlyAndHistoryUsesBeijingTime() {
        assertNull(JSONObject().put("etf", true).reviewUnavailable())
        assertNotNull(JSONObject().put("nav_only", true).reviewUnavailable())
        assertNotNull(JSONObject().put("ledger_only", true).reviewUnavailable())
        assertEquals("2027-01-01 00:00", JSONObject().put("created", 1798732800L).reviewCreated())
    }
}
