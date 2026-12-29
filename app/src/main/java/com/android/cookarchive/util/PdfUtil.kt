package com.android.cookarchive.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import androidx.core.graphics.createBitmap

object PdfUtil {
    fun pdfToBitmaps(context: Context, uri: Uri): List<Bitmap> {
        val bitmaps = mutableListOf<Bitmap>()
        try {
            val contentResolver = context.contentResolver
            contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    // Render up to the first 5 pages to avoid memory issues while ensuring we capture text + images
                    val pageCount = minOf(renderer.pageCount, 5)
                    for (i in 0 until pageCount) {
                        renderer.openPage(i).use { page ->
                            val targetW = page.width * 2
                            val targetH = page.height * 2
                            val bitmap = createBitmap(targetW, targetH)
                            Canvas(bitmap).drawColor(Color.WHITE)
                            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            bitmaps.add(bitmap)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return bitmaps
    }
}
