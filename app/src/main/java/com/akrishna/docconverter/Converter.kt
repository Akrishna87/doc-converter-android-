package com.akrishna.docconverter

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files

data class Output(val uri: Uri, val name: String, val mime: String)

data class Src(val uri: Uri, val name: String, val fmt: Fmt) {
    val base: String get() = name.substringBeforeLast('.').ifBlank { "converted" }
}

data class RunResult(val outputs: List<Output>, val errors: List<String>)

object Converter {
    private const val MAX_IMAGE_SIDE = 4096
    private const val MARGIN = 40

    fun displayName(cr: ContentResolver, uri: Uri): String =
        runCatching {
            cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment ?: "file"

    /** Convert every source to [dst]; failures are collected per file instead of aborting the batch. */
    fun run(ctx: Context, srcs: List<Src>, dst: Fmt, opts: Options, onProgress: (Int, Int) -> Unit): RunResult {
        val outs = mutableListOf<Output>()
        val errs = mutableListOf<String>()
        if (opts.combine && dst == Fmt.PDF && srcs.size > 1) {
            onProgress(0, 1)
            runCatching { outs += combine(ctx, srcs, opts) }.onFailure { errs += "Combine: ${msg(it)}" }
            return RunResult(outs, errs)
        }
        srcs.forEachIndexed { i, s ->
            onProgress(i, srcs.size)
            runCatching { convert(ctx, s, dst, opts, outs) }.onFailure { errs += "${s.name}: ${msg(it)}" }
        }
        return RunResult(outs, errs)
    }

    private fun msg(t: Throwable) = if (t is OutOfMemoryError) "File too large for this device" else t.message ?: t.javaClass.simpleName

    private fun combine(ctx: Context, srcs: List<Src>, opts: Options): Output {
        val work = Files.createTempDirectory(ctx.cacheDir.toPath(), "merge-").toFile()
        try {
            val parts = srcs.mapIndexed { index, source ->
                File(work, "part-$index.pdf").also { part ->
                    if (source.fmt == Fmt.PDF) {
                        val input = ctx.contentResolver.openInputStream(source.uri)
                            ?: error("Cannot open ${source.name}")
                        input.use { stream ->
                            part.outputStream().use { output -> stream.copyTo(output) }
                        }
                    } else {
                        // Only one generated input PDF is materialised at a time.
                        part.outputStream().use { it.write(toPdfBytes(ctx, source, opts)) }
                    }
                }
            }
            val merged = File(work, "merged.pdf")
            PdfOps.mergeFiles(ctx, parts, merged, work)
            return merged.inputStream().use { input ->
                saveStream(ctx, "merged.pdf", Fmt.PDF.mime, input)
            }
        } finally {
            work.deleteRecursively()
        }
    }

    /** Outputs are added to [outs] as they are saved, so files written before a failure are still listed. */
    private fun convert(ctx: Context, s: Src, dst: Fmt, opts: Options, outs: MutableList<Output>) {
        val cr = ctx.contentResolver
        when {
            s.fmt.isImage && dst.isImage ->
                outs += save(ctx, "${s.base}.${dst.ext}", dst.mime, encode(decodeImage(cr, s.uri), dst, opts))
            s.fmt == Fmt.PDF && dst == Fmt.PDF ->
                PdfOps.extract(ctx, s.uri, opts.pageRange, opts.splitEach, s.base) { name, bytes ->
                    outs += save(ctx, name, Fmt.PDF.mime, bytes)
                }
            dst == Fmt.PDF ->
                outs += save(ctx, "${s.base}.pdf", Fmt.PDF.mime, toPdfBytes(ctx, s, opts))
            s.fmt == Fmt.PDF && dst.isImage -> pdfToImages(ctx, s, dst, opts, outs)
            else -> {
                val lines = loadLines(ctx, s)
                outs += save(ctx, "${s.base}.${dst.ext}", dst.mime, linesTo(dst, lines))
            }
        }
    }

    // ---- reading ----

    private fun readBytes(cr: ContentResolver, uri: Uri): ByteArray =
        cr.openInputStream(uri)?.use { it.readBytes() } ?: error("Cannot open file")

    private fun readText(cr: ContentResolver, uri: Uri): String = decodeText(readBytes(cr, uri))

    private fun loadLines(ctx: Context, s: Src): List<MdLine> {
        val cr = ctx.contentResolver
        fun plain(t: String) = t.replace("\r\n", "\n").split('\n').map { MdLine(it, 0) }
        return when (s.fmt) {
            Fmt.TXT -> plain(readText(cr, s.uri))
            Fmt.MD -> parseMarkdown(readText(cr, s.uri))
            Fmt.DOCX -> readDocx(readBytes(cr, s.uri))
            Fmt.PDF -> {
                val text = PdfOps.extractText(ctx, s.uri)
                // No selectable text means a scanned PDF: fall back to on-device OCR.
                plain(if (text.isNotBlank()) text else Ocr.recognizePdf(ctx, s.uri))
            }
            Fmt.JPG, Fmt.PNG, Fmt.WEBP -> plain(Ocr.recognize(decodeImage(cr, s.uri)))
        }
    }

    private fun linesTo(dst: Fmt, lines: List<MdLine>): ByteArray = when (dst) {
        Fmt.TXT -> lines.joinToString("\n") { it.text }.toByteArray()
        Fmt.MD -> linesToMarkdown(lines).toByteArray()
        Fmt.DOCX -> writeDocx(lines)
        else -> error("${dst.label} is not a text format")
    }

    private fun decodeImage(cr: ContentResolver, uri: Uri): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_IMAGE_SIDE) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: error("Could not decode image")
        return upright(bmp, cr, uri)
    }

    /** BitmapFactory ignores the EXIF orientation that phone cameras rely on; apply it to the pixels. */
    private fun upright(bmp: Bitmap, cr: ContentResolver, uri: Uri): Bitmap {
        val orientation = runCatching {
            cr.openInputStream(uri)?.use {
                ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
        }.getOrNull()
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.setRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> m.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.setRotate(-90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> m.setRotate(270f)
            else -> return bmp
        }
        val turned = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        if (turned !== bmp) bmp.recycle()
        return turned
    }

    // ---- encoding ----

    /** Draw on white so transparent PNGs don't turn black when saved as JPG. */
    private fun flatten(src: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        Canvas(out).apply { drawColor(Color.WHITE); drawBitmap(src, 0f, 0f, null) }
        return out
    }

    @Suppress("DEPRECATION")
    private fun encode(bmp: Bitmap, fmt: Fmt, opts: Options): ByteArray {
        val out = ByteArrayOutputStream()
        val q = opts.imageQuality.coerceIn(1, 100)
        when (fmt) {
            Fmt.JPG -> flatten(bmp).compress(Bitmap.CompressFormat.JPEG, q, out)
            Fmt.PNG -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            Fmt.WEBP -> bmp.compress(Bitmap.CompressFormat.WEBP, q, out)
            else -> error("Not an image format")
        }
        return out.toByteArray()
    }

    /** Render an image, text, Markdown or DOCX source to PDF bytes. */
    private fun toPdfBytes(ctx: Context, s: Src, opts: Options): ByteArray = when {
        s.fmt.isImage -> {
            val bitmap = decodeImage(ctx.contentResolver, s.uri)
            try {
                imageToPdf(bitmap, opts)
            } finally {
                bitmap.recycle()
            }
        }
        s.fmt.isTextLike -> textToPdf(loadLines(ctx, s), opts)
        else -> error("Cannot convert ${s.fmt.label} to PDF")
    }

    private fun imageToPdf(bmp: Bitmap, opts: Options): ByteArray {
        val w = opts.pageSize.w
        val h = (w.toFloat() * bmp.height / bmp.width).toInt().coerceAtLeast(1)
        val doc = PdfDocument()
        try {
            val page = doc.startPage(PdfDocument.PageInfo.Builder(w, h, 1).create())
            page.canvas.drawColor(Color.WHITE)
            page.canvas.drawBitmap(bmp, null, android.graphics.Rect(0, 0, w, h), null)
            doc.finishPage(page)
            val out = ByteArrayOutputStream()
            doc.writeTo(out)
            return out.toByteArray()
        } finally {
            doc.close()
        }
    }

    private fun textToPdf(lines: List<MdLine>, opts: Options): ByteArray {
        val pageW = opts.pageSize.w
        val pageH = opts.pageSize.h
        val paint = TextPaint().apply { color = Color.BLACK; textSize = opts.fontSize; isAntiAlias = true }
        val sb = SpannableStringBuilder()
        lines.forEach { l ->
            val start = sb.length
            sb.append(l.text).append('\n')
            if (l.level > 0) {
                val end = sb.length - 1
                sb.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                val scale = when (l.level) { 1 -> 1.7f; 2 -> 1.4f; 3 -> 1.2f; else -> 1.1f }
                sb.setSpan(RelativeSizeSpan(scale), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        val width = pageW - 2 * MARGIN
        val usable = pageH - 2 * MARGIN
        val layout = StaticLayout.Builder.obtain(sb, 0, sb.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL).setLineSpacing(2f, 1f).build()

        val doc = PdfDocument()
        var line = 0
        var pageNo = 1
        do {
            val top = layout.getLineTop(line)
            var end = line
            while (end < layout.lineCount && layout.getLineBottom(end) - top <= usable) end++
            if (end == line) end = line + 1 // a single line taller than the page: still advance
            val page = doc.startPage(PdfDocument.PageInfo.Builder(pageW, pageH, pageNo++).create())
            val c = page.canvas
            c.save()
            // Stop at this page's last whole line, or a slice of the next one is drawn too.
            c.clipRect(MARGIN, MARGIN, pageW - MARGIN, MARGIN + layout.getLineBottom(end - 1) - top)
            c.translate(MARGIN.toFloat(), (MARGIN - top).toFloat())
            layout.draw(c)
            c.restore()
            doc.finishPage(page)
            line = end
        } while (line < layout.lineCount)
        return doc.toBytes()
    }

    private fun PdfDocument.toBytes(): ByteArray {
        val out = ByteArrayOutputStream()
        writeTo(out)
        close()
        return out.toByteArray()
    }

    private fun pdfToImages(ctx: Context, s: Src, dst: Fmt, opts: Options, outs: MutableList<Output>) {
        val pfd = ctx.contentResolver.openFileDescriptor(s.uri, "r") ?: error("Cannot open PDF")
        // The renderer closes the descriptor, but not when its constructor rejects the file.
        pfd.use { PdfRenderer(it).use { renderer ->
            val pad = renderer.pageCount.toString().length
            for (i in 0 until renderer.pageCount) {
                renderer.openPage(i).use { page ->
                    val scale = minOf(opts.pdfScale, MAX_IMAGE_SIDE.toFloat() / maxOf(page.width, page.height))
                    val bmp = Bitmap.createBitmap(
                        (page.width * scale).toInt().coerceAtLeast(1),
                        (page.height * scale).toInt().coerceAtLeast(1),
                        Bitmap.Config.ARGB_8888,
                    )
                    bmp.eraseColor(Color.WHITE)
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    val name = if (renderer.pageCount == 1) "${s.base}.${dst.ext}"
                    else "${s.base}_page${(i + 1).toString().padStart(pad, '0')}.${dst.ext}"
                    outs += save(ctx, name, dst.mime, encode(bmp, dst, opts))
                    bmp.recycle()
                }
            }
        } }
    }

    // ---- saving ----

    private fun save(ctx: Context, name: String, mime: String, data: ByteArray): Output {
        return data.inputStream().use { saveStream(ctx, name, mime, it) }
    }

    private fun saveStream(ctx: Context, name: String, mime: String, input: InputStream): Output {
        val cr = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/DocConverter")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("Could not create $name")
        try {
            cr.openOutputStream(uri)?.use { input.copyTo(it) } ?: error("Could not write $name")
            cr.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            cr.delete(uri, null, null)
            throw e
        }
        return Output(uri, name, mime)
    }
}
