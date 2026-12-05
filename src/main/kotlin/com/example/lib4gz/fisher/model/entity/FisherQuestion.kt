package com.example.lib4gz.fisher.model.entity

import com.example.lib4gz.common.utils.IdGenerator
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.PreUpdate
import jakarta.persistence.Table
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.annotations.SQLDelete
import org.hibernate.annotations.Where
import org.hibernate.type.SqlTypes
import java.time.Instant

/**
 * A quiz's own question. Both kinds share the row: a `CHOICE` fills `options` and `correctIndex`
 * and leaves `accepted` empty; a `FILL` fills `accepted`, leaves `options` empty and
 * `correctIndex` null.
 */
@Entity
@Table(name = "fisher_questions")
@SQLDelete(sql = "UPDATE fisher_questions SET deleted_at = (EXTRACT(EPOCH FROM NOW()) * 1000)::bigint WHERE id = ?")
@Where(clause = "deleted_at IS NULL")
data class FisherQuestion(
    @Id
    @Column(length = 50)
    val id: String = IdGenerator.generate("fqn"),

    @Column(name = "quiz_id", nullable = false, length = 50)
    val quizId: String,

    @Column(name = "course_id", nullable = false, length = 50)
    val courseId: String,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    var kind: FisherQuestionKind,

    @Column(nullable = false, columnDefinition = "TEXT")
    var content: String,

    /** Option texts in typed order. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, columnDefinition = "jsonb")
    var options: List<String> = emptyList(),

    @Column(name = "correct_index")
    var correctIndex: Int? = null,

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, columnDefinition = "jsonb")
    var accepted: List<String> = emptyList(),

    @Column(nullable = false)
    var seconds: Int,

    @Column(name = "order_index", nullable = false)
    var orderIndex: Int,

    @Column(name = "created_at", nullable = false, updatable = false)
    val createdAt: Long = Instant.now().toEpochMilli(),

    @Column(name = "updated_at", nullable = false)
    var updatedAt: Long = Instant.now().toEpochMilli(),

    @Column(name = "deleted_at")
    var deletedAt: Long? = null
) {
    @PreUpdate
    fun preUpdate() {
        updatedAt = Instant.now().toEpochMilli()
    }
}

/** Stored upper-case; the REST and live shapes spell it `choice` and `fill`. */
enum class FisherQuestionKind {
    CHOICE,
    FILL
}
