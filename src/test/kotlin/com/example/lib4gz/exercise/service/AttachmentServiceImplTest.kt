package com.example.lib4gz.exercise.service

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.auth.service.anyValue
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.media.RefusedUpload
import com.example.lib4gz.common.storage.ObjectStorage
import com.example.lib4gz.common.storage.StorageProperties
import com.example.lib4gz.courses.model.entity.Course
import com.example.lib4gz.courses.model.entity.Lesson
import com.example.lib4gz.courses.model.entity.Module
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.exercise.model.entity.AnswerMark
import com.example.lib4gz.exercise.model.entity.AttachmentStatus
import com.example.lib4gz.exercise.model.entity.Exercise
import com.example.lib4gz.exercise.model.entity.ExerciseType
import com.example.lib4gz.exercise.model.entity.MarkSource
import com.example.lib4gz.exercise.model.entity.Question
import com.example.lib4gz.exercise.model.entity.StudentAnswer
import com.example.lib4gz.exercise.model.entity.Submission
import com.example.lib4gz.exercise.model.entity.SubmissionAttachment
import com.example.lib4gz.exercise.model.entity.SubmissionStatus
import com.example.lib4gz.exercise.model.mapper.AttachmentMapper
import com.example.lib4gz.exercise.model.payload.UploadAttachmentResponse
import com.example.lib4gz.exercise.repo.AttachmentOwnerRow
import com.example.lib4gz.exercise.repo.ExerciseRepo
import com.example.lib4gz.exercise.repo.QuestionRepo
import com.example.lib4gz.exercise.repo.StudentAnswerRepo
import com.example.lib4gz.exercise.repo.SubmissionAttachmentRepo
import com.example.lib4gz.exercise.repo.SubmissionRepo
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.mock.web.MockMultipartFile
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException
import reactor.core.Disposable
import reactor.core.scheduler.Scheduler
import reactor.core.scheduler.Schedulers
import java.time.Duration
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Upload and remove against mocked repositories, a fake storage and a stand-in for the photo check.
 * What is proved is the order of the steps and what reaches storage; the locks themselves are proved
 * against Postgres in `exercise/repo/AttachmentDatabaseTest.kt`.
 */
class AttachmentServiceImplTest {

    /** Storage that records, and fails on demand. Any call made inside a transaction fails the test. */
    private inner class FakeStorage : ObjectStorage {
        override var enabled = true
        val puts = CopyOnWriteArrayList<Triple<String, ByteArray, String>>()
        val deletes = CopyOnWriteArrayList<List<String>>()
        var putFailure: Exception? = null
        var deleteFailure: Exception? = null
        val callsInTransaction = AtomicInteger()
        val putThreads = CopyOnWriteArrayList<String>()
        @Volatile var onPut: () -> Unit = {}

        override fun put(key: String, bytes: ByteArray, contentType: String) {
            if (!enabled) throw StorageProperties.unavailable()
            if (openTransactions.get() > 0) callsInTransaction.incrementAndGet()
            putThreads += Thread.currentThread().name
            onPut()
            putFailure?.let { throw it }
            puts += Triple(key, bytes, contentType)
        }

        override fun presignView(key: String, ttl: Duration): String {
            if (!enabled) throw StorageProperties.unavailable()
            return "https://view.test/$key?ttl=${ttl.seconds}"
        }

        override fun delete(keys: List<String>) {
            if (!enabled) throw StorageProperties.unavailable()
            if (openTransactions.get() > 0) callsInTransaction.incrementAndGet()
            deleteFailure?.let { throw it }
            deletes += keys
        }
    }

    /** Per thread: a storage call and its request's transactions always run on one thread. */
    private val openTransactions = ThreadLocal.withInitial { 0 }
    /** Transactions on the photo scheduler: the ones that reserve, publish or abandon a row. The first look's, which writes nothing, is not counted. */
    private val transactions = AtomicInteger()

    /** Runs the callback, counting the transactions open at any moment. */
    private fun countingTransactionTemplate(): TransactionTemplate {
        val tx = mock(TransactionTemplate::class.java)
        `when`(tx.execute(anyValue<TransactionCallback<Any>>())).thenAnswer {
            openTransactions.set(openTransactions.get() + 1)
            if (Thread.currentThread().name.startsWith("photo-check")) transactions.incrementAndGet()
            try {
                (it.arguments[0] as TransactionCallback<*>).doInTransaction(mock(TransactionStatus::class.java))
            } finally {
                openTransactions.set(openTransactions.get() - 1)
            }
        }
        return tx
    }

    private val exerciseRepo = mock(ExerciseRepo::class.java)
    private val submissionRepo = mock(SubmissionRepo::class.java)
    private val attachmentRepo = mock(SubmissionAttachmentRepo::class.java)
    private val studentAnswerRepo = mock(StudentAnswerRepo::class.java)
    private val questionRepo = mock(QuestionRepo::class.java)
    private val userRepo = mock(UserRepo::class.java)
    private val exerciseService = mock(ExerciseService::class.java)
    private val enrollmentService = mock(EnrollmentService::class.java)
    private val entityManager = mock(EntityManager::class.java)
    private val storage = FakeStorage()

    private val student = User(id = "usr_student", email = "s@x.com", username = "student", name = "Student")
    private val other = User(id = "usr_other", email = "o@x.com", username = "other", name = "Other")
    private val course = Course(id = "crs_1", title = "C", createdBy = other)
    private val module = Module(id = "mod_1", course = course, title = "M", orderIndex = 0)
    private val lesson = Lesson(id = "les_1", module = module, title = "L", orderIndex = 0)
    private val exercise = Exercise(
        id = "exc_1", lesson = lesson, title = "Draw a cat", type = ExerciseType.OPEN_ANSWER,
        settings = mapOf("allowPhotos" to true), orderIndex = 0
    )
    private val submission = Submission(id = "sub_1", exercise = exercise, user = student)

    /** What the photo check returns: never the bytes that were sent. */
    private val cleaned = byteArrayOf(0x11, 0x22, 0x33)
    private val sent = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05)

    /** Rows handed to `persist`, by id, so the locked read in the second transaction finds them. */
    private val persisted = ConcurrentHashMap<String, Any>()

    private var check: (String?, ByteArray) -> ByteArray = { _, _ -> cleaned }
    private val checks = AtomicInteger()
    private val schedulers = mutableListOf<Scheduler>()

    private val log = ListAppender<ILoggingEvent>()
    private val logger = LoggerFactory.getLogger(AttachmentServiceImpl::class.java) as Logger

    private fun service(scheduler: Scheduler = Schedulers.newBoundedElastic(2, 4, "photo-check-test").also { schedulers += it }) =
        AttachmentServiceImpl(
            exerciseRepo, submissionRepo, attachmentRepo, studentAnswerRepo, questionRepo, userRepo, exerciseService,
            enrollmentService, storage,
            AttachmentMapper(storage), countingTransactionTemplate(), entityManager,
            { name, bytes -> checks.incrementAndGet(); check(name, bytes) },
            scheduler
        )

    @BeforeEach
    fun stubs() {
        `when`(exerciseRepo.findById("exc_1")).thenReturn(Optional.of(exercise))
        `when`(exerciseService.getCourseIdByExercise("exc_1")).thenReturn("crs_1")
        `when`(enrollmentService.isEnrolledInCourse("crs_1", "usr_student")).thenReturn(true)
        `when`(userRepo.findById("usr_student")).thenReturn(Optional.of(student))
        `when`(attachmentRepo.lockVisibleExercise("exc_1")).thenReturn("exc_1")
        doAnswer {
            val entity = it.arguments[0]
            when (entity) {
                is Submission -> persisted[entity.id] = entity
                is SubmissionAttachment -> persisted[entity.id] = entity
                is StudentAnswer -> persisted[entity.id] = entity
            }
            null
        }.`when`(entityManager).persist(anyValue())
        `when`(attachmentRepo.findForUpdate(anyString())).thenAnswer { persisted[it.arguments[0]] as? SubmissionAttachment }
        // The second transaction's lock read finds the submission the first one created.
        `when`(submissionRepo.findForUpdate("exc_1", "usr_student")).thenAnswer {
            if (persisted.values.any { it is SubmissionAttachment }) persisted.values.filterIsInstance<Submission>().firstOrNull() else null
        }
        log.start()
        logger.addAppender(log)
    }

    @AfterEach
    fun cleanUp() {
        logger.detachAppender(log)
        schedulers.forEach { it.dispose() }
        assertEquals(0, storage.callsInTransaction.get(), "a storage call ran inside a transaction")
    }

    private fun file(name: String? = "cat.jpg", bytes: ByteArray = sent) =
        MockMultipartFile("file", name, "text/html", bytes)

    private fun upload(service: AttachmentServiceImpl = service(), name: String? = "cat.jpg"): UploadAttachmentResponse =
        service.upload("exc_1", "usr_student", file(name)).block(Duration.ofSeconds(10))!!

    private inline fun <reified T : Throwable> refused(noinline call: () -> Unit): T = assertThrows(T::class.java, call)

    /** Mockito's `eq` answers null, which a Kotlin String parameter refuses. */
    private fun same(value: String): String = org.mockito.ArgumentMatchers.eq(value) ?: value

    private fun status(e: ResponseStatusException) = HttpStatus.valueOf(e.statusCode.value())

    private fun persistedAttachments() = persisted.values.filterIsInstance<SubmissionAttachment>()

    private fun existingSubmission(status: SubmissionStatus = SubmissionStatus.DRAFT, photos: Long = 0) {
        submission.status = status
        `when`(submissionRepo.findByExercise_IdAndUser_Id("exc_1", "usr_student")).thenReturn(submission)
        `when`(submissionRepo.findForUpdate("exc_1", "usr_student")).thenReturn(submission)
        `when`(attachmentRepo.countBySubmission_IdAndStatusIn(anyString(), anyValue())).thenReturn(photos)
    }

    /** Nothing was decoded, nothing reserved, nothing stored. */
    private fun nothingHappened() {
        assertEquals(0, checks.get(), "the photo check ran")
        assertEquals(0, transactions.get(), "a transaction ran")
        assertTrue(storage.puts.isEmpty(), "something reached storage")
    }

    // Item 1

    @Test
    fun `storage off answers 503 before anything else`() {
        storage.enabled = false
        val e = refused<ResponseStatusException> { upload() }
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, status(e))
        assertEquals("Photo uploads are not available right now.", e.reason)
        nothingHappened()
        assertTrue(mockingDetails(exerciseRepo).invocations.isEmpty(), "the exercise was read")
    }

    // Item 2

    @Test
    fun `a missing exercise is a 404, an unenrolled caller a 403, both before any decoding`() {
        `when`(exerciseRepo.findById("exc_1")).thenReturn(Optional.empty())
        refused<ResourceNotFoundException> { upload() }
        `when`(exerciseRepo.findById("exc_1")).thenReturn(Optional.of(exercise))
        `when`(enrollmentService.isEnrolledInCourse("crs_1", "usr_student")).thenReturn(false)
        refused<UnauthorizedException> { upload() }
        nothingHappened()
    }

    @Test
    fun `an exercise of another type, or with photos off or unset, is a 400 before any decoding`() {
        for (settings in listOf(mapOf("allowPhotos" to false), emptyMap(), mapOf("allowPhotos" to "true"))) {
            `when`(exerciseRepo.findById("exc_1")).thenReturn(Optional.of(exercise.copy(settings = settings)))
            assertEquals(AttachmentServiceImpl.NO_PHOTOS, refused<BadRequestException> { upload() }.message)
        }
        `when`(exerciseRepo.findById("exc_1")).thenReturn(Optional.of(exercise.copy(type = ExerciseType.TEXT_ANSWER)))
        assertEquals(AttachmentServiceImpl.NO_PHOTOS, refused<BadRequestException> { upload() }.message)
        nothingHappened()
    }

    @Test
    fun `approved work is refused before any decoding`() {
        existingSubmission(SubmissionStatus.APPROVED)
        assertEquals(AttachmentServiceImpl.APPROVED, refused<BadRequestException> { upload() }.message)
        nothingHappened()
    }

    @Test
    fun `a sixth photo is refused before any decoding`() {
        existingSubmission(photos = 5)
        assertEquals("You can add up to 5 photos.", refused<BadRequestException> { upload() }.message)
        nothingHappened()
        verify(attachmentRepo).countBySubmission_IdAndStatusIn("sub_1", listOf(AttachmentStatus.PENDING, AttachmentStatus.READY))
    }

    // Item 4 repeats item 2's two refusals under the lock

    @Test
    fun `approval landing during the check is refused under the lock, with nothing stored`() {
        existingSubmission()
        check = { _, _ -> submission.status = SubmissionStatus.APPROVED; cleaned }
        assertEquals(AttachmentServiceImpl.APPROVED, refused<BadRequestException> { upload() }.message)
        verify(submissionRepo).findForUpdate("exc_1", "usr_student")
        assertTrue(persistedAttachments().isEmpty())
        assertTrue(storage.puts.isEmpty())
    }

    @Test
    fun `a fifth photo landing during the check makes this one the sixth, refused under the lock`() {
        existingSubmission(photos = 4)
        check = { _, _ ->
            `when`(attachmentRepo.countBySubmission_IdAndStatusIn(anyString(), anyValue())).thenReturn(5L)
            cleaned
        }
        assertEquals(AttachmentServiceImpl.TOO_MANY, refused<BadRequestException> { upload() }.message)
        verify(submissionRepo).findForUpdate("exc_1", "usr_student")
        assertTrue(persistedAttachments().isEmpty())
        assertTrue(storage.puts.isEmpty())
    }

    // Item 3

    @Test
    fun `a refused file is a 400 with its sentence and one warning line, leaving no row`() {
        val name = "evil\r\nERROR forged line\u2028\u202Egpj." + "x".repeat(200) + ".exe.jpg"
        check = { _, _ -> throw RefusedUpload(RefusedUpload.Reason.NAME) }
        assertEquals("Only photo files can be uploaded.", refused<BadRequestException> { upload(name = name) }.message)

        check = { _, _ -> throw RefusedUpload(RefusedUpload.Reason.SCRIPT) }
        assertEquals("This file is not a photo. Only photos can be uploaded.", refused<BadRequestException> { upload() }.message)

        assertEquals(0, transactions.get())
        assertTrue(storage.puts.isEmpty())
        val warnings = log.list.filter { it.level == Level.WARN }
        assertEquals(2, warnings.size, "one warning per refusal")
        val first = warnings[0].formattedMessage
        for (piece in listOf("usr_student", "exc_1", "NAME", "bytes 5")) assertTrue(first.contains(piece), "$piece missing from: $first")
        assertFalse(first.any { Character.getType(it) in setOf(Character.CONTROL.toInt(), Character.FORMAT.toInt(), Character.LINE_SEPARATOR.toInt()) })
        val loggedName = first.substringAfter("name \"").removeSuffix("\"")
        assertEquals(80, loggedName.length)
        assertTrue(loggedName.startsWith("evilERROR forged linegpj.xx"))
        assertFalse(first.contains(String(sent, Charsets.ISO_8859_1)), "the bytes were logged")
    }

    @Test
    fun `any other failure of the check, an OutOfMemoryError included, is a 503 busy leaving no row`() {
        for (failure in listOf(OutOfMemoryError("Java heap space"), IllegalStateException("decoder broke"))) {
            check = { _, _ -> throw failure }
            val e = refused<ResponseStatusException> { upload() }
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, status(e))
            assertEquals("The server is busy. Try again in a moment.", e.reason)
        }
        assertEquals(0, transactions.get())
        assertTrue(persisted.isEmpty())
        assertTrue(storage.puts.isEmpty())
    }

    /**
     * Two checks run and eight wait on the real scheduler, every one held on a latch; the eleventh
     * answers 503 at once. Reactor's task cap is per thread: `newBoundedElastic(2, 8)` would let 16 wait.
     */
    @Test
    fun `a full queue answers 503 busy at once, and the waiting uploads finish`() {
        val release = CountDownLatch(1)
        val running = AtomicInteger()
        check = { _, _ -> running.incrementAndGet(); release.await(); cleaned }
        val photoScheduler = CountingScheduler(AttachmentServiceImpl.newPhotoScheduler().also { schedulers += it })
        val service = service(photoScheduler)
        val done = CopyOnWriteArrayList<UploadAttachmentResponse>()
        val failed = CopyOnWriteArrayList<Throwable>()
        val finished = CountDownLatch(10)
        repeat(10) {
            service.upload("exc_1", "usr_student", file()).subscribe(
                { done += it; finished.countDown() }, { failed += it; finished.countDown() }
            )
        }
        // All ten handed to the scheduler, two of them running.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while ((photoScheduler.accepted.get() < 10 || running.get() < 2) && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(10, photoScheduler.accepted.get())
        assertEquals(2, running.get())

        val started = System.nanoTime()
        val e = refused<ResponseStatusException> { service.upload("exc_1", "usr_student", file()).block(Duration.ofSeconds(5)) }
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, status(e))
        assertEquals(AttachmentServiceImpl.BUSY, e.reason)
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(2), "the busy answer waited")
        assertTrue(failed.isEmpty(), "a waiting upload failed: $failed")

        release.countDown()
        assertTrue(finished.await(10, TimeUnit.SECONDS))
        assertEquals(10, done.size, "failed: $failed")
        assertEquals(10, storage.puts.size)
        assertEquals(10, checks.get())
    }

    /** The real scheduler, counting the tasks it accepted. Its own queue still decides what is refused. */
    private class CountingScheduler(private val real: Scheduler) : Scheduler by real {
        val accepted = AtomicInteger()
        // A callable source is scheduled straight on the scheduler, anything else through a worker.
        override fun schedule(task: Runnable): Disposable = real.schedule(task).also { accepted.incrementAndGet() }
        override fun createWorker(): Scheduler.Worker {
            val worker = real.createWorker()
            return object : Scheduler.Worker by worker {
                override fun schedule(task: Runnable): Disposable = worker.schedule(task).also { accepted.incrementAndGet() }
            }
        }
    }

    // Items 4 to 6

    @Test
    fun `a first upload creates the DRAFT submission and stores exactly the bytes the check returned`() {
        val answer = upload()

        val created = persisted.values.filterIsInstance<Submission>().single()
        assertEquals(SubmissionStatus.DRAFT, created.status)
        assertEquals(created.id, answer.submissionId)
        val row = persistedAttachments().single()
        assertEquals(AttachmentStatus.READY, row.status)
        assertEquals("submissions/${created.id}/${row.id}.jpg", row.objectKey)
        assertEquals("image/jpeg", row.contentType)
        assertEquals(cleaned.size.toLong(), row.sizeBytes)

        val (key, bytes, type) = storage.puts.single()
        assertEquals(row.objectKey, key)
        assertArrayEquals(cleaned, bytes)
        assertEquals("image/jpeg", type)

        assertEquals(row.id, answer.attachment.id)
        assertEquals("https://view.test/${row.objectKey}?ttl=21600", answer.attachment.url)
        assertEquals("image/jpeg", answer.attachment.contentType)
        assertTrue(answer.attachment.urlExpiresAt > System.currentTimeMillis() + Duration.ofHours(5).toMillis())
        assertEquals(2, transactions.get())
    }

    @Test
    fun `a later upload locks the existing submission and creates none`() {
        existingSubmission(photos = 4)
        val answer = upload()
        assertEquals("sub_1", answer.submissionId)
        // Once in each transaction.
        verify(submissionRepo, times(2)).findForUpdate("exc_1", "usr_student")
        assertTrue(persisted.values.none { it is Submission })
        assertEquals(AttachmentStatus.READY, persistedAttachments().single().status)
    }

    @Test
    fun `an exercise hidden before the first transaction is a 409 with no row and nothing stored`() {
        existingSubmission()
        `when`(attachmentRepo.lockVisibleExercise("exc_1")).thenReturn(null)
        val e = refused<ResponseStatusException> { upload() }
        assertEquals(HttpStatus.CONFLICT, status(e))
        assertEquals(AttachmentServiceImpl.DELETED_MEANWHILE, e.reason)
        verify(submissionRepo, never()).findForUpdate(anyString(), anyString())
        assertTrue(persisted.isEmpty())
        assertTrue(storage.puts.isEmpty())
    }

    @Test
    fun `an exercise hidden before the second transaction leaves the row DELETING and answers 409`() {
        `when`(attachmentRepo.lockVisibleExercise("exc_1")).thenReturn("exc_1", null)
        val e = refused<ResponseStatusException> { upload() }
        assertEquals(HttpStatus.CONFLICT, status(e))
        val row = persistedAttachments().single()
        verify(attachmentRepo).markPendingDeleting(same(row.id), anyLong())
        verify(attachmentRepo, never()).findForUpdate(anyString())
        assertEquals(AttachmentStatus.PENDING, row.status, "only the bulk update may change it")
    }

    @Test
    fun `a row a delete already marked is never made READY`() {
        doAnswer {
            (persisted[it.arguments[0]] as? SubmissionAttachment)?.also { row -> row.status = AttachmentStatus.DELETING }
        }.`when`(attachmentRepo).findForUpdate(anyString())
        assertEquals(HttpStatus.CONFLICT, status(refused<ResponseStatusException> { upload() }))
        assertEquals(AttachmentStatus.DELETING, persistedAttachments().single().status)
    }

    @Test
    fun `approval landing during the put leaves the row DELETING, never READY, and answers the approved refusal`() {
        existingSubmission()
        storage.onPut = { submission.status = SubmissionStatus.APPROVED }
        assertEquals(AttachmentServiceImpl.APPROVED, refused<BadRequestException> { upload() }.message)
        val row = persistedAttachments().single()
        verify(attachmentRepo).markPendingDeleting(same(row.id), anyLong())
        assertEquals(AttachmentStatus.PENDING, row.status, "only the bulk update may change it")
        // The submission's lock decided it, before the attachment row was read.
        verify(submissionRepo, times(2)).findForUpdate("exc_1", "usr_student")
        verify(attachmentRepo, never()).findForUpdate(anyString())
    }

    @Test
    fun `put runs on a photo-check thread, never on the shared pool`() {
        upload()
        assertEquals(1, storage.putThreads.size)
        assertTrue(storage.putThreads.single().startsWith("photo-check"), "put ran on ${storage.putThreads.single()}")
    }

    /** A slow store holds the 2 photo threads and nothing else; the 11th upload answers busy at once. */
    @Test
    fun `a slow put holds at most 2 threads while the 11th upload answers 503 busy`() {
        val release = CountDownLatch(1)
        val inPut = AtomicInteger()
        val mostInPut = AtomicInteger()
        storage.onPut = {
            mostInPut.accumulateAndGet(inPut.incrementAndGet()) { a, b -> maxOf(a, b) }
            try { release.await() } finally { inPut.decrementAndGet() }
        }
        val photoScheduler = CountingScheduler(AttachmentServiceImpl.newPhotoScheduler().also { schedulers += it })
        val service = service(photoScheduler)
        val done = CopyOnWriteArrayList<UploadAttachmentResponse>()
        val failed = CopyOnWriteArrayList<Throwable>()
        val finished = CountDownLatch(10)
        repeat(10) {
            service.upload("exc_1", "usr_student", file()).subscribe(
                { done += it; finished.countDown() }, { failed += it; finished.countDown() }
            )
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while ((photoScheduler.accepted.get() < 10 || inPut.get() < 2) && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(10, photoScheduler.accepted.get())
        assertEquals(2, inPut.get())
        assertEquals(2, checks.get(), "only the two running uploads were checked")

        val started = System.nanoTime()
        val e = refused<ResponseStatusException> { service.upload("exc_1", "usr_student", file()).block(Duration.ofSeconds(5)) }
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, status(e))
        assertEquals(AttachmentServiceImpl.BUSY, e.reason)
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(2), "the busy answer waited")

        release.countDown()
        assertTrue(finished.await(10, TimeUnit.SECONDS))
        assertEquals(10, done.size, "failed: $failed")
        assertEquals(2, mostInPut.get())
        assertTrue(storage.putThreads.all { it.startsWith("photo-check") })
    }

    // Item 7

    @Test
    fun `a failed put, of any kind, marks the row DELETING and answers 503`() {
        for (failure in listOf(StorageProperties.unavailable(), IllegalStateException("socket closed"))) {
            persisted.clear()
            storage.putFailure = failure
            val e = refused<ResponseStatusException> { upload() }
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, status(e))
            assertEquals("Photo uploads are not available right now.", e.reason)
            val row = persistedAttachments().single()
            verify(attachmentRepo).markPendingDeleting(same(row.id), anyLong())
        }
        verify(attachmentRepo, never()).findForUpdate(anyString())
        verify(attachmentRepo, never()).deleteDeleting(anyString())
    }

    // Remove

    private fun ownedAttachment(owner: String = "usr_student", status: AttachmentStatus = AttachmentStatus.READY): SubmissionAttachment {
        val row = SubmissionAttachment(
            id = "att_1", submission = submission, status = status,
            objectKey = "submissions/sub_1/att_1.jpg", contentType = "image/jpeg", sizeBytes = 3
        )
        `when`(attachmentRepo.findOwner("att_1")).thenReturn(AttachmentOwnerRow("exc_1", owner))
        `when`(submissionRepo.findForUpdate("exc_1", owner)).thenReturn(submission)
        doAnswer { row }.`when`(attachmentRepo).findForUpdate("att_1")
        return row
    }

    private fun remove(userId: String = "usr_student") = service().remove("att_1", userId).block(Duration.ofSeconds(10))

    @Test
    fun `removing marks the row DELETING, deletes the object after the commit, then the row`() {
        val row = ownedAttachment()
        remove()
        assertEquals(AttachmentStatus.DELETING, row.status)
        assertEquals(listOf(listOf("submissions/sub_1/att_1.jpg")), storage.deletes.toList())
        verify(attachmentRepo).deleteDeleting("att_1")
    }

    @Test
    fun `another person's photo answers exactly as a missing one`() {
        ownedAttachment(owner = "usr_other")
        val notYours = refused<ResourceNotFoundException> { remove() }
        `when`(attachmentRepo.findOwner("att_1")).thenReturn(null)
        val missing = refused<ResourceNotFoundException> { remove() }
        assertEquals(missing.message, notYours.message)
        assertEquals(AttachmentServiceImpl.NOT_FOUND, notYours.message)
        verify(submissionRepo, never()).findForUpdate(anyString(), anyString())
        assertTrue(storage.deletes.isEmpty())
    }

    @Test
    fun `a photo under a hidden exercise answers as a missing one`() {
        val row = ownedAttachment()
        `when`(attachmentRepo.lockVisibleExercise("exc_1")).thenReturn(null)
        assertEquals(AttachmentServiceImpl.NOT_FOUND, refused<ResourceNotFoundException> { remove() }.message)
        verify(submissionRepo, never()).findForUpdate(anyString(), anyString())
        assertEquals(AttachmentStatus.READY, row.status)
    }

    @Test
    fun `a photo of approved work cannot be removed`() {
        val row = ownedAttachment()
        submission.status = SubmissionStatus.APPROVED
        assertEquals(AttachmentServiceImpl.APPROVED, refused<BadRequestException> { remove() }.message)
        assertEquals(AttachmentStatus.READY, row.status)
        assertTrue(storage.deletes.isEmpty())
    }

    @Test
    fun `a failed delete is logged and leaves the DELETING row for the sweep`() {
        val row = ownedAttachment()
        storage.deleteFailure = IllegalStateException("R2 down")
        remove()
        assertEquals(AttachmentStatus.DELETING, row.status)
        verify(attachmentRepo, never()).deleteDeleting(anyString())
        assertEquals(1, log.list.count { it.level == Level.WARN })
    }

    @Test
    fun `a photo still uploading or already being deleted answers as a missing one and touches no storage`() {
        for (state in listOf(AttachmentStatus.PENDING, AttachmentStatus.DELETING)) {
            val row = ownedAttachment(status = state)
            assertEquals(AttachmentServiceImpl.NOT_FOUND, refused<ResourceNotFoundException> { remove() }.message)
            assertEquals(state, row.status)
        }
        assertTrue(storage.deletes.isEmpty())
        verify(attachmentRepo, never()).deleteDeleting(anyString())
    }

    // A photo added or taken away changes the answer

    private val question = Question(id = "qst_1", exerciseId = "exc_1", content = "Q", orderIndex = 0)

    private fun changeByUpload(status: SubmissionStatus) {
        existingSubmission(status)
        upload()
    }

    private fun changeByRemove(status: SubmissionStatus) {
        ownedAttachment()
        submission.status = status
        remove()
    }

    /** Both ways a submission's photos change: an upload becoming READY, and a remove. */
    private val changes: List<(SubmissionStatus) -> Unit> = listOf(::changeByUpload, ::changeByRemove)

    private fun markedAnswer(): StudentAnswer {
        val answer = StudentAnswer(
            question = question, submission = submission, answer = "a", teacherComment = "Nice",
            mark = AnswerMark.RIGHT, markSource = MarkSource.TEACHER, answeredAt = 100
        )
        `when`(studentAnswerRepo.findBySubmissionIdInOrderedFetchQuestion(listOf("sub_1"))).thenReturn(listOf(answer))
        return answer
    }

    private fun state(a: StudentAnswer) = listOf(a.answer, a.teacherComment, a.mark, a.markSource, a.answeredAt)

    private fun persistedAnswers() = persisted.values.filterIsInstance<StudentAnswer>()

    private fun assertMarkGone(status: SubmissionStatus) {
        for (change in changes) {
            val answer = markedAnswer()

            change(status)

            assertEquals(null, answer.mark)
            assertEquals(null, answer.markSource)
            assertTrue(answer.answeredAt > 100)
            assertEquals("a", answer.answer)
            assertEquals("Nice", answer.teacherComment)
        }
    }

    @Test
    fun `a photo change on handed-in work clears the mark and moves answeredAt, text and comment stay`() =
        assertMarkGone(SubmissionStatus.SUBMITTED)

    @Test
    fun `a photo change on work sent back for revision clears the mark too`() =
        assertMarkGone(SubmissionStatus.NEEDS_REVISION)

    @Test
    fun `a photo change on handed-in work with no answer row creates one with no text`() {
        `when`(questionRepo.findByExerciseIdOrderByOrderIndexAsc("exc_1")).thenReturn(listOf(question))
        for (change in changes) {
            persisted.clear()

            change(SubmissionStatus.SUBMITTED)

            val row = persistedAnswers().single()
            assertEquals(question, row.question)
            assertEquals(null, row.answer)
            assertTrue(row.submission === submission)
        }
    }

    @Test
    fun `a photo change on a draft moves answeredAt too`() = assertMarkGone(SubmissionStatus.DRAFT)

    @Test
    fun `a photo change on a draft with no answer row creates none`() {
        `when`(questionRepo.findByExerciseIdOrderByOrderIndexAsc("exc_1")).thenReturn(listOf(question))
        for (change in changes) change(SubmissionStatus.DRAFT)

        assertTrue(persistedAnswers().isEmpty())
    }

    @Test
    fun `a refused photo change leaves the marks`() {
        val answer = markedAnswer()
        val before = state(answer)

        // Approved before a remove, and approved while an upload was being stored.
        refused<BadRequestException> { changeByRemove(SubmissionStatus.APPROVED) }
        storage.onPut = { submission.status = SubmissionStatus.APPROVED }
        refused<BadRequestException> { changeByUpload(SubmissionStatus.SUBMITTED) }
        storage.onPut = {}

        // A row no longer PENDING on publish.
        doAnswer {
            (persisted[it.arguments[0]] as? SubmissionAttachment)?.also { row -> row.status = AttachmentStatus.DELETING }
        }.`when`(attachmentRepo).findForUpdate(anyString())
        refused<ResponseStatusException> { changeByUpload(SubmissionStatus.SUBMITTED) }

        // A photo not READY on remove.
        ownedAttachment(status = AttachmentStatus.PENDING)
        submission.status = SubmissionStatus.SUBMITTED
        refused<ResourceNotFoundException> { remove() }

        assertEquals(before, state(answer))
        assertTrue(mockingDetails(studentAnswerRepo).invocations.isEmpty())
    }

    @Test
    fun `the answers are loaded only after the submission is locked`() {
        markedAnswer()

        changeByUpload(SubmissionStatus.SUBMITTED)

        val order = inOrder(submissionRepo, studentAnswerRepo)
        order.verify(submissionRepo, times(2)).findForUpdate("exc_1", "usr_student")
        order.verify(studentAnswerRepo).findBySubmissionIdInOrderedFetchQuestion(listOf("sub_1"))
    }

    @Test
    fun `the name in a log line keeps no control character and at most 80 characters`() {
        assertEquals("(none)", AttachmentServiceImpl.nameForLog(null))
        assertEquals("a.jpgb", AttachmentServiceImpl.nameForLog("a.jpg\nb"))
        assertEquals("ab", AttachmentServiceImpl.nameForLog("a\u0000\u001B\u007F\u0085\u2028\u2029\u200Eb"))
        assertEquals(80, AttachmentServiceImpl.nameForLog("y".repeat(500)).length)
        // A pair cut in half loses its first half rather than leave a broken character.
        assertEquals(79, AttachmentServiceImpl.nameForLog("y".repeat(79) + "\uD83D\uDE00").length)
    }
}
