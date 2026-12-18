package com.example.proxybrowser

import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Lightweight zero-dependency Vault exporter supporting:
 *  - TXT (template formatted, guaranteed single line per account)
 *  - CSV (UTF-8 with BOM for clean Arabic display in Excel)
 *  - Genuine Excel (.xlsx) generated via pure Kotlin OpenXML ZIP packaging.
 */
object SimpleXlsxExporter {

    private val HEADERS = listOf(
        "UID",
        "Name",
        "Email / Phone",
        "Password",
        "2FA Secret",
        "Live 2FA Code",
        "Status",
        "Cookies",
        "Proxy",
        "Note",
        "Created At",
        "Email:Pass:Cookies"
    )

    private const val DATE_FORMAT_PATTERN = "yyyy-MM-dd HH:mm"

    fun exportTxt(
        accounts: List<VaultAccount>,
        template: ExportTemplate,
        customPattern: String,
        outputStream: OutputStream
    ) {
        val sb = StringBuilder()
        accounts.forEach { acc ->
            val line = VaultAccount.singleLine(template.format(acc, customPattern))
            sb.append(line).append("\n")
        }
        outputStream.write(sb.toString().toByteArray(StandardCharsets.UTF_8))
        outputStream.flush()
    }

    fun exportColonTxt(accounts: List<VaultAccount>, outputStream: OutputStream) {
        exportTxt(accounts, ExportTemplate.EMAIL_PASS_COOKIES, "", outputStream)
    }

    fun exportCsv(accounts: List<VaultAccount>, outputStream: OutputStream) {
        val dateFmt = SimpleDateFormat(DATE_FORMAT_PATTERN, Locale.US)
        val sb = StringBuilder()
        // UTF-8 BOM for Arabic compatibility in Microsoft Excel
        sb.append("\uFEFF")
        sb.append(HEADERS.joinToString(",") { csvCell(it) }).append("\r\n")
        accounts.forEach { acc ->
            val row = buildRowValues(acc, dateFmt)
            sb.append(row.joinToString(",") { csvCell(it) }).append("\r\n")
        }
        outputStream.write(sb.toString().toByteArray(StandardCharsets.UTF_8))
        outputStream.flush()
    }

    fun exportXlsx(accounts: List<VaultAccount>, outputStream: OutputStream) {
        ZipOutputStream(outputStream).use { zip ->
            writeZipEntry(zip, "[Content_Types].xml", CONTENT_TYPES_XML)
            writeZipEntry(zip, "_rels/.rels", ROOT_RELS_XML)
            writeZipEntry(zip, "xl/workbook.xml", WORKBOOK_XML)
            writeZipEntry(zip, "xl/_rels/workbook.xml.rels", WORKBOOK_RELS_XML)
            writeZipEntry(zip, "xl/styles.xml", STYLES_XML)
            writeZipEntry(zip, "xl/worksheets/sheet1.xml", buildSheetXml(accounts))
        }
    }

    private fun buildRowValues(acc: VaultAccount, dateFmt: SimpleDateFormat): List<String> {
        val totp = if (acc.twoFactorSecret.isNotBlank()) {
            TotpGenerator.generate(acc.twoFactorSecret)?.code.orEmpty()
        } else {
            ""
        }
        return listOf(
            acc.uid,
            acc.name,
            acc.emailOrPhone,
            acc.password,
            acc.twoFactorSecret,
            totp,
            acc.status,
            acc.cookies,
            acc.proxyUsed,
            acc.note,
            dateFmt.format(Date(acc.createdAt)),
            acc.toColonFormat()
        )
    }

    private fun buildSheetXml(accounts: List<VaultAccount>): String {
        val dateFmt = SimpleDateFormat(DATE_FORMAT_PATTERN, Locale.US)
        val sb = StringBuilder(4096)
        sb.append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        sb.append("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">""")
        sb.append("<cols>")
        val widths = intArrayOf(18, 18, 26, 20, 26, 14, 16, 48, 24, 24, 18, 52)
        widths.forEachIndexed { idx, w ->
            val colIdx = idx + 1
            sb.append("""<col min="$colIdx" max="$colIdx" width="$w" customWidth="1"/>""")
        }
        sb.append("</cols>")
        sb.append("<sheetData>")

        sb.append("""<row r="1" ht="24" customHeight="1">""")
        HEADERS.forEachIndexed { colIdx, header ->
            val ref = "${colLetter(colIdx)}1"
            sb.append(inlineCell(ref, header, styleIdx = 1))
        }
        sb.append("</row>")

        accounts.forEachIndexed { rowIdx, acc ->
            val rNum = rowIdx + 2
            val styleIdx = if (rowIdx % 2 == 0) 2 else 3
            val values = buildRowValues(acc, dateFmt)
            sb.append("""<row r="$rNum" ht="20" customHeight="1">""")
            values.forEachIndexed { colIdx, value ->
                val ref = "${colLetter(colIdx)}$rNum"
                sb.append(inlineCell(ref, value, styleIdx = styleIdx))
            }
            sb.append("</row>")
        }

        sb.append("</sheetData>")
        val lastCol = colLetter(HEADERS.lastIndex)
        sb.append("""<autoFilter ref="A1:$lastCol${accounts.size + 1}"/>""")
        sb.append("</worksheet>")
        return sb.toString()
    }

    private fun inlineCell(ref: String, raw: String, styleIdx: Int): String {
        val escaped = escapeXml(raw)
        return """<c r="$ref" s="$styleIdx" t="inlineStr"><is><t xml:space="preserve">$escaped</t></is></c>"""
    }

    private fun colLetter(index: Int): String {
        var i = index
        val sb = StringBuilder()
        while (i >= 0) {
            sb.append(('A'.code + (i % 26)).toChar())
            i = (i / 26) - 1
        }
        return sb.reverse().toString()
    }

    private fun csvCell(raw: String): String {
        val single = VaultAccount.singleLine(raw)
        // Guard against leading '=' formula evaluation without corrupting '+20...' phones or '@' handles.
        val safe = if (single.startsWith("=")) "'$single" else single
        val escaped = safe.replace("\"", "\"\"")
        return "\"$escaped\""
    }

    private fun escapeXml(raw: String): String {
        val sb = StringBuilder(raw.length + 16)
        for (ch in raw) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                '\t', '\n', '\r' -> sb.append(ch)
                else -> if (ch.code >= 0x20) sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun writeZipEntry(zip: ZipOutputStream, entryName: String, content: String) {
        zip.putNextEntry(ZipEntry(entryName))
        zip.write(content.toByteArray(StandardCharsets.UTF_8))
        zip.closeEntry()
    }

    private const val CONTENT_TYPES_XML = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
  <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
  <Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>
</Types>"""

    private const val ROOT_RELS_XML = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
</Relationships>"""

    private const val WORKBOOK_XML = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
          xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
  <sheets>
    <sheet name="Vault" sheetId="1" r:id="rId1"/>
  </sheets>
</workbook>"""

    private const val WORKBOOK_RELS_XML = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
  <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
</Relationships>"""

    private const val STYLES_XML = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
  <fonts count="2">
    <font><sz val="11"/><name val="Calibri"/><color rgb="FF1F2328"/></font>
    <font><b/><sz val="11"/><name val="Calibri"/><color rgb="FFFFFFFF"/></font>
  </fonts>
  <fills count="4">
    <fill><patternFill patternType="none"/></fill>
    <fill><patternFill patternType="gray125"/></fill>
    <fill><patternFill patternType="solid"><fgColor rgb="FF1F2937"/><bgColor indexed="64"/></patternFill></fill>
    <fill><patternFill patternType="solid"><fgColor rgb="FFF3F4F6"/><bgColor indexed="64"/></patternFill></fill>
  </fills>
  <borders count="2">
    <border><left/><right/><top/><bottom/><diagonal/></border>
    <border>
      <left style="thin"><color rgb="FFD1D5DB"/></left>
      <right style="thin"><color rgb="FFD1D5DB"/></right>
      <top style="thin"><color rgb="FFD1D5DB"/></top>
      <bottom style="thin"><color rgb="FFD1D5DB"/></bottom>
      <diagonal/>
    </border>
  </borders>
  <cellStyleXfs count="1">
    <xf numFmtId="0" fontId="0" fillId="0" borderId="0"/>
  </cellStyleXfs>
  <cellXfs count="4">
    <xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/>
    <xf numFmtId="0" fontId="1" fillId="2" borderId="1" xfId="0" applyFont="1" applyFill="1" applyBorder="1" applyAlignment="1">
      <alignment horizontal="center" vertical="center" wrapText="1"/>
    </xf>
    <xf numFmtId="0" fontId="0" fillId="0" borderId="1" xfId="0" applyBorder="1" applyAlignment="1">
      <alignment vertical="center"/>
    </xf>
    <xf numFmtId="0" fontId="0" fillId="3" borderId="1" xfId="0" applyFill="1" applyBorder="1" applyAlignment="1">
      <alignment vertical="center"/>
    </xf>
  </cellXfs>
</styleSheet>"""
}
