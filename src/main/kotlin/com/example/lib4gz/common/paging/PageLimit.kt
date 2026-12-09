package com.example.lib4gz.common.paging

object PageLimit {
    const val DEFAULT = 20
    const val MAX = 100

    /** Takes the raw query text so a non-numeric `limit` never becomes a 500. */
    fun of(raw: String?): Int {
        val text = raw?.trim()
        if (text.isNullOrEmpty()) return DEFAULT
        val big = text.toBigIntegerOrNull() ?: return DEFAULT
        return big.coerceIn(1.toBigInteger(), MAX.toBigInteger()).toInt()
    }
}
