package com.example.lib4gz.common.media

import com.example.lib4gz.common.media.RefusedUpload.Reason
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.awt.color.ColorSpace
import java.awt.color.ICC_Profile
import java.awt.image.BufferedImage
import java.awt.image.DataBufferByte
import java.awt.image.DataBuffer
import java.awt.image.Raster
import java.io.ByteArrayInputStream
import java.lang.management.ManagementFactory
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageTypeSpecifier
import javax.imageio.ImageWriteParam
import javax.imageio.metadata.IIOMetadata
import javax.imageio.metadata.IIOMetadataNode
import javax.imageio.stream.MemoryCacheImageOutputStream
import org.w3c.dom.Element
import kotlin.random.Random

class PhotoCheckTest {

    private val maxBytes = 3 * 1024 * 1024
    private val check = PhotoCheck(maxBytes = maxBytes, maxSide = 2560, quality = 0.85f)

    // ---- samples, built in code ----

    private fun noise(width: Int, height: Int, random: Random): BufferedImage {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until height) for (x in 0 until width) image.setRGB(x, y, random.nextInt())
        return image
    }

    private fun jpeg(image: BufferedImage, quality: Float = 0.95f, progressive: Boolean = false, fullColour: Boolean = false, restartInterval: Int = 0): ByteArray {
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val param = writer.defaultWriteParam
        if (progressive) {
            param.progressiveMode = ImageWriteParam.MODE_DEFAULT
        } else {
            param.compressionMode = ImageWriteParam.MODE_EXPLICIT
            param.compressionQuality = quality
        }
        var metadata: IIOMetadata? = null
        if (fullColour || restartInterval > 0) {
            metadata = writer.getDefaultImageMetadata(ImageTypeSpecifier(image), param)
            val tree = metadata.getAsTree(JPEG_TREE) as Element
            if (fullColour) { // 4:4:4, no colour subsampling
                val specs = tree.getElementsByTagName("componentSpec")
                for (n in 0 until specs.length) (specs.item(n) as Element).run {
                    setAttribute("HsamplingFactor", "1")
                    setAttribute("VsamplingFactor", "1")
                }
            }
            if (restartInterval > 0) { // a DRI segment, and restart markers in the scan
                val markers = tree.getElementsByTagName("markerSequence").item(0)
                markers.insertBefore(IIOMetadataNode("dri").apply { setAttribute("interval", "$restartInterval") }, markers.firstChild)
            }
            metadata.setFromTree(JPEG_TREE, tree)
        }
        val out = ByteArrayOutputStream()
        MemoryCacheImageOutputStream(out).use { stream ->
            writer.output = stream
            writer.write(null, IIOImage(image, null, metadata), param)
        }
        writer.dispose()
        return out.toByteArray()
    }

    private val JPEG_TREE = "javax_imageio_jpeg_image_1.0"

    private fun iccSegment(profile: ByteArray) = segment(0xE2, ascii("ICC_PROFILE\u0000") + bytes(1, 1) + profile)

    private fun photo(width: Int = 64, height: Int = 48, seed: Int = 1) = jpeg(noise(width, height, Random(seed)))

    private fun decode(bytes: ByteArray): BufferedImage = ImageIO.read(ByteArrayInputStream(bytes))

    private fun ascii(text: String) = text.toByteArray(StandardCharsets.US_ASCII)

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    /** A JPEG segment: marker, two length bytes counting themselves, payload. */
    private fun segment(marker: Int, payload: ByteArray): ByteArray {
        val length = payload.size + 2
        return bytes(0xFF, marker, length shr 8, length and 0xFF) + payload
    }

    private fun afterStart(jpeg: ByteArray, insert: ByteArray) = jpeg.copyOfRange(0, 2) + insert + jpeg.copyOfRange(2, jpeg.size)

    /** Offset of the first segment with this marker, walking the segments from the start. */
    private fun segmentAt(jpeg: ByteArray, marker: (Int) -> Boolean): Int {
        var i = 2
        while (i + 3 < jpeg.size) {
            assertEquals(0xFF, jpeg[i].toInt() and 0xFF)
            val m = jpeg[i + 1].toInt() and 0xFF
            if (marker(m)) return i
            i += 2 + (((jpeg[i + 2].toInt() and 0xFF) shl 8) or (jpeg[i + 3].toInt() and 0xFF))
        }
        error("no such segment")
    }

    private fun contains(haystack: ByteArray, needle: ByteArray) =
        (0..haystack.size - needle.size).any { i -> needle.indices.all { haystack[i + it] == needle[it] } }

    private fun refusal(name: String?, bytes: ByteArray): Reason = assertThrows<RefusedUpload> { check.clean(name, bytes) }.reason

    // ---- passes ----

    @Test
    fun `a real JPEG comes back as new bytes of the same size in pixels`() {
        val sent = photo(64, 48)
        val back = check.clean("a.jpg", sent)
        assertFalse(sent.contentEquals(back))
        val image = decode(back)
        assertEquals(64, image.width)
        assertEquals(48, image.height)
        assertEquals(3, image.colorModel.numComponents)
    }

    @Test
    fun `a JPEG carrying an Exif block comes back with none`() {
        val exif = ascii("Exif\u0000\u0000MM\u0000*\u0000\u0000\u0000\u0008GPS 10.7769N 106.7009E Phone X")
        val sent = afterStart(photo(), segment(0xE1, exif))
        assertTrue(contains(sent, ascii("GPS 10.7769N")))
        val back = check.clean("a.jpg", sent)
        assertFalse(contains(back, ascii("Exif")))
        assertFalse(contains(back, ascii("GPS 10.7769N")))
        assertFalse(contains(back, bytes(0xFF, 0xE1)))
    }

    @Test
    fun `a grey JPEG comes back as RGB with its grey levels kept`() {
        val grey = BufferedImage(16, 16, BufferedImage.TYPE_BYTE_GRAY)
        for (y in 0 until 16) for (x in 0 until 16) grey.raster.setSample(x, y, 0, 128)
        val image = decode(check.clean("a.jpg", jpeg(grey)))
        assertEquals(3, image.colorModel.numComponents)
        val rgb = image.getRGB(8, 8)
        for (channel in listOf(rgb shr 16, rgb shr 8, rgb)) assertTrue((channel and 0xFF) in 124..132, "grey level kept")
    }

    @Test
    fun `the side limit is inclusive`() {
        val image = decode(check.clean("a.jpg", photo(2560, 1)))
        assertEquals(2560, image.width)
        assertEquals(Reason.TOO_MANY_PIXELS, refusal("a.jpg", photo(2561, 1)))
    }

    @Test
    fun `500 JPEGs made from random-noise pictures all pass`() {
        val random = Random(20261218)
        repeat(500) { n ->
            val quality = 0.5f + random.nextFloat() * 0.5f
            val sent = jpeg(noise(160, 120, random), quality)
            // A failure here names a real finding about the marker list, not a flake.
            val back = runCatching { check.clean("IMG_$n.jpg", sent) }
            assertTrue(back.isSuccess, "picture $n (quality $quality) refused: ${back.exceptionOrNull()}")
        }
    }

    // ---- name and size ----

    @Test
    fun `every row of the name table`() {
        listOf("a.jpg", "IMG_1234.HEIC", "Screenshot 2026-12-17 at 10.30.45.png", "../../a.jpg")
            .forEach { assertTrue(FileNameRule.passes(it), it) }
        listOf("a.exe.jpg", "a.JS.png", "a.php.heic", "a.html.webp", "a.exe", "a.svg", "a.gif", "a.jpg.exe", "a", ".jpg", "", null)
            .forEach { assertFalse(FileNameRule.passes(it), "$it") }
    }

    @Test
    fun `a refused name is NAME before anything is read`() {
        val sent = photo()
        assertEquals(Reason.NAME, refusal("a.exe.jpg", sent))
        assertEquals(Reason.NAME, refusal(null, sent))
        assertEquals(Reason.NAME, refusal("a.exe", ByteArray(0)))
        assertEquals("Only photo files can be uploaded.", assertThrows<RefusedUpload> { check.clean("a.svg", sent) }.message)
    }

    @Test
    fun `empty or over the limit is TOO_LARGE`() {
        assertEquals(Reason.TOO_LARGE, refusal("a.jpg", ByteArray(0)))
        val big = photo().copyOf(maxBytes + 1)
        assertEquals(Reason.TOO_LARGE, refusal("a.jpg", big))
        assertEquals("That photo is too large.", assertThrows<RefusedUpload> { check.clean("a.jpg", big) }.message)
    }

    // ---- first bytes ----

    @Test
    fun `bytes starting MZ under the name a jpg are PROGRAM`() {
        assertEquals(Reason.PROGRAM, refusal("a.jpg", ascii("MZ") + ByteArray(200)))
    }

    @Test
    fun `other programs, archives, PDFs and script lines are PROGRAM`() {
        listOf(
            bytes(0x7F, 0x45, 0x4C, 0x46), // ELF
            bytes(0xCF, 0xFA, 0xED, 0xFE), // Mach-O
            bytes(0xCA, 0xFE, 0xBA, 0xBE),
            bytes(0x50, 0x4B, 0x03, 0x04), // zip
            bytes(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07), // rar
            bytes(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C), // 7z
            ascii("%PDF-1.7"),
            ascii("#!/bin/sh\nrm -rf /"),
        ).forEach { assertEquals(Reason.PROGRAM, refusal("a.jpg", it + ByteArray(100))) }
    }

    @Test
    fun `a real PNG under the name a jpg is NOT_JPEG`() {
        val out = ByteArrayOutputStream()
        ImageIO.write(noise(8, 8, Random(3)), "png", out)
        assertEquals(Reason.NOT_JPEG, refusal("a.jpg", out.toByteArray()))
    }

    @Test
    fun `an HTML page under the name a jpg is SCRIPT`() {
        assertEquals(Reason.SCRIPT, refusal("a.jpg", ascii("<html><body>hello</body></html>")))
    }

    @Test
    fun `text starting with a tag after a byte-order mark and blank space is SCRIPT`() {
        assertEquals(Reason.SCRIPT, refusal("a.jpg", bytes(0xEF, 0xBB, 0xBF) + ascii(" \r\n\t<svg onload=x>")))
        assertEquals(Reason.SCRIPT, refusal("a.jpg", bytes(0xFF, 0xFE) + "<svg>".toByteArray(StandardCharsets.UTF_16LE)))
        assertEquals(Reason.SCRIPT, refusal("a.jpg", bytes(0xFE, 0xFF) + "\n<?php".toByteArray(StandardCharsets.UTF_16BE)))
        assertEquals(Reason.NOT_JPEG, refusal("a.jpg", ascii("  hello <b>")))
    }

    @Test
    fun `every content refusal shows the same sentence`() {
        listOf(ascii("MZ"), ascii("<html>"), ascii("GIF89a"))
            .forEach { assertEquals("This file is not a photo. Only photos can be uploaded.", assertThrows<RefusedUpload> { check.clean("a.jpg", it) }.message) }
    }

    // ---- script markers ----

    @Test
    fun `a JPEG with a script added after its end is SCRIPT`() {
        assertEquals(Reason.SCRIPT, refusal("a.jpg", photo() + ascii("<script>alert(1)</script>")))
    }

    @Test
    fun `every marker is found in any letter case inside a JPEG`() {
        listOf("<ScRiPt src=x>", "<IFRAME src=x>", "<!DocType html>", "JavaScript:alert(1)").forEach { text ->
            val sent = afterStart(photo(), segment(0xFE, ascii(text)))
            assertEquals(Reason.SCRIPT, refusal("a.jpg", sent), text)
        }
    }

    @Test
    fun `no marker in the list is shorter than 7 characters`() {
        assertTrue(PhotoCheck.SCRIPT_MARKERS.isNotEmpty())
        PhotoCheck.SCRIPT_MARKERS.forEach { assertTrue(it.length >= 7, it) }
    }

    @Test
    fun `a marker cut by the end of the file is not a marker`() {
        assertFalse(PhotoCheck.hasScriptMarker(ascii("xx<scrip")))
        assertTrue(PhotoCheck.hasScriptMarker(ascii("xx<script")))
        assertFalse(PhotoCheck.hasScriptMarker(ByteArray(0)))
    }

    // ---- size in pixels, before any decode ----

    @Test
    fun `a JPEG whose size fields say 10000 by 10000 is TOO_MANY_PIXELS and is never decoded`() {
        val sent = photo(16, 16)
        val frame = segmentAt(sent) { it in 0xC0..0xC3 }
        for (at in listOf(frame + 5, frame + 7)) { // height, then width
            sent[at] = (10_000 shr 8).toByte()
            sent[at + 1] = (10_000 and 0xFF).toByte()
        }
        assertEquals(Reason.TOO_MANY_PIXELS, neverDecoded(sent))
    }

    // ---- decode ----

    @Test
    fun `a JPEG start followed by noise is UNREADABLE`() {
        val noise = Random(7).nextBytes(4000)
        assertEquals(Reason.UNREADABLE, refusal("a.jpg", bytes(0xFF, 0xD8, 0xFF) + noise))
    }

    @Test
    fun `real JPEG headers followed by noise are UNREADABLE`() {
        val sent = photo()
        val scan = segmentAt(sent) { it == 0xDA }
        val dataStart = scan + 2 + (((sent[scan + 2].toInt() and 0xFF) shl 8) or (sent[scan + 3].toInt() and 0xFF))
        val random = Random(8)
        // Noise without FF bytes, so no marker can turn up by chance.
        val noisy = sent.copyOfRange(0, dataStart) + ByteArray(4000) { random.nextInt(0, 0xFF).toByte() }
        assertEquals(Reason.UNREADABLE, refusal("a.jpg", noisy))
    }

    @Test
    fun `a cut-off JPEG is UNREADABLE`() {
        val sent = photo()
        assertEquals(Reason.UNREADABLE, refusal("a.jpg", sent.copyOf(sent.size / 2)))
    }

    @Test
    fun `a four-channel JPEG is UNREADABLE`() {
        val raster = Raster.createInterleavedRaster(DataBuffer.TYPE_BYTE, 16, 16, 4, null)
        for (i in 0 until 16) raster.setPixel(i, i, intArrayOf(10, 200, 30, 40))
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val out = ByteArrayOutputStream()
        MemoryCacheImageOutputStream(out).use { writer.output = it; writer.write(null, IIOImage(raster, null, null), null) }
        writer.dispose()
        assertEquals(Reason.UNREADABLE, refusal("a.jpg", out.toByteArray()))
    }

    // ---- frame and scans, before any decode ----

    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private fun allocatedDuring(block: () -> Unit): Long {
        val before = threads.currentThreadAllocatedBytes
        block()
        return threads.currentThreadAllocatedBytes - before
    }

    private fun cpuMillis(block: () -> Unit): Long {
        val before = threads.currentThreadCpuTime
        block()
        return (threads.currentThreadCpuTime - before) / 1_000_000
    }

    /** Proof of no decode: a decode first allocates the whole picture, 6.5 MB for a 2,560 px grey one; the header alone takes about 3 MB. */
    private fun neverDecoded(bytes: ByteArray): Reason {
        check.clean("a.jpg", photo()) // load the classes first
        var reason: Reason? = null
        val allocated = allocatedDuring { reason = assertThrows<RefusedUpload> { check.clean("a.jpg", bytes) }.reason }
        assertTrue(allocated < 5_000_000, "allocated $allocated bytes: decoded")
        return reason!!
    }

    private fun flat(size: Int = 2560): BufferedImage {
        val image = BufferedImage(size, size, BufferedImage.TYPE_3BYTE_BGR)
        (image.raster.dataBuffer as DataBufferByte).data.fill(0x70)
        return image
    }

    @Test
    fun `the allocation proof sees a decode`() {
        check.clean("a.jpg", photo())
        val sent = jpeg(flat())
        assertTrue(allocatedDuring { check.clean("a.jpg", sent) } > 19_000_000)
    }

    @Test
    fun `a progressive JPEG is UNREADABLE and is never decoded`() {
        val sent = jpeg(flat(), progressive = true)
        assertEquals(0xC2, sent[segmentAt(sent) { it in 0xC0..0xC3 } + 1].toInt() and 0xFF)
        assertEquals(Reason.UNREADABLE, neverDecoded(sent))
    }

    @Test
    fun `lossless and arithmetic frames are UNREADABLE and are never decoded`() {
        for (marker in listOf(0xC3, 0xC9, 0xCA, 0xCB)) {
            val sent = jpeg(flat())
            sent[segmentAt(sent) { it == 0xC0 } + 1] = marker.toByte()
            assertEquals(Reason.UNREADABLE, neverDecoded(sent), "frame %x".format(marker))
        }
    }

    @Test
    fun `an extended sequential frame passes`() {
        val sent = photo()
        sent[segmentAt(sent) { it == 0xC0 } + 1] = 0xC1.toByte()
        assertEquals(64, decode(check.clean("a.jpg", sent)).width)
    }

    @Test
    fun `a baseline JPEG with more scans than components is UNREADABLE and is never decoded`() {
        // The JDK decoder redraws the picture after each scan: 30 scans of a 2,560 px picture
        // took 0.9 s, 300 took 8.9 s, with no warning.
        val sent = jpeg(flat())
        val scan = segmentAt(sent) { it == 0xDA }
        val scanBytes = sent.copyOfRange(scan, sent.size - 2)
        val repeated = sent.copyOfRange(0, scan) + scanBytes + scanBytes + scanBytes + scanBytes + bytes(0xFF, 0xD9)
        assertEquals(Reason.UNREADABLE, neverDecoded(repeated))
    }

    @Test
    fun `a progressive file hidden behind a restart or TEM marker is UNREADABLE and is never decoded`() {
        // The second review's file: the decoder reads FF D0 and FF 01 with no length and decodes
        // the 2,080-scan file after them (70 s); a walk that read a length there landed on a fake frame.
        for (marker in listOf(0xD0, 0x01)) {
            val sent = hidden(manyScanProgressive(2), marker)
            assertEquals(Reason.UNREADABLE, neverDecoded(sent), "marker %x".format(marker))
        }
    }

    @Test
    fun `the decoder-side net alone stops a many-scan progressive file`() {
        // decode() is handed the bytes as they are, with no segment walk before it.
        for (repeats in listOf(0, 2)) {
            val sent = plain(manyScanProgressive(repeats))
            var reason: Reason? = null
            val millis = cpuMillis { reason = assertThrows<RefusedUpload> { check.decode(sent) }.reason }
            println("net alone, ${1 + 693 * (1 + repeats)} scans: $millis ms of CPU")
            assertEquals(Reason.UNREADABLE, reason)
            assertTrue(millis < 300, "took $millis ms")
        }
    }

    @Test
    fun `the decoder-side deadline aborts a decode that runs too long`() {
        val hurried = PhotoCheck(maxBytes = maxBytes, maxSide = 2560, quality = 0.85f, maxDecodeMillis = 1)
        val sent = jpeg(flat())
        assertEquals(Reason.UNREADABLE, assertThrows<RefusedUpload> { hurried.clean("a.jpg", sent) }.reason)
        assertEquals(2560, decode(check.clean("a.jpg", sent)).width)
    }

    @Test
    fun `a baseline JPEG with restart markers in its scan passes`() {
        val image = noise(256, 256, Random(9))
        val sent = jpeg(image, restartInterval = 4)
        assertTrue(contains(sent, bytes(0xFF, 0xDD)))
        assertTrue(contains(sent, bytes(0xFF, 0xD0)))
        assertEquals(256, decode(check.clean("a.jpg", sent)).width)
    }

    private fun stripped(sent: ByteArray): ByteArray {
        val copy = ByteArray(sent.size)
        val length = PhotoCheck.strip(sent, copy)
        assertTrue(length > 0, "refused by the walk")
        return copy.copyOf(length)
    }

    private fun markers(jpeg: ByteArray): List<Int> {
        val found = mutableListOf<Int>()
        var i = 2
        while (i + 3 < jpeg.size) {
            val m = jpeg[i + 1].toInt() and 0xFF
            found += m
            if (m == 0xDA) break
            i += 2 + (((jpeg[i + 2].toInt() and 0xFF) shl 8) or (jpeg[i + 3].toInt() and 0xFF))
        }
        return found
    }

    @Test
    fun `a baseline JPEG carrying a colour profile still passes, without its profile`() {
        for (space in listOf(ColorSpace.CS_sRGB, ColorSpace.CS_LINEAR_RGB)) {
            val sent = afterStart(photo(), iccSegment(ICC_Profile.getInstance(space).data))
            val back = check.clean("a.jpg", sent)
            assertEquals(64, decode(back).width)
            assertFalse(contains(back, ascii("ICC_PROFILE")))
        }
    }

    @Test
    fun `the reader gets only the JFIF and Adobe segments, the tables, the frame and the scan`() {
        val exif = segment(0xE1, ascii("Exif\u0000\u0000MM\u0000*GPS 10.7769N"))
        val xmp = segment(0xE1, ascii("http://ns.adobe.com/xap/1.0/\u0000<x:xmpmeta>creator</x:xmpmeta>"))
        val comment = segment(0xFE, ascii("a comment"))
        val profile = iccSegment(ICC_Profile.getInstance(ColorSpace.CS_sRGB).data)
        val adobe = segment(0xEE, ascii("Adobe") + bytes(0, 100, 0, 0, 0, 0, 1))
        val app15 = segment(0xEF, ascii("anything"))
        val sent = afterStart(photo(), exif + xmp + comment + profile + adobe + app15)
        val copy = stripped(sent)
        assertEquals(listOf(0xEE, 0xE0, 0xDB, 0xDB, 0xC0, 0xC4, 0xC4, 0xC4, 0xC4, 0xDA), markers(copy))
        for (gone in listOf("GPS 10.7769N", "xmpmeta", "a comment", "ICC_PROFILE", "anything")) assertFalse(contains(copy, ascii(gone)), gone)
        val back = check.clean("a.jpg", sent)
        for (gone in listOf("GPS 10.7769N", "xmpmeta", "a comment", "ICC_PROFILE", "anything", "Adobe")) assertFalse(contains(back, ascii(gone)), gone)
    }

    @Test
    fun `a JFIF segment with a thumbnail and an Adobe segment of the wrong length are left out, and the photo passes`() {
        val plain = photo()
        val jfifAt = segmentAt(plain) { it == 0xE0 }
        val jfif = plain.copyOfRange(jfifAt + 4, jfifAt + 16)
        val withThumb = segment(0xE0, jfif + bytes(2, 2) + ByteArray(12) { 0x55 }) // a 2 by 2 thumbnail
        val sent = plain.copyOfRange(0, jfifAt) + withThumb + segment(0xEE, ascii("Adobe") + ByteArray(20)) + plain.copyOfRange(jfifAt + 18, plain.size)
        assertEquals(listOf(0xDB, 0xDB, 0xC0, 0xC4, 0xC4, 0xC4, 0xC4, 0xDA), markers(stripped(sent)))
        assertEquals(64, decode(check.clean("a.jpg", sent)).width)
    }

    @Test
    fun `a canvas-like JPEG and a grey JPEG decode to the same pixels as a plain decode`() {
        val canvas = photo(320, 240)
        assertTrue(contains(canvas, ascii("JFIF")))
        val mine = check.decode(stripped(canvas))
        val plain = decode(canvas)
        assertTrue((mine.raster.dataBuffer as DataBufferByte).data.contentEquals((plain.raster.dataBuffer as DataBufferByte).data))

        val grey = BufferedImage(320, 240, BufferedImage.TYPE_BYTE_GRAY)
        val random = Random(4)
        for (y in 0 until 240) for (x in 0 until 320) grey.raster.setSample(x, y, 0, random.nextInt(256))
        val sentGrey = jpeg(grey)
        val samples = (decode(sentGrey).raster.dataBuffer as DataBufferByte).data
        val rgb = (check.toRgb(check.decode(stripped(sentGrey))).raster.dataBuffer as DataBufferByte).data
        for (n in samples.indices) for (c in 0 until 3) assertEquals(samples[n], rgb[n * 3 + c])
    }

    @Test
    fun `a JPEG carrying a crafted colour profile is answered fast and comes back without it`() {
        // The third review's profile: B2D0 and D2B0 tags that are long chains of 3x3 matrices.
        // Read by the JDK reader as sent, this file (1,000 links each) took 3.2 s of CPU in the
        // decode; 40,000 links in 2.76 MB took 28.8 s inside getWidth.
        val sent = withIcc(photo(640, 480), iccBomb(1000, 1000))
        repeat(2) { check.clean("a.jpg", photo(640, 480)) } // warm up
        var back = ByteArray(0)
        val millis = cpuMillis { back = check.clean("a.jpg", sent) }
        println("crafted profile, ${sent.size} bytes: $millis ms of CPU")
        assertTrue(millis < 300, "took $millis ms")
        assertFalse(contains(back, ascii("ICC_PROFILE")))
        assertFalse(contains(back, ascii("mpet")))
    }

    // ---- the third review's colour profile, ported from its iccbomb.py ----

    private fun withIcc(jpeg: ByteArray, profile: ByteArray): ByteArray {
        val parts = (profile.indices step 65500).map { profile.copyOfRange(it, minOf(it + 65500, profile.size)) }
        val segments = parts.withIndex().fold(ByteArray(0)) { all, (k, part) ->
            all + segment(0xE2, ascii("ICC_PROFILE\u0000") + bytes(k + 1, parts.size) + part)
        }
        return afterStart(jpeg, segments)
    }

    /** An ICC v4 RGB profile whose B2D0 and D2B0 tags are chains of [b2d0] and [d2b0] matrix elements. */
    private fun iccBomb(b2d0: Int, d2b0: Int): ByteArray {
        fun pack(build: java.io.DataOutputStream.() -> Unit): ByteArray {
            val out = ByteArrayOutputStream()
            java.io.DataOutputStream(out).build()
            return out.toByteArray()
        }
        fun matf(rotate: Boolean) = pack {
            writeBytes("matf"); writeInt(0); writeShort(3); writeShort(3)
            val perm = if (rotate) intArrayOf(1, 2, 0) else intArrayOf(2, 0, 1)
            for (r in 0 until 3) for (c in 0 until 3) writeFloat(if (perm[r] == c) 1f else 0f)
            repeat(3) { writeFloat(0f) }
        }
        fun mpet(n: Int): ByteArray {
            val elements = (0 until n).map { matf(it % 3 != 0) }
            return pack {
                writeBytes("mpet"); writeInt(0); writeShort(3); writeShort(3); writeInt(n)
                var offset = 16 + 8 * n
                for (e in elements) { writeInt(offset); writeInt(e.size); offset += e.size }
                elements.forEach { write(it) }
            }
        }
        val desc = pack { writeBytes("mluc"); writeInt(0); writeInt(1); writeInt(12); writeBytes("enUS"); writeInt(2); writeInt(28); writeChars("x") }
        val wtpt = pack { writeBytes("XYZ "); writeInt(0); writeInt(0xF6D6); writeInt(0x10000); writeInt(0xD32D) }
        val tags = listOf("desc" to desc, "wtpt" to wtpt) + (if (d2b0 > 0) listOf("D2B0" to mpet(d2b0)) else emptyList()) +
            (if (b2d0 > 0) listOf("B2D0" to mpet(b2d0)) else emptyList())
        val tableEnd = 128 + 4 + 12 * tags.size
        val data = ByteArrayOutputStream()
        val table = pack {
            writeInt(tags.size)
            for ((signature, body) in tags) {
                while ((tableEnd + data.size()) % 4 != 0) data.write(0)
                writeBytes(signature); writeInt(tableEnd + data.size()); writeInt(body.size)
                data.write(body)
            }
        }
        val size = 128 + table.size + data.size()
        val header = pack {
            writeInt(size); writeBytes("lcms"); writeInt(0x04300000); writeBytes("mntrRGB XYZ "); write(ByteArray(12))
            writeBytes("acspAPPL"); write(ByteArray(4 + 8 + 8)); writeInt(0)
            writeInt(0xF6D6); writeInt(0x10000); writeInt(0xD32D); writeBytes("lcms"); write(ByteArray(16 + 28))
        }
        require(header.size == 128)
        return header + table + data.toByteArray()
    }

    @Test
    fun `the slowest files anyone can build are answered in under a second of CPU`() {
        // The slowest file measured is a sequential file with one scan per component, noisy,
        // 4:4:4, a ROMM profile, 2.84 MB (made with jpegtran): 0.49 s of CPU. The JDK writer cannot
        // write one, so this test times the single-scan file that is next slowest, and the hidden
        // 2,080-scan file of the second review.
        val image = BufferedImage(2560, 2560, BufferedImage.TYPE_3BYTE_BGR)
        java.util.Random(11).nextBytes((image.raster.dataBuffer as DataBufferByte).data)
        val profile = iccSegment(ICC_Profile.getInstance(ColorSpace.CS_LINEAR_RGB).data)
        val noisy = afterStart(jpeg(image, 0.25f, fullColour = true), profile)
        assertTrue(noisy.size in 2_500_000..maxBytes, "size ${noisy.size}")
        val hiddenScans = hidden(manyScanProgressive(2), 0xD0)
        val craftedProfile = withIcc(jpeg(flat(640)), iccBomb(20_000, 20_000))
        assertTrue(craftedProfile.size in 2_500_000..maxBytes, "size ${craftedProfile.size}")
        repeat(3) { check.clean("a.jpg", photo(640, 480)) } // warm up
        val decoded = cpuMillis { check.clean("a.jpg", noisy) }
        val refused = cpuMillis { assertThrows<RefusedUpload> { check.clean("a.jpg", hiddenScans) } }
        val profiled = cpuMillis { check.clean("a.jpg", craftedProfile) }
        println("noisy 4:4:4 baseline with a profile, ${noisy.size} bytes: $decoded ms; hidden 2,080 scans: $refused ms; crafted profile, ${craftedProfile.size} bytes: $profiled ms (CPU)")
        assertTrue(profiled < 1000, "crafted profile took $profiled ms")
        assertTrue(decoded < 1000, "noisy took $decoded ms")
        assertTrue(refused < 1000, "hidden scans took $refused ms")
    }

    // ---- the second review's attack file, ported from its bypass.py ----

    private class Bits {
        private val out = ByteArrayOutputStream()
        private var acc = 0
        private var n = 0

        fun put(value: Int, length: Int) {
            for (i in length - 1 downTo 0) {
                acc = (acc shl 1) or ((value shr i) and 1)
                if (++n == 8) {
                    out.write(acc)
                    if (acc == 0xFF) out.write(0)
                    acc = 0
                    n = 0
                }
            }
        }

        fun flush(): ByteArray {
            while (n != 0) put(1, 1)
            return out.toByteArray()
        }
    }

    /**
     * A flat grey 2,560 px picture coded as a valid progressive file: one DC scan and 693 tiny
     * AC scans, the AC scans then repeated [repeats] times. No start or end marker.
     */
    private fun manyScanProgressive(repeats: Int): ByteArray {
        val blocks = 320 * 320
        val body = ByteArrayOutputStream()
        body.write(segment(0xDB, bytes(0) + ByteArray(64) { 1 }))
        body.write(segment(0xC2, bytes(8, 0x0A, 0x00, 0x0A, 0x00, 1, 1, 0x11, 0)))
        // DC table 0: one symbol (category 0), code 0. AC table 0: EOB12 is 01, EOB14 is 00.
        body.write(segment(0xC4, bytes(0x00, 1, *IntArray(15), 0) + bytes(0x10, 0, 2, *IntArray(14), 0xC0, 0xE0)))
        val dc = Bits()
        repeat(blocks) { dc.put(0, 1) }
        body.write(segment(0xDA, bytes(1, 1, 0x00, 0, 0, 0x00)) + dc.flush())
        fun acScan(k: Int, ah: Int, al: Int): ByteArray {
            val bits = Bits()
            var left = blocks
            while (left >= 16384) { val run = minOf(left, 32767); bits.put(0b00, 2); bits.put(run - 16384, 14); left -= run }
            while (left > 0) { val run = minOf(left, 8191); require(run >= 4096); bits.put(0b01, 2); bits.put(run - 4096, 12); left -= run }
            return segment(0xDA, bytes(1, 1, 0x00, k, k, (ah shl 4) or al)) + bits.flush()
        }
        val scans = (1..63).flatMap { k -> listOf(acScan(k, 0, 10)) + (9 downTo 0).map { al -> acScan(k, al + 1, al) } }
        repeat(1 + repeats) { scans.forEach { body.write(it) } }
        return body.toByteArray()
    }

    private fun plain(body: ByteArray) = bytes(0xFF, 0xD8) + body + bytes(0xFF, 0xD9)

    /** Start, a marker with no length, the real file, then a comment hiding a fake SOF0 and scan where a length-reading walk lands. */
    private fun hidden(body: ByteArray, noLengthMarker: Int): ByteArray {
        val head = bytes(0xFF, 0xD8, 0xFF, noLengthMarker)
        val land = 4 + (((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF))
        val comStart = head.size + body.size
        require(comStart + 4 <= land)
        val fake = segment(0xC0, bytes(8, 0, 16, 0, 16, 3, 1, 0x11, 0, 2, 0x11, 0, 3, 0x11, 0)) + bytes(0xFF, 0xDA)
        val comment = segment(0xFE, ByteArray(land - (comStart + 4)) + fake + ByteArray(8))
        return head + body + comment + bytes(0xFF, 0xD9)
    }

    @Test
    fun `a damaged JPEG is either clean or refused, never another error`() {
        val random = Random(42)
        val original = photo(48, 32)
        repeat(300) {
            val sent = original.copyOf()
            repeat(1 + random.nextInt(8)) { sent[3 + random.nextInt(sent.size - 3)] = random.nextInt(256).toByte() }
            try {
                decode(check.clean("a.jpg", sent))
            } catch (e: RefusedUpload) {
                // expected for most
            }
        }
    }
}
