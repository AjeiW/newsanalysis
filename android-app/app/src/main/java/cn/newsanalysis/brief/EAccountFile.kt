package cn.newsanalysis.brief

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.StringReader
import java.util.zip.ZipInputStream
import javax.xml.parsers.SAXParserFactory

internal class StatementError(message: String) : org.xml.sax.SAXException(message)
private const val MB = 1024 * 1024

// Read only the spreadsheet parts needed by a single-sheet holding statement.
// Never extract paths to disk, follow external references or evaluate formulas.
internal fun readEAccountFile(input: InputStream): EStatement {
    val parts = mutableMapOf<String, ByteArray>()
    var expanded = 0
    var count = 0
    val buffer = ByteArray(8192)
    val raw = ByteArrayOutputStream()
    while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        if (raw.size() + n > 4 * MB) throw StatementError("文件超过 4 MB，请选择原始持有信息表。")
        raw.write(buffer, 0, n)
    }
    ZipInputStream(raw.toByteArray().inputStream()).use { zip ->
        while (true) {
            val name = zip.nextEntry?.name ?: break
            if (++count > 100) throw StatementError("工作簿包含过多文件。")
            val sheet = name.startsWith("xl/worksheets/") && name.endsWith(".xml")
            val key = if (sheet) "sheet" else name
            val part = if (sheet || name == "xl/sharedStrings.xml" || name == "xl/workbook.xml")
                ByteArrayOutputStream() else null
            while (true) {
                val n = zip.read(buffer)
                if (n < 0) break
                expanded += n
                if (expanded > 12 * MB || (part?.size() ?: 0) + n > 5 * MB)
                    throw StatementError("解压内容超过上限，请使用较小的持有信息表。")
                part?.write(buffer, 0, n)
            }
            if (part != null && parts.put(key, part.toByteArray()) != null)
                throw StatementError("仅支持单个工作表，请保留持有信息表。")
        }
    }
    val sheet = parts["sheet"] ?: throw StatementError("请使用未加密的 .xlsx 持有信息表。")
    val reader = StatementXml()
    parts["xl/workbook.xml"]?.let { reader.parse(it) }
    parts["xl/sharedStrings.xml"]?.let { reader.parse(it) }
    reader.parse(sheet)
    return reader.table.finish()
}

private class StatementXml : DefaultHandler() {
    val table = ETable()
    private val strings = mutableListOf<String>()
    private val cells = mutableMapOf<String, String>()
    private val text = StringBuilder()
    private var number = 0
    private var column = ""
    private var type = ""
    private var reading = false
    private var depth = 0
    private var rows = 0

    fun parse(bytes: ByteArray) {
        // Use the same decoded characters for the DTD check and SAX on Android and JVM.
        val xml = bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
        if ("<!DOCTYPE" in xml || "<!ENTITY" in xml || '\u0000' in xml)
            throw StatementError("文件包含不支持的 XML 声明。")
        val factory = SAXParserFactory.newInstance().apply { isNamespaceAware = true }
        factory.newSAXParser().parse(InputSource(StringReader(xml)), this)
    }

    override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
        throw StatementError("不读取外部引用。")

    override fun startElement(uri: String, local: String, qName: String, a: Attributes) {
        if (++depth > 48) throw StatementError("工作表结构过于复杂。")
        when (local) {
            "workbookPr" -> if (a.getValue("date1904") in listOf("1", "true"))
                throw StatementError("暂不支持 1904 日期系统。")
            "si" -> text.clear()
            "row" -> {
                if (++rows > 1100) throw StatementError("单个工作表最多支持 1100 行。")
                number = a.getValue("r")?.toIntOrNull() ?: (number + 1)
                cells.clear()
            }
            "c" -> {
                column = a.getValue("r").orEmpty().takeWhile { it in 'A'..'Z' }
                if (column.length !in 1..3 || column in cells || cells.size >= 100)
                    throw StatementError("第 $number 行列标异常。")
                type = a.getValue("t").orEmpty()
                text.clear()
            }
            "f" -> throw StatementError("第 $number 行含有公式，请使用原始导出值。")
            "t", "v" -> reading = true
        }
    }

    override fun characters(ch: CharArray, start: Int, length: Int) {
        if (!reading) return
        if (text.length + length > 4096) throw StatementError("表格单元格过长。")
        text.append(ch, start, length)
    }

    override fun endElement(uri: String, local: String, qName: String) {
        depth--
        when (local) {
            "t", "v" -> reading = false
            "si" -> {
                if (strings.size >= 25000) throw StatementError("表格文本过多。")
                strings.add(text.toString())
            }
            "c" -> {
                val value = if (type == "s") strings.getOrNull(text.toString().toIntOrNull() ?: -1)
                    ?: throw StatementError("第 $number 行的文本索引无效。") else text.toString()
                cells[column] = value.trim()
            }
            "row" -> table.row(number, cells)
        }
    }
}
