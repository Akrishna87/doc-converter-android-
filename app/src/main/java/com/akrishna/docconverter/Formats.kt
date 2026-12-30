package com.akrishna.docconverter

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

const val DOCX_MIME = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"

enum class Fmt(val label: String, val ext: String, val mime: String) {
    JPG("JPG", "jpg", "image/jpeg"),
    PNG("PNG", "png", "image/png"),
    WEBP("WEBP", "webp", "image/webp"),
    PDF("PDF", "pdf", "application/pdf"),
    TXT("Text", "txt", "text/plain"),
    MD("Markdown", "md", "text/markdown"),
    DOCX("Word (DOCX)", "docx", DOCX_MIME);

    val isImage: Boolean get() = this == JPG || this == PNG || this == WEBP
    val isTextLike: Boolean get() = this == TXT || this == MD || this == DOCX
}

/** Guess the format from a MIME type and/or file name. */
fun detectFormat(mime: String?, name: String?): Fmt? {
    when (mime?.lowercase()) {
        "image/jpeg", "image/jpg" -> return Fmt.JPG
        "image/png" -> return Fmt.PNG
        "image/webp" -> return Fmt.WEBP
        "application/pdf" -> return Fmt.PDF
        "text/markdown", "text/x-markdown" -> return Fmt.MD
        DOCX_MIME -> return Fmt.DOCX
    }
    val ext = name?.substringAfterLast('.', "")?.lowercase().orEmpty()
    return when (ext) {
        "jpg", "jpeg" -> Fmt.JPG
        "png" -> Fmt.PNG
        "webp" -> Fmt.WEBP
        "pdf" -> Fmt.PDF
        "md", "markdown" -> Fmt.MD
        "txt" -> Fmt.TXT
        "docx" -> Fmt.DOCX
        else -> if (mime?.startsWith("text/") == true) Fmt.TXT else null
    }
}

/** Honour a byte-order mark, else read UTF-8, falling back to Windows-1252 when the bytes are not valid UTF-8. */
fun decodeText(b: ByteArray): String {
    fun at(i: Int) = b.getOrNull(i)?.toInt()?.and(0xFF)
    return when {
        at(0) == 0xEF && at(1) == 0xBB && at(2) == 0xBF -> String(b, 3, b.size - 3, Charsets.UTF_8)
        at(0) == 0xFF && at(1) == 0xFE -> String(b, 2, b.size - 2, Charsets.UTF_16LE)
        at(0) == 0xFE && at(1) == 0xFF -> String(b, 2, b.size - 2, Charsets.UTF_16BE)
        else -> try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(b)).toString()
        } catch (e: CharacterCodingException) {
            String(b, charset("windows-1252"))
        }
    }
}

/** Conversions supported from [src]. PDF to PDF means "extract / split pages"; image or PDF to text uses OCR when needed. */
fun targetsFor(src: Fmt): List<Fmt> = when (src) {
    Fmt.JPG, Fmt.PNG, Fmt.WEBP ->
        listOf(Fmt.JPG, Fmt.PNG, Fmt.WEBP, Fmt.PDF, Fmt.TXT, Fmt.MD, Fmt.DOCX).filter { it != src }
    Fmt.PDF -> listOf(Fmt.PNG, Fmt.JPG, Fmt.WEBP, Fmt.TXT, Fmt.MD, Fmt.DOCX, Fmt.PDF)
    Fmt.TXT -> listOf(Fmt.PDF, Fmt.MD, Fmt.DOCX)
    Fmt.MD -> listOf(Fmt.PDF, Fmt.TXT, Fmt.DOCX)
    Fmt.DOCX -> listOf(Fmt.PDF, Fmt.TXT, Fmt.MD)
}

/** Targets that every format in [fmts] can convert to. */
fun commonTargets(fmts: Collection<Fmt>): List<Fmt> {
    val distinct = fmts.distinct()
    if (distinct.isEmpty()) return emptyList()
    return distinct.drop(1).fold(targetsFor(distinct[0])) { acc, f -> acc.filter { it in targetsFor(f) } }
}
