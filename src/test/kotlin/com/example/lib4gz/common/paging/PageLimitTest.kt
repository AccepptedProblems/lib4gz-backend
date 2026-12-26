package com.example.lib4gz.common.paging

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class PageLimitTest {
    @Test
    fun `clamps the raw limit`() {
        val cases = mapOf(
            null to 20, "" to 20, "  " to 20, "abc" to 20, "1.5" to 20,
            "0" to 1, "-5" to 1, "1" to 1, "20" to 20, " 7 " to 7,
            "100" to 100, "101" to 100, "99999999999" to 100,
            "-99999999999" to 1,
        )
        cases.forEach { (raw, want) -> assertEquals(want, PageLimit.of(raw), "limit=$raw") }
    }

    @Test
    fun `an endpoint's own default stands in for a missing or bad limit only`() {
        listOf(null, "", "abc").forEach { assertEquals(50, PageLimit.of(it, 50)) }
        assertEquals(7, PageLimit.of("7", 50))
        assertEquals(PageLimit.MAX, PageLimit.of("1000", 50))
    }
}
