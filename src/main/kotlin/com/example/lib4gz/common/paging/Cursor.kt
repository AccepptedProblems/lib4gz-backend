package com.example.lib4gz.common.paging

import com.example.lib4gz.common.exception.BadRequestException
import java.util.Base64

/** Opaque next-page marker: each part base64url-encoded, joined with `.`, then encoded again. */
object Cursor {
    private val enc = Base64.getUrlEncoder().withoutPadding()
    private val dec = Base64.getUrlDecoder()
    private const val INVALID = "This page link is no longer valid. Go back to the first page."

    fun encode(vararg parts: Any): String {
        val joined = parts.joinToString(".") { enc.encodeToString(it.toString().toByteArray(Charsets.UTF_8)) }
        return enc.encodeToString(joined.toByteArray(Charsets.UTF_8))
    }

    fun decode(raw: String?, parts: Int): List<String>? {
        if (raw.isNullOrBlank()) return null
        try {
            val joined = String(dec.decode(raw.trim()), Charsets.UTF_8)
            val list = joined.split(".").map { String(dec.decode(it), Charsets.UTF_8) }
            // Postgres refuses a NUL in a text parameter: such a part would be a 500, not a 400.
            if (list.size == parts && list.none { it.contains('\u0000') }) return list
        } catch (e: IllegalArgumentException) {
            // falls through to the error below
        }
        throw BadRequestException(INVALID)
    }

    fun long(part: String): Long = part.toLongOrNull() ?: throw BadRequestException(INVALID)

    fun int(part: String): Int = part.toIntOrNull() ?: throw BadRequestException(INVALID)
}
