package cn.newsanalysis.brief

import org.junit.Assert.assertEquals
import org.junit.Test

class WatchlistTest {
    private val original = Prefs("000001、远山科技", "半导体", true, "09:20")

    @Test fun mixedSeparatorsKeepLeadingZerosAndOrder() {
        assertEquals(listOf("000001", "远山科技", "600000"),
            keywords(" 000001，远山科技、000001,600000  远山科技 "))
    }

    @Test fun editingOrClearingStocksKeepsIndustryAndReminder() {
        val updated = original.withStocks(listOf("600000", "600000")).json().prefs()
        assertEquals(original.copy(stocks = "600000"), updated)
        assertEquals(original.copy(stocks = ""), updated.withStocks(emptyList()).json().prefs())
    }

    @Test fun settingsKeepLatestWatchlist() {
        val updated = original.withStocks(listOf("000002", "600000")).json().prefs()
        assertEquals(Prefs("000002、600000", "医药", false, "08:15"),
            updated.withReminders("医药", false, "08:15").json().prefs())
    }
}
