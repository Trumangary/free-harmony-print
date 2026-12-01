package com.example.freeharmonyprint

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import com.example.freeharmonyprint.BrotherGdiEncoder.RasterPage
import kotlin.math.min

/**
 * Renders A4 pages into 1-bit raster lines.
 * A4 at 300 dpi: 2480 x 3508 pixels, 310 bytes per line.
 */
object Rasterizer {
    const val DPI = 300
    const val PAGE_W = 2480
    const val PAGE_H = 3508
    private const val MARGIN = 180

    fun blankPage(): RasterPage = RasterPage(List(PAGE_H) { ByteArray(PAGE_W / 8) })

    fun testPage(): RasterPage {
        val bitmap = Bitmap.createBitmap(PAGE_W, PAGE_H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 96f
        }
        canvas.drawText("FreeHarmonyPrint test page", 240f, 320f, paint)
        paint.textSize = 56f
        canvas.drawText("A4 / 300 dpi / Brother GDI", 240f, 430f, paint)
        canvas.drawText("192.168.1.222 : 9100", 240f, 520f, paint)
        for (i in 0 until 20) {
            canvas.drawLine(240f, 640f + i * 90, PAGE_W - 240f, 640f + i * 90, paint)
        }
        val page = fromBitmap(bitmap)
        bitmap.recycle()
        return page
    }

    fun fromText(text: String): RasterPage {
        val bitmap = Bitmap.createBitmap(PAGE_W, PAGE_H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 52f
        }
        val width = PAGE_W - 2 * MARGIN
        val layout = StaticLayout.Builder
            .obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(8f, 1f)
            .setIncludePad(false)
            .build()
        canvas.save()
        canvas.translate(MARGIN.toFloat(), MARGIN.toFloat())
        layout.draw(canvas)
        canvas.restore()
        val page = fromBitmap(bitmap)
        bitmap.recycle()
        return page
    }

    fun fromBitmap(source: Bitmap): RasterPage {
        if (source.width == PAGE_W && source.height == PAGE_H) return threshold(source)
        val scale = min(
            (PAGE_W - 2 * MARGIN).toFloat() / source.width,
            (PAGE_H - 2 * MARGIN).toFloat() / source.height
        )
        val w = maxOf(1, (source.width * scale).toInt())
        val h = maxOf(1, (source.height * scale).toInt())
        val scaled = Bitmap.createScaledBitmap(source, w, h, true)
        val pageBitmap = Bitmap.createBitmap(PAGE_W, PAGE_H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(pageBitmap)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(
            scaled,
            Rect(0, 0, w, h),
            Rect(MARGIN, MARGIN, MARGIN + w, MARGIN + h),
            Paint(Paint.ANTI_ALIAS_FLAG)
        )
        scaled.recycle()
        val page = threshold(pageBitmap)
        pageBitmap.recycle()
        return page
    }

    fun fromPdf(context: Context, uri: Uri): List<RasterPage> {
        val cr = context.contentResolver
        val fd = cr.openFileDescriptor(uri, "r") ?: return emptyList()
        val renderer = android.graphics.pdf.PdfRenderer(fd)
        val pages = ArrayList<RasterPage>()
        try {
            val count = min(renderer.pageCount, 10)
            for (i in 0 until count) {
                val page = renderer.openPage(i)
                val ratio = DPI / 72f
                val w = (page.width * ratio).toInt().coerceAtMost(PAGE_W - 2 * MARGIN)
                val h = (page.height * ratio).toInt().coerceAtMost(PAGE_H - 2 * MARGIN)
                val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, null, android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                pages.add(fromBitmap(bitmap))
                bitmap.recycle()
                page.close()
            }
        } finally {
            renderer.close()
            fd.close()
        }
        return pages
    }

    private fun threshold(bitmap: Bitmap): RasterPage {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val bytesPerLine = (PAGE_W + 7) / 8
        val lines = ArrayList<ByteArray>(PAGE_H)
        for (y in 0 until PAGE_H) {
            val line = ByteArray(bytesPerLine)
            if (y < h) {
                val row = y * w
                for (x in 0 until min(w, PAGE_W)) {
                    val c = pixels[row + x]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    val lum = (r * 299 + g * 587 + b * 114) / 1000
                    if (lum < 140) line[x shr 3] = (line[x shr 3].toInt() or (0x80 shr (x and 7))).toByte()
                }
            }
            lines.add(line)
        }
        return RasterPage(lines)
    }
}
