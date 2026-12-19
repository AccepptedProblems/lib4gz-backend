package com.example.lib4gz.courses.repo

import com.example.lib4gz.courses.model.entity.CourseInvite
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional

@Repository
interface CourseInviteRepo : JpaRepository<CourseInvite, String> {

    /** The row, live or not: the caller tests `expiresAt` and reads the course through its filter. */
    fun findByToken(token: String): CourseInvite?

    /**
     * A teacher's Copy, and the token to hand out. No row: inserts one with [freshToken]. A live row
     * (`expires_at` null or after [now]): keeps its token. An expired row: takes [freshToken], so the
     * old link stays dead. Either way the row's end date becomes [expiresAt]. [id] and [createdBy] are
     * used only when the row is new.
     *
     * One statement, so two teachers copying at once leave one row and get the same token. Never read
     * the row first and then write. Read-write on its own; inside a caller's transaction it joins it.
     */
    @Transactional
    @Query(
        "INSERT INTO course_invites (id, course_id, token, expires_at, created_by, created_at, updated_at) " +
            "VALUES (:id, :courseId, :freshToken, :expiresAt, :createdBy, :now, :now) " +
            "ON CONFLICT (course_id) DO UPDATE SET " +
            "token = CASE WHEN course_invites.expires_at IS NOT NULL AND course_invites.expires_at <= :now " +
            "THEN EXCLUDED.token ELSE course_invites.token END, " +
            "expires_at = EXCLUDED.expires_at, updated_at = :now " +
            "RETURNING token",
        nativeQuery = true
    )
    fun copyToken(id: String, courseId: String, freshToken: String, expiresAt: Long?, createdBy: String, now: Long): String
}
