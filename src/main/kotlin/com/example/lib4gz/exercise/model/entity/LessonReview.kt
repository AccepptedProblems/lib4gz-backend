package com.example.lib4gz.exercise.model.entity

import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.common.utils.IdGenerator
import jakarta.persistence.*
import java.time.Instant

/**
 * One review for each student of a lesson. Hard-deleted.
 * A plain class, not a data class: a generated toString or equals would read through the lazy
 * users.
 */
@Entity
@Table(
    name = "lesson_reviews",
    uniqueConstraints = [UniqueConstraint(columnNames = ["lesson_id", "user_id"])]
)
class LessonReview(
    @Id
    @Column(length = 50)
    val id: String = IdGenerator.generate("lrv"),

    @Column(name = "lesson_id", nullable = false, length = 50)
    val lessonId: String,

    /** The student the review is for. */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id", nullable = false)
    val user: User,

    /** The teacher who wrote it last. */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "written_by", nullable = false)
    var writtenBy: User,

    @Column(nullable = false, columnDefinition = "TEXT")
    var content: String,

    @Column(name = "created_at", nullable = false, updatable = false)
    val createdAt: Long = Instant.now().toEpochMilli(),

    @Column(name = "updated_at", nullable = false)
    var updatedAt: Long = Instant.now().toEpochMilli()
) {
    @PreUpdate
    fun preUpdate() {
        updatedAt = Instant.now().toEpochMilli()
    }
}
