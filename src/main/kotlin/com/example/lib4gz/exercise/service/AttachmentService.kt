package com.example.lib4gz.exercise.service

import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.media.PhotoCheck
import com.example.lib4gz.common.media.RefusedUpload
import com.example.lib4gz.common.storage.ObjectStorage
import com.example.lib4gz.common.storage.StorageProperties
import com.example.lib4gz.common.utils.IdGenerator
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.exercise.model.entity.AttachmentStatus
import com.example.lib4gz.exercise.model.entity.ExerciseType
import com.example.lib4gz.exercise.model.entity.StudentAnswer
import com.example.lib4gz.exercise.model.entity.Submission
import com.example.lib4gz.exercise.model.entity.SubmissionAttachment
import com.example.lib4gz.exercise.model.entity.SubmissionStatus
import com.example.lib4gz.exercise.model.mapper.AttachmentMapper
import com.example.lib4gz.exercise.model.payload.UploadAttachmentResponse
import com.example.lib4gz.exercise.repo.ExerciseRepo
import com.example.lib4gz.exercise.repo.QuestionRepo
import com.example.lib4gz.exercise.repo.StudentAnswerRepo
import com.example.lib4gz.exercise.repo.SubmissionAttachmentRepo
import com.example.lib4gz.exercise.repo.SubmissionRepo
import jakarta.persistence.EntityManager
import jakarta.persistence.EntityNotFoundException
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpStatus
import org.springframework.orm.ObjectRetrievalFailureException
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono
import reactor.core.scheduler.Scheduler
import reactor.core.scheduler.Schedulers
import java.util.concurrent.RejectedExecutionException

interface AttachmentService {

    /** Checks the photo, stores the server's own JPEG of it and answers it READY. Creates the caller's DRAFT submission when none exists. */
    fun upload(exerciseId: String, userId: String, file: MultipartFile): Mono<UploadAttachmentResponse>

    /** The caller removes one of their photos. Gone for good once storage confirms; else left to the sweep. */
    fun remove(attachmentId: String, userId: String): Mono<Void>

    /**
     * The photo check of every upload in the app: checks [file], then hands [store] the server's own JPEG of it.
     * Both run as one task on the photo scheduler. A photo that is refused answers 400, a full queue 503.
     * [upload] names the upload in the log.
     */
    fun <T : Any> checkThen(file: MultipartFile, upload: String, store: (ByteArray) -> T): Mono<T>
}

/**
 * Photo uploads and removes. A photo is READY only while its exercise is visible, and a delete never
 * misses one: an upload's last transaction locks the exercise row `FOR SHARE` before it touches the
 * attachment row, and a delete hides the exercise before it marks the photos under it, so the two wait
 * for each other. Every transaction here takes its locks in one order: the exercise row (`FOR SHARE`),
 * then the submission row, then the attachment row.
 *
 * From the photo check to READY an upload is one task on the photo scheduler, `put` included, so a slow
 * store holds at most its 2 threads and never the shared pool the database calls use. No transaction is
 * open during a storage call. Nothing here is `@Transactional`.
 */
@Service
class AttachmentServiceImpl internal constructor(
    private val exerciseRepo: ExerciseRepo,
    private val submissionRepo: SubmissionRepo,
    private val attachmentRepo: SubmissionAttachmentRepo,
    private val studentAnswerRepo: StudentAnswerRepo,
    private val questionRepo: QuestionRepo,
    private val userRepo: UserRepo,
    private val exerciseService: ExerciseService,
    private val enrollmentService: EnrollmentService,
    private val storage: ObjectStorage,
    private val attachmentMapper: AttachmentMapper,
    private val transactionTemplate: TransactionTemplate,
    private val entityManager: EntityManager,
    private val clean: (String?, ByteArray) -> ByteArray,
    private val photoScheduler: Scheduler,
) : AttachmentService, DisposableBean {

    @Autowired
    constructor(
        exerciseRepo: ExerciseRepo,
        submissionRepo: SubmissionRepo,
        attachmentRepo: SubmissionAttachmentRepo,
        studentAnswerRepo: StudentAnswerRepo,
        questionRepo: QuestionRepo,
        userRepo: UserRepo,
        exerciseService: ExerciseService,
        enrollmentService: EnrollmentService,
        storage: ObjectStorage,
        attachmentMapper: AttachmentMapper,
        transactionTemplate: TransactionTemplate,
        entityManager: EntityManager,
    ) : this(
        exerciseRepo, submissionRepo, attachmentRepo, studentAnswerRepo, questionRepo, userRepo, exerciseService,
        enrollmentService, storage, attachmentMapper, transactionTemplate, entityManager,
        PhotoCheck(AttachmentLimits.MAX_BYTES, AttachmentLimits.MAX_SIDE, AttachmentLimits.JPEG_QUALITY)::clean,
        newPhotoScheduler(),
    )

    init {
        log.info(
            "Photo checks: {} at a time, {} waiting, {} px a side at most; Java max memory {} MB",
            AttachmentLimits.PHOTO_CHECKS, AttachmentLimits.PHOTO_CHECKS_WAITING, AttachmentLimits.MAX_SIDE,
            Runtime.getRuntime().maxMemory() / (1024 * 1024)
        )
    }

    override fun destroy() = photoScheduler.dispose()

    override fun upload(exerciseId: String, userId: String, file: MultipartFile): Mono<UploadAttachmentResponse> =
        Mono.fromCallable { firstLook(exerciseId, userId) }
            .subscribeOn(Schedulers.boundedElastic())
            .flatMap { checkThen(file, "user $userId exercise $exerciseId") { store(exerciseId, userId, it) } }

    override fun <T : Any> checkThen(file: MultipartFile, upload: String, store: (ByteArray) -> T): Mono<T> =
        Mono.fromCallable { store(checkPhoto(file, upload)) }
            .subscribeOn(photoScheduler)
            .onErrorMap(RejectedExecutionException::class.java) {
                log.warn("Photo checks full: {} refused as busy", upload)
                busy()
            }

    /**
     * Items 1 and 2: every refusal that needs no decoding, before any decoding. Unlocked: [reserve] repeats the
     * last two. One transaction, so loading the submission takes its exercise from the session: read on their
     * own, a delete committing between the two reads made the second throw, and the upload answered 500. An
     * exercise or a parent hidden during the look still answers as a delete that beat the upload: 409.
     */
    private fun firstLook(exerciseId: String, userId: String) {
        if (!storage.enabled) throw StorageProperties.unavailable()
        try {
            transactionTemplate.execute {
                val exercise = exerciseRepo.findById(exerciseId).orElseThrow {
                    ResourceNotFoundException("Exercise not found with id: $exerciseId")
                }
                val courseId = exerciseService.getCourseIdByExercise(exerciseId)
                if (!enrollmentService.isEnrolledInCourse(courseId, userId)) {
                    throw UnauthorizedException("You must be enrolled in the course to submit")
                }
                if (exercise.type != ExerciseType.OPEN_ANSWER || exercise.settings["allowPhotos"] != true) {
                    throw BadRequestException(NO_PHOTOS)
                }
                val submission = submissionRepo.findByExercise_IdAndUser_Id(exerciseId, userId) ?: return@execute
                if (submission.status == SubmissionStatus.APPROVED) throw BadRequestException(APPROVED)
                if (attachmentRepo.countBySubmission_IdAndStatusIn(submission.id, LIVE) >= AttachmentLimits.MAX_PER_SUBMISSION) {
                    throw BadRequestException(TOO_MANY)
                }
            }
        } catch (e: ObjectRetrievalFailureException) {
            throw deletedMeanwhile()
        } catch (e: EntityNotFoundException) {
            throw deletedMeanwhile()
        }
    }

    /**
     * Item 3, on a photo scheduler thread: reads the part's bytes and returns the JPEG the server wrote.
     * Runs before the first transaction, so a refusal or a failure here leaves no row.
     */
    private fun checkPhoto(file: MultipartFile, upload: String): ByteArray =
        try {
            clean(file.originalFilename, file.bytes)
        } catch (e: RefusedUpload) {
            log.warn(
                "Upload refused: {} reason {} bytes {} name \"{}\"",
                upload, e.reason, file.size, nameForLog(file.originalFilename)
            )
            throw BadRequestException(e.message ?: RefusedUpload.Reason.UNREADABLE.sentence)
        } catch (e: Throwable) {
            // An OutOfMemoryError included: the check let go of the picture, the server goes on.
            log.error("Photo check failed: {} bytes {}", upload, file.size, e)
            throw busy()
        }

    /** Items 4 to 7, on the same photo scheduler thread as the check. No transaction is open here; each is its own. */
    private fun store(exerciseId: String, userId: String, cleaned: ByteArray): UploadAttachmentResponse {
        val reserved = transactionTemplate.execute { reserve(exerciseId, userId, cleaned.size.toLong()) }!!
        try {
            storage.put(reserved.objectKey, cleaned, JPEG)
        } catch (e: Exception) {
            // The object may have landed all the same: the row stays, DELETING, for the sweep.
            log.error("Photo {} of submission {} did not reach storage", reserved.attachmentId, reserved.submissionId, e)
            abandon(reserved.attachmentId)
            throw StorageProperties.unavailable()
        }
        val ready = when (val outcome = transactionTemplate.execute { publish(exerciseId, userId, reserved.attachmentId) }!!) {
            is Published.Ready -> outcome.attachment
            Published.Approved -> throw BadRequestException(APPROVED)
            Published.Deleted -> throw deletedMeanwhile()
        }
        return UploadAttachmentResponse(reserved.submissionId, attachmentMapper.toResponse(ready))
    }

    /**
     * Item 4. Locks the caller's submission, or creates it; a new one needs no lock, since a second
     * request creating it fails on the unique key at commit and answers 409. Catches nothing: Postgres
     * ends the transaction at such a failure.
     *
     * The exercise's shared lock comes first: a submission of a hidden exercise cannot be loaded at all
     * (its exercise is read through `@Where` and is "not found"), and holding the lock keeps it visible
     * until this transaction ends.
     */
    private fun reserve(exerciseId: String, userId: String, sizeBytes: Long): Reserved {
        if (attachmentRepo.lockVisibleExercise(exerciseId) == null) throw deletedMeanwhile()
        val found = submissionRepo.findForUpdate(exerciseId, userId)
        val submission = found ?: Submission(
            exercise = exerciseRepo.findById(exerciseId).orElseThrow {
                ResourceNotFoundException("Exercise not found with id: $exerciseId")
            },
            user = userRepo.findById(userId).orElseThrow { ResourceNotFoundException("User not found with id: $userId") },
            status = SubmissionStatus.DRAFT
        ).also { entityManager.persist(it) }
        if (submission.status == SubmissionStatus.APPROVED) throw BadRequestException(APPROVED)
        if (found != null && attachmentRepo.countBySubmission_IdAndStatusIn(found.id, LIVE) >= AttachmentLimits.MAX_PER_SUBMISSION) {
            throw BadRequestException(TOO_MANY)
        }
        val attachmentId = IdGenerator.generate("att")
        val attachment = SubmissionAttachment(
            id = attachmentId,
            submission = submission,
            status = AttachmentStatus.PENDING,
            objectKey = objectKey(submission.id, attachmentId),
            contentType = JPEG,
            sizeBytes = sizeBytes
        )
        entityManager.persist(attachment)
        return Reserved(submission.id, attachmentId, attachment.objectKey)
    }

    /**
     * Item 6: READY only while the exercise is visible and the work not approved, under the exercise's
     * shared lock, the submission's write lock and the row's write lock, taken in that order. Any other
     * outcome leaves the row DELETING; the refusal is thrown after the commit, so the mark stays.
     */
    private fun publish(exerciseId: String, userId: String, attachmentId: String): Published {
        if (attachmentRepo.lockVisibleExercise(exerciseId) == null) {
            attachmentRepo.markPendingDeleting(attachmentId, System.currentTimeMillis())
            return Published.Deleted
        }
        val submission = submissionRepo.findForUpdate(exerciseId, userId)
        if (submission == null || submission.status == SubmissionStatus.APPROVED) {
            attachmentRepo.markPendingDeleting(attachmentId, System.currentTimeMillis())
            return if (submission == null) Published.Deleted else Published.Approved
        }
        val attachment = attachmentRepo.findForUpdate(attachmentId)
        if (attachment == null || attachment.status != AttachmentStatus.PENDING) return Published.Deleted
        // Through the entity, so the write is seen by entity listeners.
        attachment.status = AttachmentStatus.READY
        photosChanged(submission)
        return Published.Ready(attachment)
    }

    /**
     * A photo added or taken away changes the answer, so its mark goes and `answeredAt` moves. A draft's
     * too: a teacher can read a draft, and must not mark what it held once it is handed in. Call it with
     * the submission's lock held and none of its answers loaded before that lock. The exercise is an open
     * answer, which has one question; work past DRAFT with no answer row gets one here, a draft at hand-in.
     */
    private fun photosChanged(submission: Submission) {
        val answers = studentAnswerRepo.findBySubmissionIdInOrderedFetchQuestion(listOf(submission.id))
        answers.forEach { it.answerChanged() }
        if (answers.isEmpty() && !submission.isDraft()) {
            questionRepo.findByExerciseIdOrderByOrderIndexAsc(submission.exercise.id).take(1)
                .forEach { entityManager.persist(StudentAnswer(question = it, submission = submission)) }
        }
    }

    private sealed interface Published {
        class Ready(val attachment: SubmissionAttachment) : Published
        data object Approved : Published
        data object Deleted : Published
    }

    /** Item 7. A failure here leaves the row PENDING, which the sweep ages out. */
    private fun abandon(attachmentId: String) {
        try {
            transactionTemplate.execute { attachmentRepo.markPendingDeleting(attachmentId, System.currentTimeMillis()) }
        } catch (e: Exception) {
            log.error("Photo {} stays PENDING for the sweep", attachmentId, e)
        }
    }

    override fun remove(attachmentId: String, userId: String): Mono<Void> =
        Mono.fromCallable {
            val key = transactionTemplate.execute { markRemoved(attachmentId, userId) }!!
            deleteNow(attachmentId, key)
        }.subscribeOn(Schedulers.boundedElastic()).then()

    /** Marks the caller's READY photo DELETING and answers its key. Locks as an upload does. */
    private fun markRemoved(attachmentId: String, userId: String): String {
        val owner = attachmentRepo.findOwner(attachmentId)
        // Someone else's photo answers exactly as a missing one: it is not the caller's to see.
        if (owner == null || owner.userId != userId) throw notFound()
        // A hidden exercise's photos are already DELETING, and its submissions cannot be loaded.
        if (attachmentRepo.lockVisibleExercise(owner.exerciseId) == null) throw notFound()
        val submission = submissionRepo.findForUpdate(owner.exerciseId, userId) ?: throw notFound()
        if (submission.status == SubmissionStatus.APPROVED) throw BadRequestException(APPROVED)
        // READY only: a PENDING row removed before its put would leave a file no row names.
        val attachment = attachmentRepo.findForUpdate(attachmentId)
        if (attachment == null || attachment.status != AttachmentStatus.READY) throw notFound()
        attachment.status = AttachmentStatus.DELETING
        photosChanged(submission)
        return attachment.objectKey
    }

    /** One try after the commit. Any failure is logged and left to the sweep. */
    private fun deleteNow(attachmentId: String, key: String) {
        if (!storage.enabled) return
        try {
            storage.delete(listOf(key))
            transactionTemplate.execute { attachmentRepo.deleteDeleting(attachmentId) }
        } catch (e: Exception) {
            log.warn("Photo {} stays DELETING for the sweep", attachmentId, e)
        }
    }

    private data class Reserved(val submissionId: String, val attachmentId: String, val objectKey: String)

    companion object {
        private val log = LoggerFactory.getLogger(AttachmentServiceImpl::class.java)

        const val JPEG = "image/jpeg"
        const val NO_PHOTOS = "This exercise does not take photos."
        const val APPROVED = "This work is approved, so its photos can no longer change."
        const val TOO_MANY = "You can add up to 5 photos."
        const val BUSY = "The server is busy. Try again in a moment."
        const val DELETED_MEANWHILE = "This exercise was deleted while the photo was uploading."
        const val NOT_FOUND = "That photo was not found."

        private val LIVE = listOf(AttachmentStatus.PENDING, AttachmentStatus.READY)

        /** Never built from the file's name. */
        fun objectKey(submissionId: String, attachmentId: String) = "submissions/$submissionId/$attachmentId.jpg"

        /**
         * 2 threads, and 8 waiting in all: Reactor's task cap is per thread, so each thread queues 4.
         * Its own pool: the shared `boundedElastic` carries every database call in the app.
         */
        internal fun newPhotoScheduler(): Scheduler = Schedulers.newBoundedElastic(
            AttachmentLimits.PHOTO_CHECKS,
            AttachmentLimits.PHOTO_CHECKS_WAITING / AttachmentLimits.PHOTO_CHECKS,
            "photo-check", 60, true
        )

        private fun busy() = ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, BUSY)

        private fun notFound() = ResourceNotFoundException(NOT_FOUND)

        private fun deletedMeanwhile() = ResponseStatusException(HttpStatus.CONFLICT, DELETED_MEANWHILE)

        private val HIDDEN_CHARACTER_TYPES = setOf(
            Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR
        ).map { it.toInt() }.toSet()

        /** The sent name for one log line: no control or line-breaking character, at most 80 characters. */
        internal fun nameForLog(name: String?): String {
            if (name == null) return "(none)"
            val cut = name.filter { Character.getType(it) !in HIDDEN_CHARACTER_TYPES }.take(80)
            return if (cut.isNotEmpty() && cut.last().isHighSurrogate()) cut.dropLast(1) else cut
        }
    }
}
