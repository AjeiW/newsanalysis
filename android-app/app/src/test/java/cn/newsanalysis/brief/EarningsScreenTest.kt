package cn.newsanalysis.brief

import org.junit.Assert.assertEquals
import org.junit.Test
import org.json.JSONObject

class EarningsScreenTest {
    @Test fun sortByAmountAndKeepMissingLast() {
        val rows = listOf("null", "2", "-0.001", "-5.25", "10.02").map {
            FundIncome(it, incomeAmount(it))
        }
        assertEquals(listOf("+10.02", "+2.00", "0.00", "-5.25", "—"),
            rankedIncome(rows, true).map { it.text })
        assertEquals(listOf("-5.25", "0.00", "+2.00", "+10.02", "—"),
            rankedIncome(rows, false).map { it.text })
    }

    @Test fun curveBreaksAtMissingValuesAndChangesInCoverage() {
        val curve = incomeCurve(listOf(
            JSONObject("""{"total":-2,"missing":[]}"""),
            JSONObject("""{"partial_total":4,"missing":["a"]}"""),
            JSONObject("""{"partial_total":0,"missing":["a"]}"""),
            JSONObject("""{"total":null,"missing":["a"]}"""),
            JSONObject("""{"partial_total":1,"missing":["a"]}""")
        ))
        assertEquals(listOf(-2.0, 4.0, 0.0, null, 1.0), curve.values)
        assertEquals(listOf(false, false, true, false, false), curve.connected.toList())
        assertEquals(-2.0, curve.bottom, 0.0)
        assertEquals(4.0, curve.top, 0.0)
    }

    @Test fun sameNameRowsKeepOriginalKeysAfterSorting() {
        val rows = listOf(FundIncome("同名", incomeAmount("1"), 0), FundIncome("同名", incomeAmount("2"), 1))
        assertEquals(listOf(1, 0), rankedIncome(rows, true).map { it.sourceIndex })
    }
}
