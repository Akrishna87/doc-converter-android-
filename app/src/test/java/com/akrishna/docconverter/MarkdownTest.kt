package com.akrishna.docconverter

import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownTest {
    @Test fun stripsHeadingsAndEmphasis() {
        assertEquals("Title\nHello bold and italic", markdownToPlainText("# Title\nHello **bold** and *italic*"))
    }

    @Test fun convertsListsAndLinks() {
        assertEquals("• one\nsite (http://x.io)", markdownToPlainText("- one\n[site](http://x.io)"))
    }

    @Test fun dropsCodeFences() {
        assertEquals("a = 1", markdownToPlainText("```kotlin\na = 1\n```"))
    }

    @Test fun detectsFormats() {
        assertEquals(Fmt.JPG, detectFormat(null, "photo.JPEG"))
        assertEquals(Fmt.PDF, detectFormat("application/pdf", null))
        assertEquals(Fmt.TXT, detectFormat("text/plain", "notes"))
    }
}

class FeatureTest {
    @Test fun docxRoundTrip() {
        val lines = listOf(
            MdLine("Title", 1),
            MdLine("Body with <tags> & \"quotes\"", 0),
            MdLine("", 0),
            MdLine("Sub", 2),
            MdLine("a\tb", 0),
        )
        assertEquals(lines, readDocx(writeDocx(lines)))
    }

    @Test fun docxReadsBulletsAndStyles() {
        val xml = """<w:document><w:body>
            <w:p><w:pPr><w:pStyle w:val="Heading2"/></w:pPr><w:r><w:t>Head</w:t></w:r></w:p>
            <w:p><w:pPr><w:numPr><w:ilvl w:val="0"/></w:numPr><w:tabs><w:tab w:val="left"/></w:tabs></w:pPr><w:r><w:t xml:space="preserve">item</w:t></w:r></w:p>
            <w:p/></w:body></w:document>"""
        val bos = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(bos).use {
            it.putNextEntry(java.util.zip.ZipEntry("word/document.xml")); it.write(xml.toByteArray()); it.closeEntry()
        }
        assertEquals(listOf(MdLine("Head", 2), MdLine("• item", 0), MdLine("", 0)), readDocx(bos.toByteArray()))
    }

    private fun docx(body: String): ByteArray {
        val bos = java.io.ByteArrayOutputStream()
        java.util.zip.ZipOutputStream(bos).use {
            it.putNextEntry(java.util.zip.ZipEntry("word/document.xml"))
            it.write("<w:document><w:body>$body</w:body></w:document>".toByteArray())
            it.closeEntry()
        }
        return bos.toByteArray()
    }

    @Test fun docxKeepsEmptyParagraphsWithAttributes() {
        val body = """<w:p w:rsidR="1"/><w:p w:rsidR="2"><w:r><w:t>next</w:t></w:r></w:p>"""
        assertEquals(listOf(MdLine("", 0), MdLine("next", 0)), readDocx(docx(body)))
    }

    @Test fun docxSelfClosingTextDoesNotLeakMarkup() {
        val body = """<w:p><w:r><w:t xml:space="preserve"/></w:r><w:r><w:t>text</w:t></w:r></w:p>"""
        assertEquals(listOf(MdLine("text", 0)), readDocx(docx(body)))
    }

    @Test fun docxDropsCharactersXmlForbids() {
        assertEquals(listOf(MdLine("ab", 0)), readDocx(writeDocx(listOf(MdLine("a\uFFFF\uFFFE\u0001b", 0)))))
    }

    @Test(expected = IllegalArgumentException::class) fun docxRejectsGarbage() {
        readDocx("not a zip".toByteArray())
    }

    @Test fun pageRanges() {
        assertEquals(listOf(0, 1, 2, 4, 7, 8, 9), parsePageRange("1-3, 5,8-", 10))
        assertEquals((0 until 4).toList(), parsePageRange("", 4))
        assertEquals(listOf(0, 1), parsePageRange("-2", 4))
    }

    @Test fun badPageRanges() {
        for (spec in listOf("0", "5-2", "11", "abc", "-", "1-99")) {
            try { parsePageRange(spec, 10); throw AssertionError("accepted $spec") } catch (_: IllegalArgumentException) {}
        }
    }

    @Test fun commonTargetsForBatches() {
        assertEquals(listOf(Fmt.PDF, Fmt.MD, Fmt.DOCX), commonTargets(listOf(Fmt.TXT)))
        assertEquals(listOf(Fmt.PDF, Fmt.MD), commonTargets(listOf(Fmt.TXT, Fmt.DOCX, Fmt.JPG)))
        assertEquals(listOf(Fmt.TXT, Fmt.MD, Fmt.DOCX), commonTargets(listOf(Fmt.PNG, Fmt.PDF)).filter { it.isTextLike })
        assertEquals(emptyList<Fmt>(), commonTargets(emptyList()))
    }

    @Test fun markdownOutput() {
        assertEquals("# T\n- x\nplain", linesToMarkdown(listOf(MdLine("T", 1), MdLine("• x", 0), MdLine("plain", 0))))
    }

    @Test fun textEncodings() {
        assertEquals("# é", decodeText("# é".toByteArray()))
        assertEquals("# é", decodeText(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "# é".toByteArray()))
        assertEquals("é", decodeText(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "é".toByteArray(Charsets.UTF_16LE)))
        assertEquals("é", decodeText(byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + "é".toByteArray(Charsets.UTF_16BE)))
        assertEquals("caf\u00e9 \u201chi\u201d", decodeText("caf\u00e9 \u201chi\u201d".toByteArray(charset("windows-1252"))))
        assertEquals("", decodeText(ByteArray(0)))
    }
}
