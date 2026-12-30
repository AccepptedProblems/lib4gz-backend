package com.example.lib4gz.common.activity

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import java.time.LocalDate
import java.time.ZoneId

/**
 * Which days a person used the app. An access token lives an hour, so whoever uses the app signs in or
 * renews within the hour: recording there costs no write per request.
 */
@Service
class ActivityService(
    private val jdbc: JdbcTemplate,
    @Value("\${application.activity.zone}") val zone: ZoneId
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun today(): LocalDate = LocalDate.now(zone)

    fun startOf(day: LocalDate): Long = day.atStartOfDay(zone).toInstant().toEpochMilli()

    /** Never throws: a visit that cannot be recorded must not fail a sign-in. */
    fun recordVisit(userId: String) {
        try {
            jdbc.update("INSERT INTO user_activity_days (user_id, day) VALUES (?, ?) ON CONFLICT DO NOTHING", userId, today())
        } catch (e: Exception) {
            log.error("Could not record a visit", e)
        }
    }
}
