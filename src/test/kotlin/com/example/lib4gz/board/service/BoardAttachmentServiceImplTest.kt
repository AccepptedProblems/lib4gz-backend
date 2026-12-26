package com.example.lib4gz.board.service

import com.example.lib4gz.auth.service.MarkingTransactionManager
import com.example.lib4gz.auth.service.anyValue
import com.example.lib4gz.board.FakeObjectStorage
import com.example.lib4gz.board.model.entity.BoardAttachment
import com.example.lib4gz.board.model.entity.BoardAttachmentStatus.DELETING
import com.example.lib4gz.board.model.entity.BoardAttachmentStatus.PENDING
import com.example.lib4gz.board.model.entity.BoardAttachmentStatus.READY
import com.example.lib4gz.board.repo.BoardAttachmentRepo
import com.example.lib4gz.board.repo.BoardNoteRepo
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.exercise.model.mapper.AttachmentMapper
import com.example.lib4gz.exercise.service.AttachmentService
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.http.HttpStatus
import org.springframework.mock.web.MockMultipartFile
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono

/** Upload and remove over a list of [rows]. The photo check itself is the exercise module's, stood in for here. */
class BoardAttachmentServiceImplTest {

    private val repo = mock(BoardAttachmentRepo::class.java)
    private val noteRepo = mock(BoardNoteRepo::class.java)
    private val enrollmentService = mock(EnrollmentService::class.java)
    private val photos = mock(AttachmentService::class.java)
    private val entityManager = mock(EntityManager::class.java)
    private val storage = FakeObjectStorage()
    private val service = BoardAttachmentServiceImpl(
        BoardAccess(noteRepo, enrollmentService), repo, photos, AttachmentMapper(storage), storage,
        TransactionTemplate(MarkingTransactionManager()), entityManager
    )
    private val rows = mutableListOf<BoardAttachment>()
    private val file = MockMultipartFile("file", "cat.jpg", "text/html", byteArrayOf(9, 9, 9, 9))

    @BeforeEach
    fun stubs() {
        `when`(noteRepo.findVisibleCourseId("les_1")).thenReturn("crs_1")
        for (user in listOf("usr_a", "usr_b")) `when`(enrollmentService.isEnrolledInCourse("crs_1", user)).thenReturn(true)
        `when`(photos.checkThen<Any>(anyValue(), anyString(), anyValue())).thenAnswer { call ->
            @Suppress("UNCHECKED_CAST")
            Mono.fromCallable { (call.arguments[2] as (ByteArray) -> Any)(byteArrayOf(1, 2, 3)) }
        }
        `when`(entityManager.persist(anyValue())).thenAnswer { rows += it.arguments[0] as BoardAttachment; null }
        `when`(repo.lockById(anyString())).thenAnswer { call -> rows.firstOrNull { it.id == call.arguments[0] } }
    }

    private fun put(status: com.example.lib4gz.board.model.entity.BoardAttachmentStatus = PENDING, noteId: String? = null) =
        BoardAttachment(
            uploaderId = "usr_a", lessonId = "les_1", noteId = noteId, status = status,
            objectKey = "board/x", contentType = "image/jpeg", sizeBytes = 1
        ).also { rows += it }

    @Test
    fun `an upload stores the checked bytes under a row of the uploader with no parent`() {
        val answer = service.upload("les_1", "usr_a", file).block()!!
        val row = rows.single()
        assertTrue(row.id.startsWith("bat_"))
        assertEquals(listOf("usr_a", "les_1", null, null, PENDING), listOf(row.uploaderId, row.lessonId, row.noteId, row.commentId, row.status))
        assertEquals("board/les_1/${row.id}.jpg", row.objectKey)
        assertEquals(setOf(row.objectKey), storage.keys)
        assertEquals(
            listOf(row.id, "image/jpeg", 3L, "https://view.test/${row.objectKey}"),
            listOf(answer.id, answer.contentType, answer.sizeBytes, answer.url)
        )
    }

    @Test
    fun `a stranger, a hidden lesson and storage that is off stop an upload before the photo check`() {
        assertThrows(UnauthorizedException::class.java) { service.upload("les_1", "usr_stranger", file).block() }
        assertThrows(ResourceNotFoundException::class.java) { service.upload("les_2", "usr_a", file).block() }
        storage.enabled = false
        val e = assertThrows(ResponseStatusException::class.java) { service.upload("les_1", "usr_a", file).block() }
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, e.statusCode)
        verifyNoInteractions(photos, entityManager)
    }

    @Test
    fun `an object that did not reach storage leaves its row to the sweep`() {
        storage.failure = IllegalStateException("R2 down")
        val e = assertThrows(ResponseStatusException::class.java) { service.upload("les_1", "usr_a", file).block() }
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, e.statusCode)
        assertEquals(DELETING, rows.single().status)
    }

    @Test
    fun `the uploader gives up a picture on nothing, and nobody else does`() {
        val picture = put()
        assertThrows(ResourceNotFoundException::class.java) { service.remove(picture.id, "usr_b").block() }
        assertEquals(PENDING, picture.status)
        service.remove(picture.id, "usr_a").block()
        assertEquals(DELETING, picture.status)
        assertThrows(ResourceNotFoundException::class.java) { service.remove(picture.id, "usr_a").block() }
        assertThrows(ResourceNotFoundException::class.java) { service.remove("bat_none", "usr_a").block() }
    }

    @Test
    fun `a picture on a note is not given up behind its back, nor any by someone who left`() {
        val used = put(READY, "bnt_1")
        assertThrows(BadRequestException::class.java) { service.remove(used.id, "usr_a").block() }
        `when`(enrollmentService.isEnrolledInCourse("crs_1", "usr_a")).thenReturn(false)
        val own = put()
        assertThrows(UnauthorizedException::class.java) { service.remove(own.id, "usr_a").block() }
        assertEquals(listOf(READY, PENDING), rows.map { it.status })
    }
}
