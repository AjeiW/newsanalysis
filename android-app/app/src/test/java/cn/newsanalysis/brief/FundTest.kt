package cn.newsanalysis.brief

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class FundTest {
    @Test
    fun calendarWindowHandlesLeapDayAndMissingValues() {
        val points = navPoints(JSONObject("""{"navs":[
            {"day":"2024-02-28","unit":"1.1","change":"-1.3"},
            {"day":"2024-02-29","unit":"1.2","total":null,"change":null},
            {"day":"2024-03-31","unit":"1.4","total":"2.0","change":"0"}]}"""))
        assertEquals(2, navRange(points, 1).size)
        assertEquals(points, navRange(points, 0))
        assertEquals("—", points[1].total)
        assertEquals("—", points[1].change)
        assertEquals("-1.3%", points.first().change)
        assertEquals("0%", points.last().change)
    }
}
