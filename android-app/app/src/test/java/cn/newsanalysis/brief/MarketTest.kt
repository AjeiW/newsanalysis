package cn.newsanalysis.brief

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarketTest {
    @Test
    fun independentBasesAndIncompleteReference() {
        val rows = listOf(JSONObject("""{"value":2,"reference":100}"""),
            JSONObject("""{"value":2.2,"reference":98}"""))
        assertEquals(10.0, normalized(rows, "value").last(), 1e-8)
        assertEquals(-2.0, normalized(rows, "reference").last(), 1e-8)
        rows.last().put("reference", JSONObject.NULL)
        assertTrue(normalized(rows, "reference").isEmpty())
        assertEquals(2, normalized(rows, "value").size)
    }

    @Test
    fun candleSelectionIncludesBothEdges() {
        assertEquals(0, barAt(0f, 20))
        assertEquals(10, barAt(.51f, 20))
        assertEquals(19, barAt(1f, 20))
        assertEquals(0, barAt(.95f, 1))
    }
}
