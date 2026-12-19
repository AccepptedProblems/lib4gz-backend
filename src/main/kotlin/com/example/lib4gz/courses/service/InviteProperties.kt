package com.example.lib4gz.courses.service

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * `application.invite`: how long a course's invite link lives after a teacher last copied it.
 * [ttlDays] null (the variable unset or blank) is forever.
 */
@ConfigurationProperties("application.invite")
class InviteProperties(
    val ttlDays: Int? = null
) {
    init {
        require(ttlDays == null || ttlDays > 0) { "application.invite.ttl-days must be above zero, or unset for forever" }
    }

    /** The end date of a link copied at [now] (epoch ms), or null for forever. */
    fun expiresAt(now: Long): Long? = ttlDays?.let { now + it * DAY_MS }

    private companion object {
        const val DAY_MS = 86_400_000L
    }
}
