package cn.newsanalysis.brief

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDate
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class EAccountTest {
    private val header = listOf("持有份额", "基金名称", "结算币种", "基金代码", "份额日期", "销售机构", "交易账户", "净值日期")
    private val base = listOf("1,000.1200", "样本基金", "人民币", "123", "2026/9/2",
        "蚂蚁(杭州)基金销售有限公司", "private-number", "2026-12-25")
    private val empty = JSONObject("""{"positions":[]}""")

    private fun sheet(vararg rows: List<String>): EStatement {
        val table = ETable()
        (listOf(header) + rows.toList()).forEachIndexed { i, row ->
            table.row(i + 5, row.mapIndexed { j, value -> ('A' + j).toString() to value }.toMap())
        }
        return table.finish()
    }

    private fun file(xml: String, vararg extras: Pair<String, String>): EStatement {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            for ((name, text) in listOf("xl/worksheets/sheet1.xml" to xml) + extras) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
        }
        return readEAccountFile(bytes.toByteArray().inputStream())
    }

    @Test
    fun exportShortNamesAndFooterDoNotHideMalformedHoldings() {
        val table = ETable()
        val keys = listOf("I", "C", "N", "B", "J", "G", "H", "L")
        table.row(5, keys.zip(header).toMap())
        val holding = keys.zip(base).toMap()
        table.row(6, holding + ("G" to "腾安基金销售（深圳）"))
        table.row(7, holding + ("G" to "蚂蚁（杭州）基金销售"))
        table.row(8, holding + ("G" to "上海天天基金销售"))
        table.row(22, mapOf("A" to "总记录数： 3 笔"))
        table.row(23, mapOf("A" to "数据来源：基金E账户App", "M" to "打印时间：2026年12月"))
        table.row(25, mapOf("A" to "说明："))
        table.row(26, mapOf("A" to "数量单位：持有份额单位为“份”"))
        table.row(27, mapOf("A" to "免责声明：基金E账户"))
        table.row(28, holding + mapOf("A" to "说明：", "B" to ""))
        val result = table.finish()
        assertEquals(listOf("第 28 行 · 基金代码无效"), result.issues)
        val checks = reconcile(result, empty)
        assertEquals(listOf("tengan", "alipay", "ttfund"), checks.map { it.item.channel })
        assertEquals(listOf(true, true, true), checks.map { it.canOpen })
        assertEquals("tengan", openingPayload(checks.first(), "10").getString("channel"))
    }

    @Test
    fun bundledWorkbookCoversTwoChannelsAndNeverMergesDuplicateRows() {
        val sample = File("src/main/assets/efund_demo.xlsx").inputStream().use { readEAccountFile(it) }
        assertTrue(sample.demo)
        assertEquals(1, sample.issues.size)
        val checks = reconcile(sample, exampleBook())
        assertEquals(listOf(Match.CHANGED, Match.SAME, Match.CHANGED, Match.NEW,
            Match.DUPLICATE, Match.DUPLICATE, Match.STALE), checks.map { it.status })
        assertEquals("200.25", checks[0].difference.toPlainString())
        assertEquals("-39.45", checks[2].difference.toPlainString())
        assertEquals("000001", checks[0].item.code)
        assertEquals("ttfund", checks[1].item.channel)
        assertEquals(LocalDate.of(2026, 12, 24), checks[0].item.day)
        assertTrue(checks.none { it.canOpen })
        assertThrows(IllegalArgumentException::class.java) { openingPayload(checks[3], "10") }
    }

    @Test
    fun newOpeningOnlySendsAccountingFieldsAfterCostEntry() {
        val source = sheet(base)
        val check = reconcile(source, empty).single()
        assertFalse(source.toString().contains("private-number"))
        for (cost in listOf("", "0", "-1", "0.001", "1e3", "NaN", "123456789012345")) {
            assertThrows(IllegalArgumentException::class.java) { openingPayload(check, cost) }
        }
        val body = openingPayload(check, "321.45")
        assertEquals(setOf("day","amount","channel","code","action","shares"), body.keySet())
        assertEquals("2026-09-02", body.getString("day"))
        assertEquals("000123", body.getString("code"))
        assertEquals("1000.12", body.getString("shares"))
        assertEquals("321.45", body.getString("amount"))
        assertEquals("opening", body.getString("action"))
        assertEquals("alipay", body.getString("channel"))
        val saved = JSONObject("""{"positions":[{"code":"000123","lots":[
            {"channel":"alipay","shares":"1000.1200","confirmed":null,"bought":"2026-09-02"}]}]}""")
        val second = reconcile(source, saved).single()
        assertEquals(Match.SAME, second.status)
        assertThrows(IllegalArgumentException::class.java) { openingPayload(second, "999") }
    }

    @Test
    fun legacyLotsAndNewerOpeningAreProtected() {
        val source = sheet(base)
        val lots = """{"positions":[{"code":"000123","lots":[{"channel":"other","shares":"7","bought":"2026-10-01"}]}]}"""
        assertEquals(Match.LEGACY, reconcile(source, JSONObject(lots)).single().status)
        assertEquals(Match.STALE, reconcile(source, JSONObject(lots.replace("other","alipay"))).single().status)
        assertEquals(Match.NEW, reconcile(source, JSONObject(lots.replace("other","ttfund"))).single().status)
        val duplicates = reconcile(sheet(base, base), empty)
        assertTrue(duplicates.all { it.status == Match.DUPLICATE })
        assertThrows(IllegalArgumentException::class.java) { openingPayload(duplicates[0], "1") }
    }

    @Test
    fun brokenDuplicateMustNotTurnPartialBalanceIntoOpening() {
        val bad = base.toMutableList().apply { set(0, "未知") }
        for (source in listOf(sheet(base, bad), sheet(bad, base))) {
            assertEquals(1, source.issues.size)
            val result = reconcile(source, empty).single()
            assertEquals(Match.DUPLICATE, result.status)
            assertFalse(result.canOpen)
        }
    }

    @Test
    fun invalidRowsCannotBeImportedAndNeverLeakAccountFields() {
        for ((index, value) in listOf(0 to "0", 0 to "-500", 0 to "1,2", 0 to "1.00567",
            0 to "1e9", 0 to "100000000000", 2 to "美元", 3 to "1234567", 3 to "XX",
            4 to "20260229", 4 to "20991231", 5 to "蚂蚁基金模拟平台", 5 to "")) {
            val parsed = sheet(base.toMutableList().apply { set(index, value) })
            assertTrue(value, parsed.positions.isEmpty())
            assertTrue(parsed.issues.single().contains("第 6 行"))
            assertFalse(parsed.toString().contains("private-number"))
        }
    }

    @Test
    fun sharedStringsInlineTextAndNumericDate() {
        val day = LocalDate.of(2026, 9, 2).toEpochDay() - LocalDate.of(1899, 12, 30).toEpochDay()
        val labels = "<sst>" + header.joinToString("") { "<si><t>$it</t></si>" } + "</sst>"
        val cols = header.indices.joinToString("") { """<c r="${'A'+it}5" t="s"><v>$it</v></c>""" }
        val data = """<worksheet><sheetData><row r="5">$cols</row><row r="6">
            <c r="A6"><v>120</v></c><c r="B6" t="inlineStr"><is><r><t>样本</t></r><r><t>A</t></r></is></c>
            <c r="C6" t="str"><v>CNY</v></c><c r="D6"><v>1</v></c><c r="E6"><v>$day</v></c>
            <c r="F6" t="str"><v>天天基金</v></c></row></sheetData></worksheet>"""
        val result = file(data, "xl/sharedStrings.xml" to labels).positions.single()
        assertEquals("样本A", result.name)
        assertEquals("000001", result.code)
        assertEquals("2026-09-02", result.day.toString())
    }

    @Test
    fun malformedWorkbooksAndUnsupportedFeaturesFailClosed() {
        for (xml in listOf("<worksheet/>", "<worksheet><row><c r='A1'><f>1+1</f></c></row></worksheet>",
            "<!DOCTYPE worksheet><worksheet/>", "<worksheet><si><t>" + "x".repeat(4097) + "</t></si></worksheet>")) {
            assertThrows(StatementError::class.java) { file(xml) }
        }
        assertThrows(StatementError::class.java) { file("<worksheet/>","xl/worksheets/sheet2.xml" to "<worksheet/>") }
        assertThrows(StatementError::class.java) { file("<worksheet/>","xl/workbook.xml" to "<workbook><workbookPr date1904='1'/></workbook>") }
        assertThrows(StatementError::class.java) { readEAccountFile(ByteArray(4194305).inputStream()) }
    }
}
