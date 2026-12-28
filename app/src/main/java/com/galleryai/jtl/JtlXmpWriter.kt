package com.galleryai.jtl

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Adds XMP without decoding the image or rewriting its color profile. */
internal object JtlXmpWriter {
    private const val XMP_TAG = 700
    private const val TIFF_ENTRY_SIZE = 12
    private const val EXIF_IFD = 34665
    private const val GPS_IFD = 34853
    private val captureTags = setOf(271, 272, 306, EXIF_IFD, GPS_IFD) // Make, Model, DateTime, EXIF, GPS
    private val exifSignature = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII)

    fun writeJpeg(file: File, target: OutputStream, packet: ByteArray) {
        val signature = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)
        val size = 2 + signature.size + packet.size
        require(size <= 0xffff)
        val output = DataOutputStream(target)
        DataInputStream(file.inputStream().buffered()).use { input ->
            check(input.readUnsignedShort() == 0xffd8) { "无效的 JPEG 成片。" }
            output.writeShort(0xffd8)
            var marker = input.readUnsignedShort()
            while (marker == 0xffe0) {
                // Keep JFIF APP0 immediately after the start marker.
                val length = input.readUnsignedShort()
                check(length >= 2)
                val payload = ByteArray(length - 2).also(input::readFully)
                output.writeShort(marker)
                output.writeShort(length)
                output.write(payload)
                marker = input.readUnsignedShort()
            }
            output.writeShort(0xffe1)
            output.writeShort(size)
            output.write(signature)
            output.write(packet)
            output.writeShort(marker)
            input.copyTo(output)
        }
    }

    fun readExifTiff(jpeg: File): ByteArray? {
        DataInputStream(jpeg.inputStream().buffered()).use { input ->
            check(input.readUnsignedShort() == 0xffd8)
            while (true) {
                val marker = input.readUnsignedShort()
                if (marker == 0xffda || marker == 0xffd9) return null
                val count = input.readUnsignedShort() - 2
                check(count >= 0)
                val value = ByteArray(count).also(input::readFully)
                if (marker == 0xffe1 && value.size >= exifSignature.size &&
                    value.copyOfRange(0, exifSignature.size).contentEquals(exifSignature)
                ) return value.copyOfRange(exifSignature.size, value.size)
            }
        }
    }

    fun writeTiff(file: File, target: OutputStream, packet: ByteArray, captureExif: ByteArray? = null) {
        val length = file.length()
        val xmpOffset = (length + 1) and -2L
        val suffix = TiffAppend(xmpOffset)
        require(packet.size > 4)
        val xmpEntry = entry(XMP_TAG, 1, packet.size, suffix.append(packet))
        val captureEntries = captureExif?.let { suffix.relocateCapture(it) }.orEmpty()
        val replaced = captureEntries.mapTo(mutableSetOf(XMP_TAG), ::tag)
        val header = ByteArray(8)
        val entries = mutableListOf<ByteArray>()
        val nextDirectory = ByteArray(4)
        RandomAccessFile(file, "r").use { input ->
            input.readFully(header)
            val tiff = littleEndian(header)
            check(tiff.getInt(0) == 0x002a4949) { "无效的 TIFF 成片。" }
            val offset = tiff.getInt(4).toLong() and 0xffffffffL
            check(offset in 8..(length - 6))
            input.seek(offset)
            val count = java.lang.Short.reverseBytes(input.readShort()).toInt() and 0xffff
            check(count in 1..65534 && offset + 6L + count * TIFF_ENTRY_SIZE <= length)
            repeat(count) {
                val field = ByteArray(TIFF_ENTRY_SIZE).also(input::readFully)
                if (tag(field) !in replaced) entries += field
            }
            input.readFully(nextDirectory)
            entries += xmpEntry
            entries += captureEntries
            tiff.putInt(4, suffix.append(directory(entries, nextDirectory)))
        }

        // Keep every existing pixel strip, color profile and DNG offset valid.
        target.write(header)
        DataInputStream(file.inputStream().buffered()).use { input ->
            input.readFully(ByteArray(header.size))
            input.copyTo(target)
        }
        if (length != xmpOffset) target.write(0)
        suffix.writeTo(target)
    }

    private fun littleEndian(bytes: ByteArray) = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    private fun tag(field: ByteArray) = littleEndian(field).getShort(0).toInt() and 0xffff

    private fun entry(tag: Int, type: Int, count: Int, offset: Int = 0): ByteArray =
        littleEndian(ByteArray(TIFF_ENTRY_SIZE)).putShort(tag.toShort()).putShort(type.toShort())
            .putInt(count).putInt(offset).array()

    private fun directory(fields: List<ByteArray>, next: ByteArray = ByteArray(4)): ByteArray {
        require(fields.size <= 65535)
        val buffer = littleEndian(ByteArray(2 + fields.size * TIFF_ENTRY_SIZE + 4))
        buffer.putShort(fields.size.toShort())
        fields.sortedBy(::tag).forEach { buffer.put(it) }
        return buffer.put(next).array()
    }

    private class TiffAppend(private val base: Long) : ByteArrayOutputStream() {
        fun append(bytes: ByteArray): Int {
            if (size() % 2 != 0) write(0)
            val offset = base + size()
            require(offset + bytes.size <= 0xffffffffL)
            write(bytes)
            return offset.toInt()
        }

        fun relocateCapture(bytes: ByteArray): List<ByteArray> {
            val source = ByteBuffer.wrap(bytes).order(when {
                bytes.take(2) == listOf(0x49.toByte(), 0x49.toByte()) -> ByteOrder.LITTLE_ENDIAN
                bytes.take(2) == listOf(0x4d.toByte(), 0x4d.toByte()) -> ByteOrder.BIG_ENDIAN
                else -> error("无效的 EXIF 字节序。")
            })
            check(source.getShort(2).toInt() == 42)
            val fields = readFields(source, source.getInt(4))
            return fields.mapNotNull { at ->
                val id = source.getShort(at).toInt() and 0xffff
                when (id) {
                    EXIF_IFD, GPS_IFD -> {
                        val child = readFields(source, source.getInt(at + 8))
                            .filter { (source.getShort(it).toInt() and 0xffff) != 40965 } // Interop pointer
                            .map { relocateValue(source, it) }
                        entry(id, 4, 1, append(directory(child)))
                    }
                    in captureTags -> relocateValue(source, at)
                    else -> null
                }
            }
        }

        private fun readFields(source: ByteBuffer, offset: Int): List<Int> {
            require(offset in 8..(source.limit() - 6))
            val count = source.getShort(offset).toInt() and 0xffff
            require(offset + 6 + count * TIFF_ENTRY_SIZE <= source.limit())
            return List(count) { offset + 2 + it * TIFF_ENTRY_SIZE }
        }

        private fun relocateValue(source: ByteBuffer, at: Int): ByteArray {
            val id = source.getShort(at).toInt() and 0xffff
            val type = source.getShort(at + 2).toInt() and 0xffff
            val count = source.getInt(at + 4)
            val bytesPerValue = when (type) {
                1, 2, 6, 7 -> 1
                3, 8 -> 2
                4, 9, 11 -> 4
                5, 10, 12 -> 8
                else -> error("不支持的 EXIF 类型 $type。")
            }
            require(count in 1..(source.limit() / bytesPerValue))
            val length = count * bytesPerValue
            val valueOffset = if (length <= 4) at + 8 else source.getInt(at + 8)
            require(valueOffset in 0..(source.limit() - length))
            val payload = source.array().copyOfRange(valueOffset, valueOffset + length)
            val wordSize = if (type == 5 || type == 10) 4 else bytesPerValue
            if (wordSize > 1 && source.order() == ByteOrder.BIG_ENDIAN) {
                for (i in payload.indices step wordSize) payload.reverse(i, i + wordSize)
            }
            return if (length <= 4) entry(id, type, count).also { payload.copyInto(it, 8) }
            else entry(id, type, count, append(payload))
        }
    }
}
