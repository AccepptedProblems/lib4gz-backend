package com.example.lib4gz.board.service

import com.example.lib4gz.auth.service.anyValue
import com.example.lib4gz.board.FakeObjectStorage
import com.example.lib4gz.board.model.entity.BoardAttachment
import com.example.lib4gz.board.model.entity.BoardAttachmentStatus
import com.example.lib4gz.board.model.entity.BoardAttachmentStatus.DELETING
import com.example.lib4gz.board.model.entity.BoardAttachmentStatus.PENDING
import com.example.lib4gz.board.model.entity.BoardAttachmentStatus.READY
import com.example.lib4gz.board.repo.BoardAttachmentRepo
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.exercise.model.mapper.AttachmentMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`

/** Which pictures a write may take, and what it does to them, over a list of [rows]. */
class BoardPicturesTest {

    private val repo = mock(BoardAttachmentRepo::class.java)
    private val storage = FakeObjectStorage()
    private val pictures = BoardPictures(repo, AttachmentMapper(storage), storage)
    private val member = BoardMember("usr_a", "les_1", "crs_1", false)
    private val rows = mutableListOf<BoardAttachment>()

    @BeforeEach
    fun stubs() {
        `when`(repo.lockForWrite(anyValue(), anyString())).thenAnswer { call ->
            rows.filter { it.id in (call.arguments[0] as Collection<*>) || it.noteId == call.arguments[1] || it.commentId == call.arguments[1] }
        }
    }

    private fun picture(
        status: BoardAttachmentStatus = PENDING, by: String = "usr_a", lesson: String = "les_1", note: String? = null, comment: String? = null
    ) = BoardAttachment(
        uploaderId = by, lessonId = lesson, noteId = note, commentId = comment, status = status,
        objectKey = "board/x", contentType = "image/jpeg", sizeBytes = 1
    ).also { rows += it }

    private fun state() = rows.map { listOf(it.noteId, it.commentId, it.status) }

    private fun assertRefused(sentence: String, ids: List<String>) {
        val before = state()
        for (put in listOf(pictures::putOnNote, pictures::putOnComment)) {
            assertEquals(sentence, assertThrows(BadRequestException::class.java) { put("bnt_1", ids, member) }.message)
        }
        assertEquals(before, state())
    }

    @Test
    fun `a write takes the pictures it names and lets go of the ones it no longer does`() {
        val kept = picture(READY, note = "bnt_1")
        val dropped = picture(READY, note = "bnt_1")
        val fresh = picture()
        assertTrue(pictures.putOnNote("bnt_1", listOf(fresh.id, kept.id, kept.id), member))
        assertEquals(listOf("bnt_1", null, READY), listOf(kept.noteId, kept.commentId, kept.status))
        assertEquals(listOf("bnt_1", null, READY), listOf(fresh.noteId, fresh.commentId, fresh.status))
        assertEquals(null, dropped.noteId)
        assertFalse(pictures.putOnNote("bnt_1", listOf(kept.id, fresh.id), member))

        val onComment = picture()
        assertTrue(pictures.putOnComment("bcm_1", listOf(onComment.id), member))
        assertEquals(listOf(null, "bcm_1", READY), listOf(onComment.noteId, onComment.commentId, onComment.status))
        assertTrue(pictures.putOnComment("bcm_1", emptyList(), member))
        assertEquals(null, onComment.commentId)
    }

    @Test
    fun `no list leaves the pictures, and so does an empty one while storage is off`() {
        picture(READY, note = "bnt_1")
        assertFalse(pictures.putOnNote("bnt_1", null, member))
        storage.enabled = false
        assertFalse(pictures.putOnNote("bnt_1", emptyList(), member))
        assertEquals("bnt_1", rows.single().noteId)
        verifyNoInteractions(repo)
    }

    @Test
    fun `four pictures are taken and a fifth is refused, those already there counted`() {
        val five = List(5) { picture().id }
        assertRefused("You can add up to 4 pictures.", five)
        assertTrue(pictures.putOnNote("bnt_1", five.take(4), member))
        assertRefused("You can add up to 4 pictures.", five)
    }

    @Test
    fun `a picture that is not the writer's to take is refused with the others`() {
        val own = picture()
        val bad = listOf(
            picture(by = "usr_b"), picture(lesson = "les_2"), picture(DELETING), picture(READY),
            picture(READY, note = "bnt_2"), picture(READY, comment = "bcm_2")
        ).map { it.id }
        for (id in bad + listOf("bat_none", "", "bat_\u0000")) {
            assertRefused("One of the pictures is no longer there. Remove it and add it again.", listOf(own.id, id))
        }
    }

    @Test
    fun `a read asks for nothing without a target or with storage off`() {
        assertEquals(emptyMap<String, Any>(), pictures.of(emptyList()))
        storage.enabled = false
        assertEquals(emptyMap<String, Any>(), pictures.of(listOf("bnt_1")))
        verifyNoInteractions(repo)
    }
}
