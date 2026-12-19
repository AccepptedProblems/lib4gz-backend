package com.example.lib4gz.exercise.model.entity

import com.example.lib4gz.common.utils.IdGenerator
import jakarta.persistence.*
import java.time.Instant

/**
 * A file a student attached to a submission. Hard-deleted, as submissions are.
 * A plain class, not a data class: a generated toString or equals would read through the lazy
 * submission.
 */
@Entity
@Table(name = "submission_attachments")
class SubmissionAttachment(
    @Id
    @Column(length = 50)
    val id: String = IdGenerator.generate("att"),

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "submission_id", nullable = false)
    val submission: Submission,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    val kind: AttachmentKind = AttachmentKind.IMAGE,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    var status: AttachmentStatus = AttachmentStatus.PENDING,

    @Column(name = "object_key", nullable = false, unique = true, length = 300)
    val objectKey: String,

    @Column(name = "content_type", nullable = false, length = 100)
    val contentType: String,

    @Column(name = "size_bytes", nullable = false)
    val sizeBytes: Long,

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

enum class AttachmentKind {
    IMAGE
}

/** PENDING while the upload runs, READY once stored, DELETING until its object in storage is gone. */
enum class AttachmentStatus {
    PENDING,
    READY,
    DELETING
}
