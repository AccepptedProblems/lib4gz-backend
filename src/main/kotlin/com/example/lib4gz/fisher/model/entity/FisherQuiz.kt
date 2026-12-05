package com.example.lib4gz.fisher.model.entity

import com.example.lib4gz.common.utils.IdGenerator
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.PreUpdate
import jakarta.persistence.Table
import org.hibernate.annotations.SQLDelete
import org.hibernate.annotations.Where
import java.time.Instant

@Entity
@Table(name = "fisher_quizzes")
@SQLDelete(sql = "UPDATE fisher_quizzes SET deleted_at = (EXTRACT(EPOCH FROM NOW()) * 1000)::bigint WHERE id = ?")
@Where(clause = "deleted_at IS NULL")
data class FisherQuiz(
    @Id
    @Column(length = 50)
    val id: String = IdGenerator.generate("fqz"),

    @Column(name = "course_id", nullable = false, length = 50)
    val courseId: String,

    @Column(name = "author_id", nullable = false, length = 50)
    val authorId: String,

    @Column(nullable = false, columnDefinition = "TEXT")
    var title: String,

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
