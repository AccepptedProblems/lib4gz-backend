package com.example.lib4gz.board.service

import com.example.lib4gz.board.model.entity.BoardAttachment
import com.example.lib4gz.board.model.entity.BoardAttachmentStatus
import com.example.lib4gz.board.repo.BoardAttachmentRepo
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.storage.ObjectStorage
import com.example.lib4gz.common.storage.StorageProperties
import com.example.lib4gz.common.utils.IdGenerator
import com.example.lib4gz.exercise.model.entity.AttachmentKind
import com.example.lib4gz.exercise.model.mapper.AttachmentMapper
import com.example.lib4gz.exercise.model.payload.AttachmentResponse
import com.example.lib4gz.exercise.service.AttachmentService
import jakarta.persistence.EntityManager
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.multipart.MultipartFile
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers

interface BoardAttachmentService {

    /** Checks the photo and stores the server's own JPEG of it, on no note or comment yet. */
    fun upload(lessonId: String, userId: String, file: MultipartFile): Mono<AttachmentResponse>

    /** The uploader gives up a picture that is on no note and no comment. The sweep deletes it. */
    fun remove(attachmentId: String, userId: String): Mono<Void>
}

/**
 * Uploads a picture ahead of the note or comment that will name it ([BoardPictures]). The row comes before the
 * object, so no object is ever without a row. No transaction is open during a storage call, and nothing here
 * is `@Transactional`.
 */
@Service
class BoardAttachmentServiceImpl(
    private val boardAccess: BoardAccess,
    private val boardAttachmentRepo: BoardAttachmentRepo,
    private val attachmentService: AttachmentService,
    private val attachmentMapper: AttachmentMapper,
    private val storage: ObjectStorage,
    private val transactionTemplate: TransactionTemplate,
    private val entityManager: EntityManager
) : BoardAttachmentService {

    override fun upload(lessonId: String, userId: String, file: MultipartFile): Mono<AttachmentResponse> =
        Mono.fromCallable {
            if (!storage.enabled) throw StorageProperties.unavailable()
            transactionTemplate.execute { boardAccess.ofLesson(lessonId, userId) }!!
        }.subscribeOn(Schedulers.boundedElastic())
            .flatMap { attachmentService.checkThen(file, "user $userId board of lesson $lessonId") { store(lessonId, userId, it) } }

    private fun store(lessonId: String, userId: String, cleaned: ByteArray): AttachmentResponse {
        val id = IdGenerator.generate("bat")
        val picture = BoardAttachment(
            id = id, uploaderId = userId, lessonId = lessonId, objectKey = "board/$lessonId/$id.jpg",
            contentType = JPEG, sizeBytes = cleaned.size.toLong()
        )
        transactionTemplate.execute { entityManager.persist(picture) }
        try {
            storage.put(picture.objectKey, cleaned, JPEG)
        } catch (e: Exception) {
            // The object may have landed all the same: the row stays for the sweep.
            log.error("Board picture {} did not reach storage", id, e)
            abandon(id)
            throw StorageProperties.unavailable()
        }
        return attachmentMapper.signed(id, AttachmentKind.IMAGE, JPEG, picture.sizeBytes, picture.objectKey, picture.createdAt)
    }

    /** A failure here leaves the row PENDING, which the sweep ages out. */
    private fun abandon(id: String) {
        try {
            transactionTemplate.execute { boardAttachmentRepo.lockById(id)?.status = BoardAttachmentStatus.DELETING }
        } catch (e: Exception) {
            log.error("Board picture {} stays PENDING for the sweep", id, e)
        }
    }

    override fun remove(attachmentId: String, userId: String): Mono<Void> = Mono.fromCallable {
        transactionTemplate.execute {
            val picture = boardAttachmentRepo.lockById(attachmentId)
            // Someone else's answers exactly as a missing one: it is not the caller's to see.
            if (picture == null || picture.uploaderId != userId || picture.status == BoardAttachmentStatus.DELETING) {
                throw ResourceNotFoundException(NOT_FOUND)
            }
            boardAccess.ofLesson(picture.lessonId, userId)
            // Taken off by an edit instead, which locks its note or comment and marks it edited.
            if (picture.noteId != null || picture.commentId != null) throw BadRequestException(IN_USE)
            picture.status = BoardAttachmentStatus.DELETING
        }
    }.subscribeOn(Schedulers.boundedElastic()).then()

    companion object {
        private val log = LoggerFactory.getLogger(BoardAttachmentServiceImpl::class.java)

        const val JPEG = "image/jpeg"
        const val NOT_FOUND = "That picture was not found."
        const val IN_USE = "This picture is on a note or a comment. Edit that to take the picture off."
    }
}
