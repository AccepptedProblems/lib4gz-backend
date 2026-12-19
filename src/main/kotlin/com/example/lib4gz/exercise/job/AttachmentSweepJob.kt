package com.example.lib4gz.exercise.job

import com.example.lib4gz.common.storage.ObjectStorage
import com.example.lib4gz.exercise.repo.SubmissionAttachmentRepo
import com.example.lib4gz.exercise.service.AttachmentLimits
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.domain.Limit
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

/**
 * Deletes photos for good: every ten minutes, and once more right after each exercise, lesson, module or
 * course delete commits ([passAfterDelete]), because the server sleeps between requests and a timer can
 * run hours late.
 *
 * One pass, at most [BATCH] rows: PENDING rows older than an hour (an upload a crash left) turn DELETING;
 * then the DELETING rows' objects are deleted, and only then their rows. Rows are read in one short
 * transaction, storage is called with none open, and the rows go in another. Any failure of storage leaves
 * every row of that call for the next pass. Two passes at once, here or on another server, are harmless:
 * deleting an object or a row twice changes nothing. Not `@Transactional`.
 */
@Component
class AttachmentSweepJob internal constructor(
    private val attachmentRepo: SubmissionAttachmentRepo,
    private val storage: ObjectStorage,
    private val transactionTemplate: TransactionTemplate,
    private val now: () -> Long,
) {
    @Autowired
    constructor(
        attachmentRepo: SubmissionAttachmentRepo,
        storage: ObjectStorage,
        transactionTemplate: TransactionTemplate,
    ) : this(attachmentRepo, storage, transactionTemplate, System::currentTimeMillis)

    @Scheduled(fixedDelay = 600_000)
    fun sweep() {
        sweepOnce()
    }

    /** One pass after a delete has committed. Never throws: a failure here must not fail the delete. */
    fun passAfterDelete() {
        try {
            sweepOnce()
        } catch (e: Exception) {
            log.warn("Photo sweep after a delete failed; the timer will retry", e)
        }
    }

    /** One pass. Answers the number of rows deleted. Does nothing while storage is off. */
    fun sweepOnce(): Int {
        if (!storage.enabled) return 0
        val at = now()
        val rows = transactionTemplate.execute {
            attachmentRepo.markStalePendingDeleting(at - AttachmentLimits.PENDING_TTL.toMillis(), at, BATCH)
            attachmentRepo.findDeleting(Limit.of(BATCH))
        }!!
        if (rows.isEmpty()) return 0
        try {
            storage.delete(rows.map { it.objectKey })
        } catch (e: Exception) {
            log.warn("Photo sweep: storage refused {} deletes; the rows stay for the next pass", rows.size, e)
            return 0
        }
        val deleted = transactionTemplate.execute { attachmentRepo.deleteDeletingIn(rows.map { it.id }) }!!
        log.info("Photo sweep deleted {} photos", deleted)
        return deleted
    }

    companion object {
        private val log = LoggerFactory.getLogger(AttachmentSweepJob::class.java)

        /** Rows in one pass. */
        const val BATCH = 500
    }
}
