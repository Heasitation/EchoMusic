package app.echobay.music

import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.util.zip.ZipInputStream
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler

// Read only text and cached cell values. Never extract archive paths or evaluate formulas.
internal fun readWorkbook(data: ByteArray): String {
    var strings: String? = null
    var sheet: String? = null
    var remaining = 20 * 1024 * 1024
    var entries = 0
    ZipInputStream(data.inputStream()).use { zip ->
        val buffer = ByteArray(8192)
        while (true) {
            val path = zip.nextEntry?.name ?: break
            requireInput(++entries <= 256) { "工作簿太复杂，请导出为 CSV" }
            val out = if (path == "xl/sharedStrings.xml" || path == "xl/worksheets/sheet1.xml")
                ByteArrayOutputStream() else null
            while (true) {
                val count = zip.read(buffer)
                if (count < 0) break
                remaining -= count
                requireInput(remaining >= 0) { "表格过大，请分批导入" }
                out?.write(buffer,0,count)
            }
            if (out != null) {
                val xml = out.toString("UTF-8").removePrefix("\uFEFF")
                if (path == "xl/sharedStrings.xml") strings = xml else sheet = xml
            }
        }
    }
    val shared = mutableListOf<String>()
    val result = StringBuilder()
    fun parse(xml: String, dictionary: Boolean) {
        requireInput(!xml.contains("<!DOCTYPE",true) && '\u0000' !in xml) { "表格包含不支持的 XML 声明" }
        val reader = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().xmlReader
        reader.setEntityResolver { _,_ -> throw InputError("表格含外部引用") }
        reader.contentHandler = object : DefaultHandler() {
            private val value = StringBuilder()
            private var reading = false
            private var kind = ""
            private var column = 0
            private var rows = 0

            override fun startElement(uri: String, local: String, q: String, attrs: Attributes) {
                when (local) {
                    "si" -> value.clear()
                    "row" -> {
                        requireInput(++rows <= 10012) { "单次最多匹配 10000 首，请分批导入" }
                        column = 0
                    }
                    "c" -> {
                        value.clear()
                        kind = attrs.getValue("t").orEmpty()
                        val letters = attrs.getValue("r").orEmpty().takeWhile { it in 'A'..'Z' }
                        val index = if (letters.isEmpty()) column else letters.take(4).fold(0) { n,c -> n * 26 + (c - 'A') + 1 } - 1
                        requireInput(index in column..255) { "表格列过多或顺序异常，请改用 CSV" }
                        repeat(index - column) { result.append('\t') }
                        column = index
                    }
                    "v","t" -> reading = true
                }
            }
            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (reading) {
                    requireInput(value.length + length <= 32768) { "表格单元格过长" }
                    value.append(ch,start,length)
                }
            }
            override fun endElement(uri: String, local: String, q: String) {
                when (local) {
                    "v","t" -> reading = false
                    "si" -> if (dictionary) {
                        requireInput(shared.size < 150000) { "表格文本过多，请分批导入" }
                        shared.add(value.toString())
                    }
                    "c" -> if (!dictionary) {
                        val cell = if (kind == "s") shared.getOrNull(value.toString().toIntOrNull() ?: -1)
                            ?: throw InputError("无法读取表格文字，请导出为 CSV") else value.toString()
                        if (column++ > 0) result.append('\t')
                        result.append('"').append(cell.replace("\"","\"\"")).append('"')
                        requireInput(result.length <= 4 * 1024 * 1024) { "表格内容过多，请分批导入" }
                    }
                    "row" -> if (!dictionary) result.append('\n')
                }
            }
        }
        reader.parse(InputSource(StringReader(xml)))
    }
    strings?.let { parse(it,true) }
    parse(sheet ?: throw InputError("无法读取 XLSX 的 sheet1 工作表，请改用 CSV"),false)
    return result.toString()
}
