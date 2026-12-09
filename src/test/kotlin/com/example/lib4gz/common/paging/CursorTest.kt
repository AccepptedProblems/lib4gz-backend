package com.example.lib4gz.common.paging

import com.example.lib4gz.common.exception.BadRequestException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.Base64

class CursorTest {
    private fun b64(s: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())

    @Test
    fun `round trips a long and an id`() {
        val raw = Cursor.encode(1_700_000_000_123L, "enr_abc")
        assertEquals(listOf("1700000000123", "enr_abc"), Cursor.decode(raw, 2))
    }

    @Test
    fun `round trips three parts and awkward text`() {
        val parts = listOf("a.b|c,d", " spaced ", "Nguyễn Văn Á 😀", "", "x=y/z+1")
        val raw = Cursor.encode(*parts.toTypedArray())
        assertEquals(parts, Cursor.decode(raw, parts.size))
        assertEquals(listOf("1", "2", "three"), Cursor.decode(Cursor.encode(1, 2L, "three"), 3))
    }

    @Test
    fun `encoded text is url safe`() {
        val raw = Cursor.encode("???>>>~~~", "￿")
        assert(raw.all { it.isLetterOrDigit() || it == '-' || it == '_' }) { raw }
    }

    @Test
    fun `null and blank mean the first page`() {
        assertNull(Cursor.decode(null, 2))
        assertNull(Cursor.decode("", 2))
        assertNull(Cursor.decode("   ", 2))
    }

    @Test
    fun `malformed cursors are a bad request`() {
        val bad = listOf(
            "not a cursor!!",
            "@@@@",
            b64("plain text no structure"),
            b64("!!!.???"),
            Cursor.encode("only one"),
            Cursor.encode("a", "b", "c"),
            Cursor.encode(1L, "enr_\u0000"),
            Cursor.encode("\u0000", "enr_1"),
            Cursor.encode(1L, "\u0000"),
            b64(b64("1") + "." + b64("a\u0000b")),
        )
        bad.forEach { raw ->
            val e = assertThrows(BadRequestException::class.java, { Cursor.decode(raw, 2) }, raw)
            assertEquals("This page link is no longer valid. Go back to the first page.", e.message)
        }
    }

    @Test
    fun `number helpers reject text`() {
        assertEquals(42L, Cursor.long("42"))
        assertEquals(7, Cursor.int("7"))
        assertThrows(BadRequestException::class.java) { Cursor.long("abc") }
        assertThrows(BadRequestException::class.java) { Cursor.int("1.5") }
        assertThrows(BadRequestException::class.java) { Cursor.int("99999999999") }
    }
}
