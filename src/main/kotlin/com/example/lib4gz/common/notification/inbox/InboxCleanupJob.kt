package com.example.lib4gz.common.notification.inbox

import jakarta.persistence.EntityManager
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

/** Removes the lines of the bell that nothing has happened to for 90 days, read or not, once a day. */
@Component
class InboxCleanupJob(
    private val em: EntityManager,
    private val transactionTemplate: TransactionTemplate
) {
    private val logger = LoggerFactory.getLogger(InboxCleanupJob::class.java)

    /** A failure, a deadlock with a writer included, is logged and left to the next day's run. */
    @Scheduled(fixedDelay = 86_400_000)
    fun sweep() {
        try {
            // Not `@Transactional`: the commit has to fail inside this try too.
            val removed = transactionTemplate.execute {
                em.createNativeQuery("DELETE FROM notifications WHERE updated_at < :before")
                    .setParameter("before", System.currentTimeMillis() - LINE_LIFE_MS)
                    .executeUpdate()
            } ?: 0
            if (removed > 0) {
                logger.info("Notification cleanup removed {} rows", removed)
            }
        } catch (e: Exception) {
            logger.error("Notification cleanup failed", e)
        }
    }

    private companion object {
        const val LINE_LIFE_MS = 90L * 24 * 60 * 60 * 1000
    }
}
