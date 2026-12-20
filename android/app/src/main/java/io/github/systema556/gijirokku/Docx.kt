package io.github.systema556.gijirokku

import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 1 行を 1 段落にした、最小限の Word 文書（.docx）を書く。 */
object Docx {
    const val MIME = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"

    private const val TYPES = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>"""

    private const val RELS = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>"""

    fun write(out: OutputStream, title: String, lines: List<String>) {
        ZipOutputStream(out).use { zip ->
            fun put(name: String, body: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(body.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            put("[Content_Types].xml", TYPES)
            put("_rels/.rels", RELS)
            put("word/document.xml", document(title, lines))
        }
    }

    private fun document(title: String, lines: List<String>): String {
        val b = StringBuilder()
        b.append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        b.append("""<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>""")
        b.append("""<w:p><w:r><w:rPr><w:b/><w:sz w:val="28"/></w:rPr><w:t xml:space="preserve">""")
        b.append(escape(title)).append("</w:t></w:r></w:p>")
        for (line in lines) {
            if (line.isEmpty()) b.append("<w:p/>")
            else b.append("""<w:p><w:r><w:t xml:space="preserve">""").append(escape(line)).append("</w:t></w:r></w:p>")
        }
        b.append("</w:body></w:document>")
        return b.toString()
    }

    private fun escape(s: String): String {
        val b = StringBuilder()
        for (c in s) {
            when {
                c == '&' -> b.append("&amp;")
                c == '<' -> b.append("&lt;")
                c == '>' -> b.append("&gt;")
                c == '"' -> b.append("&quot;")
                c < ' ' && c != '\t' -> {}   // XML に入れられない制御文字は捨てる
                else -> b.append(c)
            }
        }
        return b.toString()
    }
}
