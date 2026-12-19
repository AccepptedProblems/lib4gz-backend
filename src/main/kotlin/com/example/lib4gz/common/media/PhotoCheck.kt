package com.example.lib4gz.common.media

import java.awt.color.ColorSpace
import java.awt.image.BufferedImage
import java.awt.image.DataBufferByte
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageReader
import javax.imageio.ImageWriteParam
import javax.imageio.ImageWriter
import javax.imageio.event.IIOReadUpdateListener
import javax.imageio.spi.IIORegistry
import javax.imageio.spi.ImageReaderSpi
import javax.imageio.spi.ImageWriterSpi
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream

/**
 * Proves an upload is a clean photo and returns a new JPEG drawn from its pixels alone.
 * The checks run in a fixed order and stop at the first failure; see `CLAUDE.md` beside this file.
 * Safe to share between threads: every call makes its own reader and writer.
 */
class PhotoCheck(
    private val maxBytes: Int,
    private val maxSide: Int,
    private val quality: Float,
    private val maxDecodeMillis: Long = 2_000,
) {
    init {
        require(maxBytes > 0 && maxSide > 0 && quality > 0f && quality <= 1f && maxDecodeMillis > 0)
    }

    fun clean(originalName: String?, bytes: ByteArray): ByteArray {
        if (!FileNameRule.passes(originalName)) throw RefusedUpload(RefusedUpload.Reason.NAME)
        if (bytes.isEmpty() || bytes.size > maxBytes) throw RefusedUpload(RefusedUpload.Reason.TOO_LARGE)
        if (!startsWith(bytes, JPEG_START)) throw RefusedUpload(notJpegReason(bytes))
        if (hasScriptMarker(bytes)) throw RefusedUpload(RefusedUpload.Reason.SCRIPT)
        // The JDK reader never sees the upload: reading even a header builds a colour transform
        // from an embedded profile, and a crafted one held a check 28.8 s inside getWidth.
        val copy = ByteArray(bytes.size)
        val length = strip(bytes, copy)
        if (length < 0) throw RefusedUpload(RefusedUpload.Reason.UNREADABLE)
        return try {
            encode(toRgb(decode(copy, length)))
        } catch (e: RefusedUpload) {
            throw e
        } catch (e: Exception) {
            throw RefusedUpload(RefusedUpload.Reason.UNREADABLE, e)
        }
    }

    /** Decodes the stripped copy, its first [length] bytes. The net below holds whatever the bytes are. */
    internal fun decode(bytes: ByteArray, length: Int = bytes.size): BufferedImage {
        val reader = READER.createReaderInstance() as ImageReader
        try {
            MemoryCacheImageInputStream(ByteArrayInputStream(bytes, 0, length)).use { input ->
                reader.setInput(input, true, true)
                val width = reader.getWidth(0)
                val height = reader.getHeight(0)
                if (width !in 1..maxSide || height !in 1..maxSide) throw RefusedUpload(RefusedUpload.Reason.TOO_MANY_PIXELS)
                // The net: the decoder's own count of passes and a deadline, whatever the walk saw.
                // A warning means corrupt data the decoder papered over (grey fill, garbage).
                val components = reader.getRawImageType(0)?.numBands ?: 4
                val deadline = System.nanoTime() + maxDecodeMillis * 1_000_000
                var warned = false
                var aborted = false
                fun stop() {
                    if (!aborted) reader.abort()
                    aborted = true
                }
                reader.addIIOReadWarningListener { _, _ -> warned = true }
                reader.addIIOReadUpdateListener(object : IIOReadUpdateListener {
                    override fun passStarted(source: ImageReader, theImage: BufferedImage, pass: Int, minPass: Int, maxPass: Int, minX: Int, minY: Int, periodX: Int, periodY: Int, bands: IntArray?) {
                        if (pass >= components || System.nanoTime() > deadline) stop()
                    }

                    override fun imageUpdate(source: ImageReader, theImage: BufferedImage, minX: Int, minY: Int, width: Int, height: Int, periodX: Int, periodY: Int, bands: IntArray?) {
                        if (System.nanoTime() > deadline) stop()
                    }

                    override fun passComplete(source: ImageReader, theImage: BufferedImage) {}
                    override fun thumbnailPassStarted(source: ImageReader, theThumbnail: BufferedImage, pass: Int, minPass: Int, maxPass: Int, minX: Int, minY: Int, periodX: Int, periodY: Int, bands: IntArray?) {}
                    override fun thumbnailUpdate(source: ImageReader, theThumbnail: BufferedImage, minX: Int, minY: Int, width: Int, height: Int, periodX: Int, periodY: Int, bands: IntArray?) {}
                    override fun thumbnailPassComplete(source: ImageReader, theThumbnail: BufferedImage) {}
                })
                // Without this cap an aborted decode still runs every remaining scan; with it,
                // the decoder stops by itself after one pass more than the frame has components.
                val param = reader.defaultReadParam
                param.setSourceProgressivePasses(0, components + 1)
                val image = reader.read(0, param) ?: throw RefusedUpload(RefusedUpload.Reason.UNREADABLE)
                if (warned || aborted || image.width != width || image.height != height) throw RefusedUpload(RefusedUpload.Reason.UNREADABLE)
                return image
            }
        } finally {
            reader.dispose()
        }
    }

    /** Plain 3-channel RGB, or refused: CMYK, YCCK and every other space are not converted. */
    internal fun toRgb(image: BufferedImage): BufferedImage {
        if (image.type == BufferedImage.TYPE_3BYTE_BGR) return image
        val model = image.colorModel
        val space = model.colorSpace.type
        // Grey samples are copied as they are: getRGB would treat them as linear and brighten them.
        val grey = space == ColorSpace.TYPE_GRAY && model.numComponents == 1 && model.getComponentSize(0) == 8
        if (!grey && space != ColorSpace.TYPE_RGB) throw RefusedUpload(RefusedUpload.Reason.UNREADABLE)
        val width = image.width
        val out = BufferedImage(width, image.height, BufferedImage.TYPE_3BYTE_BGR)
        val pixels = (out.raster.dataBuffer as DataBufferByte).data // blue, green, red
        val row = IntArray(width)
        for (y in 0 until image.height) {
            if (grey) {
                image.raster.getSamples(0, y, width, 1, 0, row)
                for (x in row.indices) row[x] = row[x] * 0x010101
            } else {
                image.getRGB(0, y, width, 1, row, 0, width)
                if (model.hasAlpha()) for (x in row.indices) row[x] = overWhite(row[x])
            }
            var at = y * width * 3
            for (rgb in row) {
                pixels[at++] = rgb.toByte()
                pixels[at++] = (rgb shr 8).toByte()
                pixels[at++] = (rgb shr 16).toByte()
            }
        }
        return out
    }

    /** No metadata and no thumbnail: nothing of the sent file's bytes reaches the output. */
    private fun encode(image: BufferedImage): ByteArray {
        val writer = WRITER.createWriterInstance() as ImageWriter
        val buffer = ByteArrayOutputStream()
        try {
            MemoryCacheImageOutputStream(buffer).use { output ->
                writer.output = output
                val param = writer.defaultWriteParam
                param.compressionMode = ImageWriteParam.MODE_EXPLICIT
                param.compressionQuality = quality
                writer.write(null, IIOImage(image, null, null), param)
            }
        } finally {
            writer.dispose()
        }
        return buffer.toByteArray()
    }

    companion object {
        /** Each at least 7 characters long, lower case. See `CLAUDE.md` for why. */
        internal val SCRIPT_MARKERS = listOf("<script", "<iframe", "<!doctype", "javascript:")

        private val MARKER_BYTES = SCRIPT_MARKERS.map { it.toByteArray(Charsets.US_ASCII) }

        private val JPEG_START = intArrayOf(0xFF, 0xD8, 0xFF)

        /** Blank space, and the zero bytes of UTF-16 text. */
        private val BLANK = setOf(0x00, 0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x20)

        private val PROGRAM_STARTS = listOf(
            intArrayOf(0x4D, 0x5A), // MZ: Windows program
            intArrayOf(0x7F, 0x45, 0x4C, 0x46), // ELF: Linux program
            intArrayOf(0xFE, 0xED, 0xFA, 0xCE), // Mach-O, Mac program, both byte orders, 32 and 64 bit
            intArrayOf(0xFE, 0xED, 0xFA, 0xCF),
            intArrayOf(0xCE, 0xFA, 0xED, 0xFE),
            intArrayOf(0xCF, 0xFA, 0xED, 0xFE),
            intArrayOf(0xCA, 0xFE, 0xBA, 0xBE), // Mac universal program, Java class
            intArrayOf(0x78, 0x61, 0x72, 0x21), // xar!: Mac installer package
            intArrayOf(0x50, 0x4B, 0x03, 0x04), // zip, and jar, apk, docx inside it
            intArrayOf(0x50, 0x4B, 0x05, 0x06),
            intArrayOf(0x50, 0x4B, 0x07, 0x08),
            intArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07), // rar
            intArrayOf(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C), // 7z
            intArrayOf(0x25, 0x50, 0x44, 0x46), // %PDF
            intArrayOf(0x23, 0x21), // #! script line
        )

        private val READER: ImageReaderSpi = jdkProvider(ImageReaderSpi::class.java, "com.sun.imageio.plugins.jpeg.JPEGImageReaderSpi")
        private val WRITER: ImageWriterSpi = jdkProvider(ImageWriterSpi::class.java, "com.sun.imageio.plugins.jpeg.JPEGImageWriterSpi")

        init {
            ImageIO.setUseCache(false)
        }

        /** The JDK's own JPEG codec, never one a library registered. */
        private fun <T : Any> jdkProvider(type: Class<T>, className: String): T =
            IIORegistry.getDefaultInstance().getServiceProviders(type, false).asSequence()
                .firstOrNull { it.javaClass.name == className }
                ?: throw IllegalStateException("The JDK's JPEG codec $className is missing")

        private fun unsigned(b: Byte) = b.toInt() and 0xFF

        private fun startsWith(bytes: ByteArray, start: IntArray, at: Int = 0): Boolean =
            bytes.size - at >= start.size && start.indices.all { unsigned(bytes[at + it]) == start[it] }

        private fun notJpegReason(bytes: ByteArray): RefusedUpload.Reason {
            if (PROGRAM_STARTS.any { startsWith(bytes, it) }) return RefusedUpload.Reason.PROGRAM
            var i = when {
                startsWith(bytes, intArrayOf(0xEF, 0xBB, 0xBF)) -> 3 // UTF-8 byte-order mark
                startsWith(bytes, intArrayOf(0xFE, 0xFF)) || startsWith(bytes, intArrayOf(0xFF, 0xFE)) -> 2 // UTF-16
                else -> 0
            }
            while (i < bytes.size && unsigned(bytes[i]) in BLANK) i++
            return if (i < bytes.size && bytes[i] == '<'.code.toByte()) RefusedUpload.Reason.SCRIPT else RefusedUpload.Reason.NOT_JPEG
        }

        private fun lower(b: Byte): Int {
            val v = unsigned(b)
            return if (v in 0x41..0x5A) v + 0x20 else v
        }

        /** One pass over the raw bytes, ASCII letter case ignored. No copy, no regex. */
        internal fun hasScriptMarker(bytes: ByteArray): Boolean {
            for (i in bytes.indices) {
                val first = lower(bytes[i])
                for (marker in MARKER_BYTES) {
                    if (marker[0].toInt() != first || bytes.size - i < marker.size) continue
                    var k = 1
                    while (k < marker.size && lower(bytes[i + k]) == marker[k].toInt()) k++
                    if (k == marker.size) return true
                }
            }
            return false
        }

        /**
         * The segment walk. Judges the upload and, in the same pass, writes into [copy] what the
         * reader gets: the start marker, a plain JFIF (APP0) and Adobe (APP14) segment, the tables
         * (DQT, DHT, DRI), the frame, and everything from the first scan on. Every other APP
         * segment (colour profile, Exif, XMP) and every comment is left out, so the picture is
         * read as plain sRGB. Returns the copy's length, or -1 when the file is refused:
         * - a frame other than baseline or extended sequential (SOF0, SOF1), or a second frame.
         *   The JDK decoder redraws the whole picture after every scan of a multi-scan file;
         * - more scans than the frame has components, counted to the end of the file;
         * - before the first scan, a marker the decoder does not read with a length (a restart
         *   or TEM marker), so this walk and the decoder never read one file two ways;
         * - a segment that is malformed or runs past the end, or no scan at all.
         */
        internal fun strip(bytes: ByteArray, copy: ByteArray): Int {
            copy[0] = bytes[0]
            copy[1] = bytes[1]
            var size = 2
            var i = 2
            var frame = -1
            var components = 0
            while (i + 3 < bytes.size) {
                if (unsigned(bytes[i]) != 0xFF) return -1
                val marker = unsigned(bytes[i + 1])
                if (marker == 0xFF) { i++; continue } // fill byte
                if (marker == 0xDA) {
                    if (frame < 0 || countScans(bytes, i) > components) return -1
                    bytes.copyInto(copy, size, i, bytes.size)
                    return size + bytes.size - i
                }
                if (marker !in LENGTH_MARKERS) return -1
                val length = (unsigned(bytes[i + 2]) shl 8) or unsigned(bytes[i + 3])
                if (length < 2 || i + 2 + length > bytes.size) return -1
                if (marker == 0xC0 || marker == 0xC1) {
                    if (frame >= 0 || length < 8) return -1
                    frame = marker
                    components = unsigned(bytes[i + 9])
                }
                val kept = when (marker) {
                    0xE0 -> length == 16 && startsWith(bytes, JFIF, i + 4) // no thumbnail
                    0xEE -> length == 14 && startsWith(bytes, ADOBE, i + 4)
                    in 0xE1..0xEF, 0xFE -> false
                    else -> true // DQT, DHT, DRI, the frame
                }
                if (kept) {
                    bytes.copyInto(copy, size, i, i + 2 + length)
                    size += 2 + length
                }
                i += 2 + length
            }
            return -1
        }

        /** APP0-APP15, COM, DQT, DHT, DRI, SOF0, SOF1: the markers allowed before the first scan. */
        private val LENGTH_MARKERS = (0xE0..0xEF).toSet() + setOf(0xFE, 0xDB, 0xC4, 0xDD, 0xC0, 0xC1)

        private val JFIF = "JFIF\u0000".map { it.code }.toIntArray()
        private val ADOBE = "Adobe".map { it.code }.toIntArray()

        /** Start-of-scan markers from [from] on. Entropy-coded data stuffs every FF, so none hides there. */
        private fun countScans(bytes: ByteArray, from: Int): Int {
            var n = 0
            for (i in from until bytes.size - 1) {
                if (unsigned(bytes[i]) == 0xFF && unsigned(bytes[i + 1]) == 0xDA) n++
            }
            return n
        }

        /** Flattens a pixel with alpha onto white. */
        private fun overWhite(argb: Int): Int {
            val a = argb ushr 24
            if (a == 0xFF) return argb
            fun mix(c: Int) = (c * a + 0xFF * (0xFF - a)) / 0xFF
            val r = mix((argb shr 16) and 0xFF)
            val g = mix((argb shr 8) and 0xFF)
            val b = mix(argb and 0xFF)
            return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
}
