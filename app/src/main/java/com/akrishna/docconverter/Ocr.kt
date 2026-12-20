package com.akrishna.docconverter

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

/** On-device OCR (ML Kit, bundled Latin-script model). Blocking: call from a background thread. */
object Ocr {
    private const val TARGET_SIDE = 2400f

    private fun <T> withRecognizer(block: (com.google.mlkit.vision.text.TextRecognizer) -> T): T {
        val rec = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        try {
            return block(rec)
        } finally {
            rec.close()
        }
    }

    private fun read(rec: com.google.mlkit.vision.text.TextRecognizer, bmp: Bitmap): String =
        Tasks.await(rec.process(InputImage.fromBitmap(bmp, 0))).text

    fun recognize(bmp: Bitmap): String {
        val text = withRecognizer { read(it, bmp) }
        if (text.isBlank()) throw IllegalStateException("No text recognised in the image")
        return text
    }

    /** Render every page of a PDF and OCR it. Pages are separated by a blank line. */
    fun recognizePdf(ctx: Context, uri: Uri, onPage: (Int, Int) -> Unit = { _, _ -> }): String {
        val pfd = ctx.contentResolver.openFileDescriptor(uri, "r") ?: error("Cannot open PDF")
        val pages = mutableListOf<String>()
        withRecognizer { rec ->
            PdfRenderer(pfd).use { renderer ->
                for (i in 0 until renderer.pageCount) {
                    onPage(i, renderer.pageCount)
                    renderer.openPage(i).use { page ->
                        val scale = minOf(3f, TARGET_SIDE / maxOf(page.width, page.height))
                        val bmp = Bitmap.createBitmap(
                            (page.width * scale).toInt().coerceAtLeast(1),
                            (page.height * scale).toInt().coerceAtLeast(1),
                            Bitmap.Config.ARGB_8888,
                        )
                        try {
                            bmp.eraseColor(Color.WHITE)
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            pages += read(rec, bmp).trim()
                        } finally {
                            bmp.recycle()
                        }
                    }
                }
            }
        }
        val text = pages.joinToString("\n\n").trim()
        if (text.isEmpty()) throw IllegalStateException("No text recognised in the scanned PDF")
        return text
    }
}
