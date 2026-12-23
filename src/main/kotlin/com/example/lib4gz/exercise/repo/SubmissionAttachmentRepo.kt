package com.example.lib4gz.exercise.repo

import com.example.lib4gz.exercise.model.entity.AttachmentKind
import com.example.lib4gz.exercise.model.entity.AttachmentStatus
import com.example.lib4gz.exercise.model.entity.SubmissionAttachment
import jakarta.persistence.LockModeType
import org.springframework.data.domain.Limit
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository

/** Who an attachment belongs to, read without loading the entity. */
data class AttachmentOwnerRow(val exerciseId: String, val userId: String)

/** An attachment's own columns, read without loading the entity or its submission. */
data class AttachmentRow(
    val id: String,
    val submissionId: String,
    val kind: AttachmentKind,
    val status: AttachmentStatus,
    val objectKey: String,
    val contentType: String,
    val sizeBytes: Long,
    val createdAt: Long
)

@Repository
interface SubmissionAttachmentRepo : JpaRepository<SubmissionAttachment, String> {

    fun countBySubmission_IdAndStatusIn(submissionId: String, statuses: Collection<AttachmentStatus>): Long

    @Query(
        "SELECT new com.example.lib4gz.exercise.repo.AttachmentOwnerRow(s.exercise.id, s.user.id) " +
            "FROM SubmissionAttachment a JOIN a.submission s WHERE a.id = :attachmentId"
    )
    fun findOwner(attachmentId: String): AttachmentOwnerRow?

    /**
     * The exercise's row with a shared lock until the transaction ends, or null when it is hidden or
     * gone. An exercise delete must wait for it, and it waits for a delete that got there first, then
     * sees the exercise hidden.
     */
    @Query(
        value = "SELECT id FROM exercises WHERE id = :exerciseId AND deleted_at IS NULL FOR SHARE",
        nativeQuery = true
    )
    fun lockVisibleExercise(exerciseId: String): String?

    /**
     * The exercise's type, read with its row locked for writing until the transaction ends, or null when
     * it is hidden or gone. Whatever changes a key takes it first (a question's options, the exercise's
     * type), so it waits for every write that holds [lockVisibleExercise], and those wait for it.
     */
    @Query(
        value = "SELECT type FROM exercises WHERE id = :exerciseId AND deleted_at IS NULL FOR UPDATE",
        nativeQuery = true
    )
    fun lockVisibleExerciseForUpdate(exerciseId: String): String?

    /** The attachment with its row write-locked. Call it before anything loads the row in the same transaction. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM SubmissionAttachment a WHERE a.id = :id")
    fun findForUpdate(id: String): SubmissionAttachment?

    /** PENDING to DELETING, for an upload that did not finish. Locks the row; a row in any other state is left. */
    @Modifying
    @Query(
        "UPDATE SubmissionAttachment a SET a.status = com.example.lib4gz.exercise.model.entity.AttachmentStatus.DELETING, " +
            "a.updatedAt = :now WHERE a.id = :id AND a.status = com.example.lib4gz.exercise.model.entity.AttachmentStatus.PENDING"
    )
    fun markPendingDeleting(id: String, now: Long): Int

    /** Deletes the row once its object is gone. Only a DELETING row. */
    @Modifying
    @Query(
        "DELETE FROM SubmissionAttachment a WHERE a.id = :id " +
            "AND a.status = com.example.lib4gz.exercise.model.entity.AttachmentStatus.DELETING"
    )
    fun deleteDeleting(id: String): Int

    /**
     * The READY attachments of every submission named, oldest first, in one statement. A projection,
     * on purpose: entities here are final, so there are no lazy proxies, and loading the entities
     * would also load each one's submission, its exercise and everything above it, one statement each,
     * and throw for a hidden exercise.
     */
    @Query(
        "SELECT new com.example.lib4gz.exercise.repo.AttachmentRow(" +
            "a.id, a.submission.id, a.kind, a.status, a.objectKey, a.contentType, a.sizeBytes, a.createdAt) " +
            "FROM SubmissionAttachment a WHERE a.submission.id IN :submissionIds " +
            "AND a.status = com.example.lib4gz.exercise.model.entity.AttachmentStatus.READY " +
            "ORDER BY a.createdAt ASC, a.id ASC"
    )
    fun findReadyBySubmissionIds(submissionIds: Collection<String>): List<AttachmentRow>

    // The mark*Deleting updates serve the four deletes. Each runs in the delete's transaction, after the
    // statement that hides the exercises, never before: an upload's last transaction holds the exercise row
    // `FOR SHARE`, so one that turned a photo READY has committed by then and its photo is marked here, and
    // one that comes later finds the exercise hidden. Native SQL through the foreign keys: the exercises are
    // hidden by now, and a path through the `Exercise` entity would carry its `@Where` and match nothing.
    // READY rows only: a PENDING row belongs to an upload whose `put` may still be on its way, and only that
    // upload, or the sweep's one-hour age-out, may turn it DELETING. Marked earlier, the sweep could delete
    // the row and the object before the object lands, leaving a file no row names.

    @Modifying
    @Query(
        value = "UPDATE submission_attachments SET status = 'DELETING', updated_at = $NOW_MILLIS " +
            "WHERE status = 'READY' AND submission_id IN (SELECT id FROM submissions WHERE exercise_id = :exerciseId)",
        nativeQuery = true
    )
    fun markDeletingByExerciseId(exerciseId: String): Int

    @Modifying
    @Query(
        value = "UPDATE submission_attachments SET status = 'DELETING', updated_at = $NOW_MILLIS " +
            "WHERE status = 'READY' AND submission_id IN (" +
            "SELECT s.id FROM submissions s JOIN exercises e ON e.id = s.exercise_id WHERE e.lesson_id = :lessonId)",
        nativeQuery = true
    )
    fun markDeletingByLessonId(lessonId: String): Int

    @Modifying
    @Query(
        value = "UPDATE submission_attachments SET status = 'DELETING', updated_at = $NOW_MILLIS " +
            "WHERE status = 'READY' AND submission_id IN (" +
            "SELECT s.id FROM submissions s JOIN exercises e ON e.id = s.exercise_id " +
            "JOIN lessons l ON l.id = e.lesson_id WHERE l.module_id = :moduleId)",
        nativeQuery = true
    )
    fun markDeletingByModuleId(moduleId: String): Int

    @Modifying
    @Query(
        value = "UPDATE submission_attachments SET status = 'DELETING', updated_at = $NOW_MILLIS " +
            "WHERE status = 'READY' AND submission_id IN (" +
            "SELECT s.id FROM submissions s JOIN exercises e ON e.id = s.exercise_id " +
            "JOIN lessons l ON l.id = e.lesson_id JOIN modules m ON m.id = l.module_id WHERE m.course_id = :courseId)",
        nativeQuery = true
    )
    fun markDeletingByCourseId(courseId: String): Int

    /**
     * The sweep's age-out: up to [limit] PENDING rows last changed before [cutoff] turn DELETING. The outer
     * `status` test is checked again on a row an upload has locked, so a row that upload turns READY is left.
     */
    @Modifying
    @Query(
        value = "UPDATE submission_attachments SET status = 'DELETING', updated_at = :now " +
            "WHERE status = 'PENDING' AND id IN (" +
            "SELECT id FROM submission_attachments WHERE status = 'PENDING' AND updated_at < :cutoff " +
            "ORDER BY updated_at LIMIT :limit)",
        nativeQuery = true
    )
    fun markStalePendingDeleting(cutoff: Long, now: Long, limit: Int): Int

    /** DELETING rows for the sweep, oldest first. A projection: no entity, so a hidden exercise does not matter. */
    @Query(
        "SELECT new com.example.lib4gz.exercise.repo.DeletingRow(a.id, a.objectKey) FROM SubmissionAttachment a " +
            "WHERE a.status = com.example.lib4gz.exercise.model.entity.AttachmentStatus.DELETING " +
            "ORDER BY a.updatedAt ASC, a.id ASC"
    )
    fun findDeleting(limit: Limit): List<DeletingRow>

    /** Deletes the rows named whose objects are gone. Only DELETING rows. */
    @Modifying
    @Query(
        "DELETE FROM SubmissionAttachment a WHERE a.id IN :ids " +
            "AND a.status = com.example.lib4gz.exercise.model.entity.AttachmentStatus.DELETING"
    )
    fun deleteDeletingIn(ids: Collection<String>): Int
}

/** A DELETING attachment as the sweep needs it. */
data class DeletingRow(val id: String, val objectKey: String)

/** Now in epoch milliseconds, as the `hide*` updates and `@SQLDelete` write it. */
private const val NOW_MILLIS = "CAST(EXTRACT(EPOCH FROM NOW()) * 1000 AS bigint)"
