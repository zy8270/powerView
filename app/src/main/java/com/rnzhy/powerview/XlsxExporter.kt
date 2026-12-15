package com.rnzhy.powerview

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 按日期导出为 Excel（.xlsx），每台设备一个工作表。
 *
 * 不引入第三方库：xlsx 就是一个装着若干 XML 的 zip，这里按 OOXML 最小子集
 * 手写（sharedStrings 省略，全部用 inlineStr），文件小、无依赖、离线可用。
 *
 * 每个工作表的第一行是表头，之后每行一条采样记录。
 */
object XlsxExporter {

    data class Result(val sheets: Int, val rows: Int, val fileName: String, val message: String)

    /** 一个工作表：名称 + 表头 + 数据行。 */
    private class Sheet(
        val name: String,
        val header: List<String>,
        val rows: List<List<String>>,
    )

    private val HEADER = listOf(
        "时间", "功率(W)", "电压(V)", "电流(A)", "温度(°C)", "电量(%)", "状态",
    )

    /**
     * 导出某一天的全部设备数据。
     *
     * @param dayKey yyyyMMdd
     * @param plugDevices did → 显示名，用于插座工作表命名与取数
     */
    suspend fun exportDay(
        context: Context,
        dayKey: String,
        scale: DisplayScale,
        plugDevices: Map<String, String>,
    ): Result = withContext(Dispatchers.IO) {
        val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sheets = ArrayList<Sheet>()

        // 电池
        val battery = PowerRecorder.daySamples(dayKey)
        if (battery.isNotEmpty()) {
            sheets += Sheet(
                name = "本机电池",
                header = HEADER,
                rows = battery.map { s ->
                    listOf(
                        timeFmt.format(Date(s.timestamp)),
                        fmt(s.powerW(scale), 3),
                        if (s.rawVoltageMv == PowerSample.UNSUPPORTED) "" else fmt(s.voltageMv(scale) / 1000f, 3),
                        if (s.currentUa == PowerSample.UNSUPPORTED) "" else fmt(s.absCurrentUa(scale) / 1_000_000f, 4),
                        if (s.temperatureC.isNaN()) "" else fmt(s.temperatureC, 1),
                        if (s.levelPercent < 0) "" else s.levelPercent.toString(),
                        if (s.charging) "充电" else "放电",
                    )
                },
            )
        }

        // 各插座
        for ((did, name) in plugDevices) {
            val samples = PlugManager.recorder(did).daySamples(dayKey)
            if (samples.isEmpty()) continue
            sheets += Sheet(
                name = safeSheetName(name.ifEmpty { did }),
                header = HEADER,
                rows = samples.map { s ->
                    listOf(
                        timeFmt.format(Date(s.timestamp)),
                        fmt(s.rawPowerW, 3),
                        if (s.rawVoltageMv == PowerSample.UNSUPPORTED) "" else fmt(s.rawVoltageMv / 1000f, 3),
                        if (s.currentUa == PowerSample.UNSUPPORTED) "" else fmt(s.currentUa / 1_000_000f, 4),
                        if (s.temperatureC.isNaN()) "" else fmt(s.temperatureC, 1),
                        "",
                        if (s.charging) "通电" else "断电",
                    )
                },
            )
        }

        if (sheets.isEmpty()) {
            return@withContext Result(0, 0, "", "这一天没有数据")
        }

        val fileName = "powerView_${dayKey}_data.xlsx"
        val totalRows = sheets.sumOf { it.rows.size }
        runCatching {
            val bytes = buildXlsx(sheets)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                writeViaMediaStore(context, fileName, bytes)
            } else {
                writeViaLegacyFile(fileName, bytes)
            }
            Result(
                sheets = sheets.size,
                rows = totalRows,
                fileName = fileName,
                message = "已导出 ${sheets.size} 个设备共 $totalRows 条记录",
            )
        }.getOrElse {
            Result(-1, 0, fileName, "导出失败：${it.message ?: "未知错误"}")
        }
    }

    private fun fmt(v: Float, digits: Int) = String.format(Locale.US, "%.${digits}f", v)

    /** Excel 工作表名限制：≤31 字符，不能含 : \ / ? * [ ]。 */
    private fun safeSheetName(name: String): String {
        val cleaned = name.replace(Regex("""[:\\/?*\[\]]"""), "_").trim()
        val base = cleaned.ifEmpty { "设备" }
        // 工作表名不能重复，重复时调用方已按 did 区分；这里只截断
        return base.take(31)
    }

    // ---------------------------------------------------------------- xlsx 生成

    private fun buildXlsx(sheets: List<Sheet>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putText("[Content_Types].xml", contentTypes(sheets.size))
            zip.putText("_rels/.rels", rootRels())
            zip.putText("xl/workbook.xml", workbook(sheets))
            zip.putText("xl/_rels/workbook.xml.rels", workbookRels(sheets.size))
            zip.putText("xl/styles.xml", styles())
            sheets.forEachIndexed { index, sheet ->
                zip.putText("xl/worksheets/sheet${index + 1}.xml", sheetXml(sheet))
            }
        }
        return out.toByteArray()
    }

    private fun ZipOutputStream.putText(path: String, content: String) {
        putNextEntry(ZipEntry(path))
        write(content.toByteArray(Charsets.UTF_8))
        closeEntry()
    }

    private fun contentTypes(sheetCount: Int): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">""")
        append("""<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>""")
        append("""<Default Extension="xml" ContentType="application/xml"/>""")
        append("""<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>""")
        append("""<Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>""")
        for (i in 1..sheetCount) {
            append("""<Override PartName="/xl/worksheets/sheet$i.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>""")
        }
        append("</Types>")
    }

    private fun rootRels(): String =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
            """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""" +
            """<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>""" +
            """</Relationships>"""

    private fun workbook(sheets: List<Sheet>): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" """)
        append("""xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">""")
        append("<sheets>")
        sheets.forEachIndexed { i, sheet ->
            append("""<sheet name="${xmlEscape(sheet.name)}" sheetId="${i + 1}" r:id="rId${i + 1}"/>""")
        }
        append("</sheets></workbook>")
    }

    private fun workbookRels(sheetCount: Int): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""")
        for (i in 1..sheetCount) {
            append("""<Relationship Id="rId$i" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet$i.xml"/>""")
        }
        append("""<Relationship Id="rId${sheetCount + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>""")
        append("</Relationships>")
    }

    /** 最小样式表：0=常规，1=加粗（表头）。 */
    private fun styles(): String =
        """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
            """<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">""" +
            """<fonts count="2"><font><sz val="11"/><name val="Calibri"/></font>""" +
            """<font><b/><sz val="11"/><name val="Calibri"/></font></fonts>""" +
            """<fills count="1"><fill><patternFill patternType="none"/></fill></fills>""" +
            """<borders count="1"><border/></borders>""" +
            """<cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>""" +
            """<cellXfs count="2"><xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/>""" +
            """<xf numFmtId="0" fontId="1" fillId="0" borderId="0" xfId="0" applyFont="1"/></cellXfs>""" +
            """</styleSheet>"""

    private fun sheetXml(sheet: Sheet): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        append("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">""")
        append("<sheetData>")
        // 表头（加粗）
        append("<row r=\"1\">")
        sheet.header.forEachIndexed { col, text ->
            append(cell(col, 1, text, style = 1))
        }
        append("</row>")
        // 数据行
        sheet.rows.forEachIndexed { rowIndex, row ->
            val r = rowIndex + 2
            append("<row r=\"$r\">")
            row.forEachIndexed { col, text ->
                if (text.isNotEmpty()) append(cell(col, r, text, style = 0))
            }
            append("</row>")
        }
        append("</sheetData></worksheet>")
    }

    /** 单个单元格：数字型直接写 <v>，其它用 inlineStr。 */
    private fun cell(col: Int, row: Int, text: String, style: Int): String {
        val ref = columnName(col) + row
        val isNumber = text.isNotEmpty() && text.all { it.isDigit() || it == '.' || it == '-' }
        return if (isNumber) {
            """<c r="$ref" s="$style"><v>$text</v></c>"""
        } else {
            """<c r="$ref" s="$style" t="inlineStr"><is><t>${xmlEscape(text)}</t></is></c>"""
        }
    }

    private fun columnName(index: Int): String {
        var i = index
        val sb = StringBuilder()
        while (true) {
            sb.insert(0, ('A' + (i % 26)))
            i = i / 26 - 1
            if (i < 0) break
        }
        return sb.toString()
    }

    private fun xmlEscape(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    // ---------------------------------------------------------------- 落盘

    private const val MIME_XLSX =
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun writeViaMediaStore(context: Context, fileName: String, bytes: ByteArray) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, MIME_XLSX)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val uri = context.contentResolver
            .insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("无法在下载文件夹创建文件")
        context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            ?: throw IllegalStateException("无法写入文件")
    }

    private fun writeViaLegacyFile(fileName: String, bytes: ByteArray) {
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!dir.exists()) dir.mkdirs()
        FileOutputStream(File(dir, fileName)).use { it.write(bytes) }
    }
}
