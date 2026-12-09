package com.example.lib4gz.common.paging

data class CursorPage<T>(val items: List<T>, val nextCursor: String?)

/** [rows] holds at most `limit + 1` rows; the extra one only says a next page exists. */
fun <R, T> cursorPageOf(
    rows: List<R>,
    limit: Int,
    cursorOf: (R) -> String,
    map: (R) -> T,
): CursorPage<T> {
    if (rows.size <= limit) return CursorPage(rows.map(map), null)
    val kept = rows.take(limit)
    return CursorPage(kept.map(map), cursorOf(kept.last()))
}
