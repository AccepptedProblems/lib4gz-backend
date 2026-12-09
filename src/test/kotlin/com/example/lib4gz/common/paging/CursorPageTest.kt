package com.example.lib4gz.common.paging

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class CursorPageTest {
    private fun page(rows: List<Int>, limit: Int) =
        cursorPageOf(rows, limit, { "c$it" }, { "v$it" })

    @Test
    fun `fewer rows than the limit has no next page`() {
        val p = page(listOf(1, 2), 3)
        assertEquals(listOf("v1", "v2"), p.items)
        assertNull(p.nextCursor)
    }

    @Test
    fun `exactly the limit has no next page`() {
        val p = page(listOf(1, 2, 3), 3)
        assertEquals(listOf("v1", "v2", "v3"), p.items)
        assertNull(p.nextCursor)
    }

    @Test
    fun `one extra row drops it and points at the last kept row`() {
        val p = page(listOf(1, 2, 3, 4), 3)
        assertEquals(listOf("v1", "v2", "v3"), p.items)
        assertEquals("c3", p.nextCursor)
    }

    @Test
    fun `serialises nextCursor as null on the last page`() {
        val json = com.fasterxml.jackson.databind.ObjectMapper()
            .registerModule(com.fasterxml.jackson.module.kotlin.KotlinModule.Builder().build())
            .writeValueAsString(page(listOf(1), 3))
        assertEquals("""{"items":["v1"],"nextCursor":null}""", json)
    }
}
