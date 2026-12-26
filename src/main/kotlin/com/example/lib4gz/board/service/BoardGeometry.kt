package com.example.lib4gz.board.service

import kotlin.math.abs
import kotlin.random.Random

/**
 * Where a note may lie. A note is named by its centre, in whole points of a board that has one size on
 * every screen. The web app keeps the same numbers.
 */
object BoardGeometry {
    const val WIDTH = 2000
    const val HEIGHT = 1500
    const val NOTE_SIZE = 240

    /** The least distance between the sides of two notes, both taken as straight squares. */
    const val GAP = 20

    private const val HALF_NOTE = NOTE_SIZE / 2
    private const val APART = NOTE_SIZE + GAP
    private const val MAX_TILT_TENTHS = 40

    /** The whole untilted note lies on the board. */
    fun isOnBoard(x: Int, y: Int): Boolean =
        x in HALF_NOTE..WIDTH - HALF_NOTE && y in HALF_NOTE..HEIGHT - HALF_NOTE

    /** Both centres are on the board. */
    fun areApart(x1: Int, y1: Int, x2: Int, y2: Int): Boolean = abs(x1 - x2) >= APART || abs(y1 - y2) >= APART

    /** From -4.0 to +4.0 degrees in steps of 0.1. Any more, and the corners of two notes could cross in the gap. */
    fun drawTilt(): Double = Random.nextInt(-MAX_TILT_TENTHS, MAX_TILT_TENTHS + 1) / 10.0
}
