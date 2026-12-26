package com.example.lib4gz.board.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** The web app checks its own copy of these rules with the same cases. */
class BoardGeometryTest {

    @ParameterizedTest
    @CsvSource(
        "120, 120, true", "1880, 120, true", "120, 1380, true", "1880, 1380, true", "1000, 750, true",
        "119, 750, false", "1881, 750, false", "1000, 119, false", "1000, 1381, false",
        "0, 0, false", "-120, 750, false", "2147483647, 750, false", "1000, -2147483648, false"
    )
    fun `a note lies fully on the board`(x: Int, y: Int, on: Boolean) =
        assertEquals(on, BoardGeometry.isOnBoard(x, y))

    @ParameterizedTest
    @CsvSource(
        "0, 0, false",
        "260, 0, true", "259, 0, false", "-260, 0, true", "-259, 0, false",
        "0, 260, true", "0, 259, false", "0, -260, true", "0, -259, false",
        "259, 259, false", "260, 259, true", "259, 260, true", "-260, 259, true", "259, -260, true"
    )
    fun `two notes are apart from 260 points on either axis`(dx: Int, dy: Int, apart: Boolean) {
        assertEquals(apart, BoardGeometry.areApart(1000, 750, 1000 + dx, 750 + dy))
        assertEquals(apart, BoardGeometry.areApart(1000 + dx, 750 + dy, 1000, 750))
    }

    @Test
    fun `a tilt is one of the 81 tenths from -4 to 4 degrees`() {
        val allowed = (-40..40).map { it / 10.0 }.toSet()
        val drawn = List(20_000) { BoardGeometry.drawTilt() }.toSet()
        assertTrue(allowed.containsAll(drawn), "$drawn")
        assertTrue(drawn.containsAll(listOf(-4.0, 4.0)), "both ends are drawn")
    }
}
