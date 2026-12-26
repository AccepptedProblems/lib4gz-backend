package com.example.lib4gz.board.job

import com.example.lib4gz.board.repo.BoardAttachmentRepo
import com.example.lib4gz.common.storage.ObjectStorage
import com.example.lib4gz.exercise.service.AttachmentLimits
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.data.domain.Limit
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate

/**
 * Deletes the board's pictures for good, every ten minutes. Nothing else does: a note, comment, lesson, module
 * or course that is deleted, and an edit that takes a picture off, only leave the picture with no parent.
 *
 * One pass, at most [BATCH] rows: pictures with no parent turn DELETING, a PENDING one only after an hour;
 * then the DELETING rows' objects are deleted, and only then their rows. Storage is called with no
 * transaction open, and any failure of it leaves every row of that call for the next pass. Two passes at
 * once are harmless: deleting an object or a row twice changes nothing. Not `@Transactional`.
 */
@Component
class BoardAttachmentSweepJob internal constructor(
    private val boardAttachmentRepo: BoardAttachmentRepo,
    private val storage: ObjectStorage,
    private val transactionTemplate: TransactionTemplate,
    private val now: () -> Long,
) {
    @Autowired
    constructor(
        boardAttachmentRepo: BoardAttachmentRepo,
        storage: ObjectStorage,
        transactionTemplate: TransactionTemplate,
    ) : this(boardAttachmentRepo, storage, transactionTemplate, System::currentTimeMillis)

    @Scheduled(fixedDelay = 600_000)
    fun sweep() {
        sweepOnce()
    }

    /** One pass. Answers the number of rows deleted. Does nothing while storage is off. */
    fun sweepOnce(): Int {
        if (!storage.enabled) return 0
        val at = now()
        val rows = transactionTemplate.execute {
            boardAttachmentRepo.markLooseDeleting(at - AttachmentLimits.PENDING_TTL.toMillis(), at, BATCH)
            boardAttachmentRepo.findDeleting(Limit.of(BATCH))
        }!!
        if (rows.isEmpty()) return 0
        try {
            storage.delete(rows.map { it.objectKey })
        } catch (e: Exception) {
            log.warn("Board picture sweep: storage refused {} deletes; the rows stay for the next pass", rows.size, e)
            return 0
        }
        val deleted = transactionTemplate.execute { boardAttachmentRepo.deleteDeletingIn(rows.map { it.id }) }!!
        log.info("Board picture sweep deleted {} pictures", deleted)
        return deleted
    }

    companion object {
        private val log = LoggerFactory.getLogger(BoardAttachmentSweepJob::class.java)

        /** Rows in one pass. */
        const val BATCH = 500
    }
}
