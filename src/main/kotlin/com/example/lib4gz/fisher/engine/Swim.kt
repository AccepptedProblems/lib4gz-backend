package com.example.lib4gz.fisher.engine

import kotlin.math.ceil
import kotlin.math.sqrt

/** A point of the sea, in sea units. */
data class Point(val x: Double, val y: Double)

/**
 * One swim: the fish leaves [from] at [at] (the server's receive time of the tap) and swims straight to [to].
 * [hook] is the hook index when the tap was a hook, else null. [seq] is the room's count of taps taken, so
 * two taps of one millisecond keep the order the server took them in.
 */
data class Swim(val from: Point, val to: Point, val at: Long, val hook: Int? = null, val seq: Long = 0) {
    companion object {
        /** A fish resting at [point] from [at]: a swim of no length. */
        fun still(point: Point, at: Long) = Swim(point, point, at)
    }
}

/**
 * A swim's length in time in milliseconds, unrounded: `sqrt(dx * dx + dy * dy) * 1000 / speed`, in IEEE doubles,
 * in that order. [speed] is in sea units a second.
 */
fun durationMs(from: Point, to: Point, speed: Double): Double {
    val dx = to.x - from.x
    val dy = to.y - from.y
    return sqrt(dx * dx + dy * dy) * 1000.0 / speed
}

/** The first whole millisecond at which the fish is at its target: `at + ceil(durationMs)`. */
fun arrivesAt(swim: Swim, speed: Double): Long = swim.at + ceil(durationMs(swim.from, swim.to, speed)).toLong()

/**
 * Where the fish of [swim] is at [t]: `from` up to `at`, `to` from the arrival on, and between them
 * `from + (to - from) * ((t - at) / durationMs)` on each axis.
 */
fun positionAt(swim: Swim, t: Long, speed: Double): Point {
    if (t <= swim.at) return swim.from
    if (t >= arrivesAt(swim, speed)) return swim.to
    val k = (t - swim.at) / durationMs(swim.from, swim.to, speed)
    return Point(swim.from.x + (swim.to.x - swim.from.x) * k, swim.from.y + (swim.to.y - swim.from.y) * k)
}
