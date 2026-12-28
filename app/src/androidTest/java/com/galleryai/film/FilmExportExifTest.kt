package com.galleryai.film

import android.graphics.Bitmap
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FilmExportExifTest {
    @Test
    fun jpegAndUltraHdrKeepOriginalCaptureMetadata() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val resolver = context.contentResolver
        val source = File.createTempFile("original-exif", ".jpg", context.cacheDir)
        val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
        val exported = mutableListOf<Uri>()
        try {
            source.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
            val coordinates = doubleArrayOf(31.25, 121.5)
            ExifInterface(source).apply {
                setAttribute(ExifInterface.TAG_MAKE, "realme")
                setAttribute(ExifInterface.TAG_MODEL, "realme GT 8 Pro")
                setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "5/1")
                setAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, "21")
                setLatLong(coordinates[0], coordinates[1])
                saveAttributes()
            }

            val original = Uri.fromFile(source)
            val stem = "exif-test-${System.nanoTime()}"
            exported += checkNotNull(FilmExport.saveJpeg444(context, bitmap, "$stem.jpg", exifSource = original))
            exported += checkNotNull(FilmExport.saveUltraHdr444(
                context, bitmap, ByteArray(32 * 24 * 3) { 64 }, 32, 24, "$stem-hdr.jpg", exifSource = original,
            ))
            for (uri in exported) {
                val exif = checkNotNull(resolver.openInputStream(uri)).use { ExifInterface(it) }
                assertEquals("realme GT 8 Pro", exif.getAttribute(ExifInterface.TAG_MODEL))
                assertEquals(21, exif.getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0))
                assertEquals(5.0, exif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0.0), 0.0)
                assertArrayEquals(coordinates, checkNotNull(exif.latLong), 1e-7)
                assertEquals(64, exif.getAttributeInt(ExifInterface.TAG_PIXEL_X_DIMENSION, 0))
                assertEquals(48, exif.getAttributeInt(ExifInterface.TAG_PIXEL_Y_DIMENSION, 0))
            }
        } finally {
            exported.forEach { resolver.delete(it, null, null) }
            bitmap.recycle()
            source.delete()
        }
    }
}
