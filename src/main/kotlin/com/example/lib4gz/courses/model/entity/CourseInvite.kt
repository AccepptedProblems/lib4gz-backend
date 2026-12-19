package com.example.lib4gz.courses.model.entity

import com.example.lib4gz.common.utils.IdGenerator
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64

/**
 * A course's one invite link. The token is kept readable, not hashed: Copy hands the same link back.
 * Never soft-deleted; a hidden course keeps its row, and the course's own filter makes the link dead.
 * After insert only `CourseInviteRepo.copyToken` changes it.
 */
@Entity
@Table(name = "course_invites")
class CourseInvite(
    @Id
    @Column(length = 50)
    val id: String = IdGenerator.generate("inv"),

    /** A plain id, not a relation: the course is read through `CourseRepo.findById` and its filter. */
    @Column(name = "course_id", nullable = false, unique = true, length = 50)
    val courseId: String,

    @Column(nullable = false, unique = true, length = 64)
    val token: String,

    /** Epoch ms; null is forever. The link is dead once this is not after now. */
    @Column(name = "expires_at")
    val expiresAt: Long? = null,

    @Column(name = "created_by", nullable = false, length = 50)
    val createdBy: String,

    @Column(name = "created_at", nullable = false)
    val createdAt: Long = Instant.now().toEpochMilli(),

    @Column(name = "updated_at", nullable = false)
    val updatedAt: Long = createdAt
) {
    companion object {
        private val random = SecureRandom()

        /**
         * 43 characters of `A-Z a-z 0-9 - _`: 32 random bytes, URL-safe Base64 without padding, as a
         * refresh token's raw value. Never `IdGenerator`: its ids are time-ordered.
         */
        fun newToken(): String {
            val bytes = ByteArray(32).also(random::nextBytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }
    }
}
