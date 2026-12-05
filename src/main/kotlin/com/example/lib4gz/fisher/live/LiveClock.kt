package com.example.lib4gz.fisher.live

/**
 * The rooms' clock: milliseconds since 1970 that never go backwards. It reads the wall clock once, at boot, and
 * counts on with `System.nanoTime` from there, so a wall-clock step changes nothing. The JVM's scheduled
 * executors count on the same source, so a wake armed with [nanosUntil] never fires before [now] reaches it.
 */
class LiveClock {
    private val wall0 = System.currentTimeMillis()
    private val nano0 = System.nanoTime()

    fun now(): Long = wall0 + (System.nanoTime() - nano0) / NANOS_PER_MS

    /** How long from now until [now] first reaches [at], in nanoseconds; zero or less when it has. */
    fun nanosUntil(at: Long): Long = nano0 + (at - wall0) * NANOS_PER_MS - System.nanoTime()

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
    }
}
