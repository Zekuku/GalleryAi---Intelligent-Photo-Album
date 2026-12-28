package com.galleryai.film

import com.galleryai.jtl.JtlXmpWriter
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class JtlFilmTagTest {
    @get:Rule val temp = TemporaryFolder()

    private val tag = FilmTag.Info(
        "jtl", "classic", """{"ev":42,"curves":[[0,10000]]}""",
        "content://media/external/images/media/17?q=a&b=1", "花 & 叶 <2>.dng", "tiff",
    )

    @Test
    fun xmpRoundTripsSourceAndSettings() {
        assertEquals(tag, FilmTag.parseXmp(FilmTag.xmpPacket(tag)))
    }

    @Test
    fun tiffAppendPreservesAllOriginalBytesExceptDirectoryPointer() {
        val original = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x002a4949).putInt(8).putShort(1)
            .putShort(273).putShort(4).putInt(1).putInt(26).putInt(0).putInt(0x12345678).array()
        val file = temp.newFile().apply { writeBytes(original) }
        val output = ByteArrayOutputStream()
        val packet = FilmTag.xmpPacket(tag).toByteArray()
        JtlXmpWriter.writeTiff(file, output, packet)
        val written = output.toByteArray()
        assertArrayEquals(original.copyOfRange(8, 30), written.copyOfRange(8, 30))
        val tiff = ByteBuffer.wrap(written).order(ByteOrder.LITTLE_ENDIAN)
        val ifd = tiff.getInt(4)
        assertEquals(2.toShort(), tiff.getShort(ifd))
        assertEquals(26, tiff.getInt(ifd + 10))
        assertEquals(700.toShort(), tiff.getShort(ifd + 14))
        val offset = tiff.getInt(ifd + 22)
        assertArrayEquals(packet, written.copyOfRange(offset, offset + packet.size))
    }
    @Test
    fun tiffRelocatesOriginalFocalLengthAndGpsFromBigEndianExif() {
        val original = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x002a4949).putInt(8).putShort(1)
            .putShort(273).putShort(4).putInt(1).putInt(26).putInt(0).putInt(0x12345678).array()
        val capture = ByteBuffer.allocate(98).order(ByteOrder.BIG_ENDIAN)
            .putShort(0x4d4d).putShort(42).putInt(8).putShort(2)
            .putShort(34665.toShort()).putShort(4).putInt(1).putInt(38)
            .putShort(34853.toShort()).putShort(4).putInt(1).putInt(56).putInt(0)
            .putShort(1).putShort(41989.toShort()).putShort(3).putInt(1).putShort(130).putShort(0).putInt(0)
            .putShort(1).putShort(2).putShort(5).putInt(3).putInt(74).putInt(0)
            .putInt(31).putInt(1).putInt(15).putInt(1).putInt(0).putInt(1).array()
        val file = temp.newFile().apply { writeBytes(original) }
        val output = ByteArrayOutputStream()
        JtlXmpWriter.writeTiff(file, output, FilmTag.xmpPacket(tag).toByteArray(), capture)
        val tiff = ByteBuffer.wrap(output.toByteArray()).order(ByteOrder.LITTLE_ENDIAN)
        val root = tiff.getInt(4)
        assertEquals(4, tiff.getShort(root).toInt()) // strip, XMP, EXIF, GPS
        assertEquals(26, tiff.getInt(root + 10))
        val exif = tiff.getInt(root + 2 + 2 * 12 + 8)
        assertEquals(130, tiff.getShort(exif + 10).toInt())
        val gps = tiff.getInt(root + 2 + 3 * 12 + 8)
        val latitude = tiff.getInt(gps + 10)
        assertEquals(listOf(31, 1, 15, 1, 0, 1), List(6) { tiff.getInt(latitude + 4 * it) })
    }

}
