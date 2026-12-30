package com.example.lib4gz.common.utils

private const val SEARCH_MAX_LENGTH = 100

/**
 * The search text as a LIKE pattern escaped with `!`, or null for no search. NUL characters are
 * removed first (Postgres refuses them in a parameter), then it is trimmed and cut to its first
 * [SEARCH_MAX_LENGTH] characters rather than refused.
 */
fun searchPattern(raw: String?): String? {
    var text = raw?.replace("\u0000", "")?.trim().orEmpty().take(SEARCH_MAX_LENGTH)
    if (text.isNotEmpty() && text.last().isHighSurrogate()) text = text.dropLast(1)
    if (text.isEmpty()) return null
    val escaped = text.replace("!", "!!").replace("%", "!%").replace("_", "!_")
    return "%$escaped%"
}
