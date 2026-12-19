package com.example.lib4gz.exercise.service

import com.example.lib4gz.common.storage.ObjectStorage
import com.example.lib4gz.exercise.model.mapper.AttachmentMapper
import com.example.lib4gz.exercise.model.payload.AttachmentResponse
import com.example.lib4gz.exercise.repo.SubmissionAttachmentRepo
import org.springframework.stereotype.Component

/**
 * The photos of submissions, as every read that returns answers sends them: READY only, oldest
 * first, each with a view link. One statement for any number of submissions, and none when there
 * are no submissions or storage is off (the list is then empty). Blocking.
 */
@Component
class AttachmentReader(
    private val submissionAttachmentRepo: SubmissionAttachmentRepo,
    private val attachmentMapper: AttachmentMapper,
    private val storage: ObjectStorage
) {

    /** Keyed by submission id; a submission with no photo has no key. */
    fun forSubmissions(submissionIds: Collection<String>): Map<String, List<AttachmentResponse>> {
        if (submissionIds.isEmpty() || !storage.enabled) return emptyMap()
        return submissionAttachmentRepo.findReadyBySubmissionIds(submissionIds.distinct())
            .groupBy { it.submissionId }
            .mapValues { (_, rows) -> attachmentMapper.toResponses(rows) }
    }

    fun forSubmission(submissionId: String): List<AttachmentResponse> =
        forSubmissions(listOf(submissionId))[submissionId].orEmpty()
}
