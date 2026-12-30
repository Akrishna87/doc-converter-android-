package com.akrishna.docconverter

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.net.Uri
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class DeviceTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private fun file(n: String) = File(ctx.cacheDir, n)
    private fun src(f: File, fmt: Fmt) = Src(Uri.fromFile(f), f.name, fmt)
    private fun run(s: List<Src>, d: Fmt, o: Options = Options()): RunResult = Converter.run(ctx, s, d, o) { _, _ -> }
    private fun ok(s: List<Src>, d: Fmt, o: Options = Options()) = run(s, d, o).also { assertEquals(emptyList<String>(), it.errors) }.outputs
    private fun bytes(o: Output) = ctx.contentResolver.openInputStream(o.uri)!!.use { it.readBytes() }
    private fun store(o: Output, n: String) = file(n).also { it.writeBytes(bytes(o)) }
    private fun words(t: String) = Bitmap.createBitmap(1200, 600, Bitmap.Config.ARGB_8888).also {
        Canvas(it).apply { drawColor(Color.WHITE); drawText(t, 60f, 320f, Paint().apply { textSize = 90f; isAntiAlias = true }) }
    }
    private fun jpg(n: String, b: Bitmap) = file(n).also { f -> f.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 95, it) } }

    @Test fun allOrientationsEndUpright() {
        // Source quadrant colours: TL red, TR green, BL blue, BR white. Expected top-left/top-right after applying each tag.
        val base = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888)
        val c = Canvas(base); val p = Paint()
        listOf(Color.RED to Rect(0,0,100,50), Color.GREEN to Rect(100,0,200,50), Color.BLUE to Rect(0,50,100,100), Color.WHITE to Rect(100,50,200,100))
            .forEach { p.color = it.first; c.drawRect(it.second, p) }
        val expect = mapOf(1 to "RG", 2 to "GR", 3 to "WB", 4 to "BW", 5 to "RB", 6 to "BR", 7 to "WG", 8 to "GW")
        fun name(px: Int): Char { val r = Color.red(px) > 128; val g = Color.green(px) > 128; val b = Color.blue(px) > 128
            return if (r && g && b) 'W' else if (r) 'R' else if (g) 'G' else 'B' }
        for ((tag, want) in expect) {
            val f = jpg("o$tag.jpg", base)
            ExifInterface(f.path).apply { setAttribute(ExifInterface.TAG_ORIENTATION, "$tag"); saveAttributes() }
            val out = bytes(ok(listOf(src(f, Fmt.JPG)), Fmt.PNG).single())
            val b = BitmapFactory.decodeByteArray(out, 0, out.size)
            assertEquals("size $tag", if (tag >= 5) 100 to 200 else 200 to 100, b.width to b.height)
            assertEquals("tag $tag", want, "${name(b.getPixel(b.width / 4, b.height / 4))}${name(b.getPixel(b.width * 3 / 4, b.height / 4))}")
        }
    }

    @Test fun pageBreakDoesNotSliceNextLine() {
        val f = file("long.txt").apply { writeText((1..200).joinToString("\n") { "HHHHHHHH" }) }
        val pdf = store(ok(listOf(src(f, Fmt.TXT)), Fmt.PDF).single(), "long.pdf")
        android.os.ParcelFileDescriptor.open(pdf, android.os.ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            PdfRenderer(fd).use { r ->
                assertTrue(r.pageCount > 1)
                r.openPage(0).use { page ->
                    val b = Bitmap.createBitmap(page.width * 4, page.height * 4, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
                    page.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    val runs = mutableListOf<Int>(); var n = 0
                    for (y in 0 until b.height) {
                        if ((0 until 600).any { Color.red(b.getPixel(it, y)) < 128 }) n++ else { if (n > 0) runs += n; n = 0 }
                    }
                    assertTrue("line heights $runs", runs.max() - runs.min() <= 2)
                }
            }
        }
    }

    @Test fun ocrWorksWithoutNetworkPermission() {
        for (perm in listOf("android.permission.INTERNET", "android.permission.ACCESS_NETWORK_STATE"))
            assertEquals(PackageManager.PERMISSION_DENIED, ctx.checkSelfPermission(perm))
        val f = jpg("ocr.jpg", words("HELLO DOCMORPH"))
        assertTrue(String(bytes(ok(listOf(src(f, Fmt.JPG)), Fmt.TXT).single())).contains("HELLO DOCMORPH"))
        val scan = store(ok(listOf(src(f, Fmt.JPG)), Fmt.PDF).single(), "scan.pdf")
        assertTrue(String(bytes(ok(listOf(src(scan, Fmt.PDF)), Fmt.TXT).single())).contains("HELLO"))
        Thread.sleep(8000) // give the statistics code time to misbehave
    }

    @Test fun pdfSplitMergeAndText() {
        val f = file("a.txt").apply { writeText((1..120).joinToString("\n") { "line $it" }) }
        val pdf = store(ok(listOf(src(f, Fmt.TXT)), Fmt.PDF).single(), "a.pdf")
        val split = ok(listOf(src(pdf, Fmt.PDF)), Fmt.PDF, Options(splitEach = true))
        assertTrue(split.size > 1)
        val merged = ok(listOf(src(pdf, Fmt.PDF), src(f, Fmt.TXT)), Fmt.PDF, Options(combine = true)).single()
        PDFBoxResourceLoader.init(ctx)
        PDDocument.load(bytes(merged)).use { assertEquals(split.size * 2, it.numberOfPages) }
        assertTrue(String(bytes(ok(listOf(src(pdf, Fmt.PDF)), Fmt.TXT).single())).contains("line 120"))
        assertEquals(split.size, ok(listOf(src(pdf, Fmt.PDF)), Fmt.PNG).size)
        val docx = store(ok(listOf(src(f, Fmt.TXT)), Fmt.DOCX).single(), "a.docx")
        assertTrue(String(bytes(ok(listOf(src(docx, Fmt.DOCX)), Fmt.TXT).single())).contains("line 120"))
    }

    @Test fun encryptedPdfs() {
        PDFBoxResourceLoader.init(ctx)
        fun make(n: String, user: String) = file(n).also { f -> PDDocument().use { d ->
            d.addPage(com.tom_roush.pdfbox.pdmodel.PDPage())
            d.protect(StandardProtectionPolicy("owner", user, AccessPermission()).apply { encryptionKeyLength = 256; isPreferAES = true })
            d.save(f)
        } }
        assertTrue(run(listOf(src(make("locked.pdf", "secret"), Fmt.PDF)), Fmt.PDF, Options(pageRange = "1")).errors.single().contains("password-protected"))
        assertEquals(1, run(listOf(src(file("locked.pdf"), Fmt.PDF)), Fmt.PNG).errors.size)
        ok(listOf(src(make("open.pdf", ""), Fmt.PDF)), Fmt.PDF, Options(pageRange = "1"))
    }

    private fun names(i: Intent): List<String> {
        var r = emptyList<String>()
        ActivityScenario.launch<MainActivity>(i).use { s -> s.onActivity { a -> r = ViewModelProvider(a)[MainViewModel::class.java].sources.map { it.name } } }
        return r
    }
    private fun send(a: String) = Intent(ctx, MainActivity::class.java).setAction(a).setType("text/plain")

    @Test fun hostileShareIntents() {
        val f = file("private.txt").apply { writeText("secret") }
        val good = ok(listOf(src(f, Fmt.TXT)), Fmt.MD).single().uri
        assertEquals(emptyList<String>(), names(send(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, Uri.fromFile(f))))
        assertEquals(emptyList<String>(), names(send(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, Rect())))
        assertEquals(emptyList<String>(), names(send(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "hi")))
        assertEquals(emptyList<String>(), names(send(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(Rect()))))
        assertEquals(1, names(send(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, good)).size)
        assertEquals(1, names(send(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(good, Uri.fromFile(f)))).size)
    }
}
