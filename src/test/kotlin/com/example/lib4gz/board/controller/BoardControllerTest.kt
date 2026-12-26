package com.example.lib4gz.board.controller

import com.example.lib4gz.board.model.entity.BoardColor
import com.example.lib4gz.board.model.entity.BoardEmoji
import com.example.lib4gz.board.model.payload.AddCommentRequest
import com.example.lib4gz.board.model.payload.BoardCommentResponse
import com.example.lib4gz.board.model.payload.BoardCourseNoteResponse
import com.example.lib4gz.board.model.payload.BoardNoteFace
import com.example.lib4gz.board.model.payload.BoardNoteResponse
import com.example.lib4gz.board.model.payload.BoardPerson
import com.example.lib4gz.board.model.payload.BoardQuote
import com.example.lib4gz.board.model.payload.BoardReactionSummary
import com.example.lib4gz.board.model.payload.BoardResponse
import com.example.lib4gz.board.model.payload.EditCommentRequest
import com.example.lib4gz.board.model.payload.EditNoteRequest
import com.example.lib4gz.board.model.payload.MoveNoteRequest
import com.example.lib4gz.board.model.payload.PinNoteRequest
import com.example.lib4gz.board.service.BoardAttachmentService
import com.example.lib4gz.board.service.BoardCommentService
import com.example.lib4gz.board.service.BoardReactionService
import com.example.lib4gz.board.service.BoardService
import com.example.lib4gz.common.config.common.PZRequestHeader
import com.example.lib4gz.common.config.error.GlobalExceptionHandler
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.paging.CursorPage
import com.example.lib4gz.exercise.model.entity.AttachmentKind
import com.example.lib4gz.exercise.model.payload.AttachmentResponse
import com.fasterxml.jackson.databind.JavaType
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.json.JsonCompareMode
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.request
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono

/** The board's routes and their answers, with a mocked service and the real error handler. */
class BoardControllerTest {

    private val service = mock(BoardService::class.java)
    private val comments = mock(BoardCommentService::class.java)
    private val reactions = mock(BoardReactionService::class.java)
    private val pictures = mock(BoardAttachmentService::class.java)
    private val mvc: MockMvc = MockMvcBuilders.standaloneSetup(BoardController(service, comments, reactions, pictures))
        .setControllerAdvice(GlobalExceptionHandler())
        .build()

    private val person = BoardPerson("usr_1", "An", null)
    private val face = BoardNoteFace("bnt_1", 120, 1380, -3.7, BoardColor.GREEN, person, 1, 2, 5)
    private val note = BoardNoteResponse(
        "bnt_1", 120, 1380, -3.7, BoardColor.GREEN, person, 0, 0, 5, "les_1", "Hi",
        emptyList(), emptyList(), emptyList(), null, canEdit = true, canDelete = true, canMove = true
    )

    private fun answer(call: MockHttpServletRequestBuilder): ResultActions {
        val started = mvc.perform(call.header(PZRequestHeader.USER_ID, "usr_1"))
            .andExpect(request().asyncStarted())
            .andReturn()
        return mvc.perform(asyncDispatch(started))
    }

    private fun pinCall(json: String) =
        post("/v1/lessons/les_1/board/notes").contentType(MediaType.APPLICATION_JSON).content(json)

    private fun pinAnswers(result: Mono<BoardNoteResponse>) {
        `when`(service.pinNote("les_1", "usr_1", PinNoteRequest(120, 1380, BoardColor.GREEN, "Hi"))).thenReturn(result)
    }

    private val body = """{"x":120,"y":1380,"color":"GREEN","content":"Hi","attachmentIds":[]}"""

    @Test
    fun `the board answers 200 with its numbers and faces`() {
        `when`(service.getBoard("les_1", "usr_1"))
            .thenReturn(Mono.just(BoardResponse(2000, 1500, 240, 20, 15, 2, 1, listOf(face))))
        answer(get("/v1/lessons/les_1/board"))
            .andExpect(status().isOk)
            .andExpect(
                content().json(
                    """{"width":2000,"height":1500,"noteSize":240,"gap":20,"maxNotes":15,"maxNotesPerPerson":2,"myNoteCount":1,
                    "notes":[{"id":"bnt_1","x":120,"y":1380,"tilt":-3.7,"color":"GREEN",
                    "author":{"id":"usr_1","name":"An","avatarUrl":null},"reactionCount":1,"commentCount":2,"createdAt":5}]}""",
                    JsonCompareMode.STRICT
                )
            )
    }

    @Test
    fun `a pin answers 201 with the note`() {
        pinAnswers(Mono.just(note))
        answer(pinCall(body))
            .andExpect(status().isCreated)
            .andExpect(
                content().json(
                    """{"id":"bnt_1","x":120,"y":1380,"tilt":-3.7,"color":"GREEN",
                    "author":{"id":"usr_1","name":"An","avatarUrl":null},"reactionCount":0,"commentCount":0,"createdAt":5,
                    "lessonId":"les_1","content":"Hi","mentions":[],"attachments":[],"reactions":[],"editedAt":null,
                    "canEdit":true,"canDelete":true,"canMove":true}""",
                    JsonCompareMode.STRICT
                )
            )
    }

    @Test
    fun `a pin needs no list of pictures`() {
        pinAnswers(Mono.just(note))
        answer(pinCall("""{"x":120,"y":1380,"color":"GREEN","content":"Hi"}""")).andExpect(status().isCreated)
    }

    /** A field left out, null, or of another JSON type than its own: never bent into one that fits. */
    @Test
    fun `a body with a missing or loose value answers 400 with a sentence and reaches no service`() {
        val pin = post("/v1/lessons/les_1/board/notes") to mapOf("x" to "120", "y" to "120", "color" to "\"GREEN\"", "content" to "\"Hi\"")
        val move = put("/v1/board-notes/bnt_1/position") to mapOf("x" to "120", "y" to "120")
        val editNote = patch("/v1/board-notes/bnt_1") to mapOf("color" to "\"GREEN\"", "content" to "\"Hi\"")
        val addComment = post("/v1/board-notes/bnt_1/comments") to mapOf("content" to "\"Hi\"")
        val editComment = patch("/v1/board-comments/bcm_1") to mapOf("content" to "\"Hi\"")
        val whole = listOf("700.7", "700.0", "7e2", "\"700\"", "\"\"", "true", "null", "[700]", "99999999999", null)
        val color = listOf("1", "\"1\"", "\"RED\"", "\"green\"", "\"\"", "true", "null", "[\"GREEN\"]", null)
        val text = listOf("1", "true", "null", "[\"Hi\"]", "{}", null)
        val ids = listOf("null", "[1]", "[null]", "\"bat_1\"")

        fun refuse(call: Pair<MockHttpServletRequestBuilder, Map<String, String>>, field: String, values: List<String?>) = values.forEach { value ->
            val fields = if (value == null) call.second - field else call.second + (field to value)
            val body = fields.entries.joinToString(",", "{", "}") { "\"${it.key}\":${it.value}" }
            val answer = mvc.perform(call.first.contentType(MediaType.APPLICATION_JSON).header(PZRequestHeader.USER_ID, "usr_1").content(body))
                .andReturn().response
            assertEquals(400, answer.status, body)
            assertTrue(answer.contentAsString.contains(GlobalExceptionHandler.UNREADABLE_REQUEST), answer.contentAsString)
        }
        for (call in listOf(pin, move)) listOf("x", "y").forEach { refuse(call, it, whole) }
        for (call in listOf(pin, editNote)) refuse(call, "color", color)
        for (call in listOf(pin, editNote, addComment, editComment)) refuse(call, "content", text)
        for (call in listOf(pin, addComment)) refuse(call, "attachmentIds", ids)
        for (call in listOf(editNote, editComment)) refuse(call, "attachmentIds", ids - "null")
        refuse(addComment, "replyToId", listOf("1", "true", "[]"))
        verifyNoInteractions(service, comments, reactions)
    }

    @Test
    fun `the notes of a course are paged, each with its lesson's title`() {
        `when`(service.pageCourseNotes("crs_1", "usr_1", "7", "abc"))
            .thenReturn(Mono.just(CursorPage(listOf(BoardCourseNoteResponse(note, "Lesson")), "next")))
        answer(get("/v1/courses/crs_1/board-notes?limit=7&cursor=abc")).andExpect(status().isOk).andExpect(
            content().json(
                """{"items":[{"note":{"id":"bnt_1","x":120,"y":1380,"tilt":-3.7,"color":"GREEN",
                "author":{"id":"usr_1","name":"An","avatarUrl":null},"reactionCount":0,"commentCount":0,"createdAt":5,
                "lessonId":"les_1","content":"Hi","mentions":[],"attachments":[],"reactions":[],"editedAt":null,
                "canEdit":true,"canDelete":true,"canMove":true},"lessonTitle":"Lesson"}],"nextCursor":"next"}""",
                JsonCompareMode.STRICT
            )
        )

        `when`(service.pageCourseNotes("crs_1", "usr_1", null, null)).thenReturn(Mono.just(CursorPage(emptyList(), null)))
        answer(get("/v1/courses/crs_1/board-notes")).andExpect(status().isOk)
            .andExpect(content().json("""{"items":[],"nextCursor":null}""", JsonCompareMode.STRICT))
    }

    @Test
    fun `the notes of a course answer 404 when it is gone, 403 to a stranger and 400 to a broken cursor`() {
        for ((error, code) in listOf(ResourceNotFoundException("This was removed.") to 404, UnauthorizedException("No.") to 403, BadRequestException("Bad.") to 400)) {
            `when`(service.pageCourseNotes("crs_1", "usr_1", null, null)).thenReturn(Mono.error(error))
            answer(get("/v1/courses/crs_1/board-notes")).andExpect(status().`is`(code))
        }
    }

    private val comment = BoardCommentResponse(
        "bcm_2", "bnt_1", person, "Hi", listOf(person), emptyList(),
        listOf(BoardReactionSummary(BoardEmoji.LIKE, 21, true, listOf(person))),
        BoardQuote("bcm_1", person, "First"), false, null, 5, canEdit = true, canDelete = true
    )
    private val commentJson = """{"id":"bcm_2","noteId":"bnt_1","author":{"id":"usr_1","name":"An","avatarUrl":null},"content":"Hi",
        "mentions":[{"id":"usr_1","name":"An","avatarUrl":null}],"attachments":[],
        "reactions":[{"emoji":"LIKE","count":21,"mine":true,"people":[{"id":"usr_1","name":"An","avatarUrl":null}]}],
        "replyTo":{"id":"bcm_1","author":{"id":"usr_1","name":"An","avatarUrl":null},"excerpt":"First"},"replyToDeleted":false,
        "editedAt":null,"createdAt":5,"canEdit":true,"canDelete":true}"""

    @Test
    fun `a note is read and edited`() {
        `when`(service.getNote("bnt_1", "usr_1")).thenReturn(Mono.just(note))
        `when`(service.editNote("bnt_1", "usr_1", EditNoteRequest("Hi", BoardColor.PINK, emptyList()))).thenReturn(Mono.just(note))
        `when`(service.editNote("bnt_1", "usr_1", EditNoteRequest("Hi", BoardColor.PINK, null))).thenReturn(Mono.just(note))
        answer(get("/v1/board-notes/bnt_1")).andExpect(status().isOk).andExpect(jsonPath("$.content").value("Hi"))
        for (body in listOf("""{"content":"Hi","color":"PINK","attachmentIds":[]}""", """{"content":"Hi","color":"PINK"}""")) {
            answer(patch("/v1/board-notes/bnt_1").contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk)
        }
    }

    @Test
    fun `comments are paged, written, edited and deleted`() {
        `when`(comments.pageComments("bnt_1", "usr_1", "7", "abc")).thenReturn(Mono.just(CursorPage(listOf(comment), "next")))
        answer(get("/v1/board-notes/bnt_1/comments?limit=7&cursor=abc")).andExpect(status().isOk)
            .andExpect(content().json("""{"items":[$commentJson],"nextCursor":"next"}""", JsonCompareMode.STRICT))

        `when`(comments.addComment("bnt_1", "usr_1", AddCommentRequest("Hi", "bcm_1"))).thenReturn(Mono.just(comment))
        answer(
            post("/v1/board-notes/bnt_1/comments").contentType(MediaType.APPLICATION_JSON)
                .content("""{"content":"Hi","replyToId":"bcm_1","attachmentIds":[]}""")
        ).andExpect(status().isCreated).andExpect(content().json(commentJson, JsonCompareMode.STRICT))

        `when`(comments.addComment("bnt_1", "usr_1", AddCommentRequest("Hi"))).thenReturn(Mono.just(comment))
        answer(post("/v1/board-notes/bnt_1/comments").contentType(MediaType.APPLICATION_JSON).content("""{"content":"Hi","replyToId":null}"""))
            .andExpect(status().isCreated)

        `when`(comments.editComment("bcm_2", "usr_1", EditCommentRequest("Hi"))).thenReturn(Mono.just(comment))
        answer(patch("/v1/board-comments/bcm_2").contentType(MediaType.APPLICATION_JSON).content("""{"content":"Hi"}"""))
            .andExpect(status().isOk)

        `when`(comments.deleteComment("bcm_2", "usr_1")).thenReturn(Mono.empty())
        answer(delete("/v1/board-comments/bcm_2")).andExpect(status().isNoContent).andExpect(content().string(""))
    }

    @Test
    fun `reactions answer 204 with no body`() {
        `when`(reactions.reactToNote("bnt_1", "usr_1", "LIKE")).thenReturn(Mono.empty())
        `when`(reactions.unreactToNote("bnt_1", "usr_1", "LIKE")).thenReturn(Mono.empty())
        `when`(reactions.reactToComment("bcm_1", "usr_1", "SAD")).thenReturn(Mono.empty())
        `when`(reactions.unreactToComment("bcm_1", "usr_1", "SAD")).thenReturn(Mono.empty())
        for (path in listOf("/v1/board-notes/bnt_1/reactions/LIKE", "/v1/board-comments/bcm_1/reactions/SAD")) {
            for (call in listOf(put(path), delete(path))) {
                answer(call).andExpect(status().isNoContent).andExpect(content().string(""))
            }
        }
    }

    @Test
    fun `a picture is uploaded as one part named file, and given up`() {
        val part = MockMultipartFile("file", "cat.jpg", "image/jpeg", byteArrayOf(1))
        val stored = AttachmentResponse("bat_1", AttachmentKind.IMAGE, "image/jpeg", 3, "https://view.test/x", 9, 5)
        `when`(pictures.upload("les_1", "usr_1", part)).thenReturn(Mono.just(stored))
        answer(multipart("/v1/lessons/les_1/board/attachments").file(part)).andExpect(status().isCreated).andExpect(
            content().json(
                """{"id":"bat_1","kind":"IMAGE","contentType":"image/jpeg","sizeBytes":3,"url":"https://view.test/x","urlExpiresAt":9,"createdAt":5}""",
                JsonCompareMode.STRICT
            )
        )
        mvc.perform(post("/v1/lessons/les_1/board/attachments").header(PZRequestHeader.USER_ID, "usr_1")).andExpect(status().isBadRequest)

        `when`(pictures.remove("bat_1", "usr_1")).thenReturn(Mono.empty())
        answer(delete("/v1/board-attachments/bat_1")).andExpect(status().isNoContent).andExpect(content().string(""))
    }

    @Test
    fun `the people are a plain list`() {
        `when`(service.findPeople("les_1", "usr_1", "a", "3")).thenReturn(Mono.just(listOf(person)))
        answer(get("/v1/lessons/les_1/board/people?q=a&limit=3")).andExpect(status().isOk)
            .andExpect(content().json("""[{"id":"usr_1","name":"An","avatarUrl":null}]""", JsonCompareMode.STRICT))
    }

    /** Every type a board call can answer, found from the controller's own methods, so a new one is checked too. */
    @Test
    fun `no answer of the board has an email anywhere`() {
        val json = ObjectMapper().registerKotlinModule()
        val seen = mutableSetOf<Class<*>>()
        val fields = mutableListOf<String>()
        fun walk(type: JavaType) {
            (0 until type.containedTypeCount()).forEach { walk(type.containedType(it)) }
            type.contentType?.let(::walk)
            if (type.isContainerType || !type.rawClass.name.startsWith("com.example.lib4gz") || type.isEnumType || !seen.add(type.rawClass)) return
            json.serializationConfig.introspect(type).findProperties().forEach {
                fields += "${type.rawClass.simpleName}.${it.name}"
                walk(it.primaryType)
            }
        }
        BoardController::class.java.declaredMethods.filterNot { it.isSynthetic }.forEach { walk(json.constructType(it.genericReturnType)) }
        assertTrue(
            seen.map { it.simpleName }.containsAll(
                listOf(
                    "BoardResponse", "BoardNoteFace", "BoardNoteResponse", "BoardCourseNoteResponse", "BoardCommentResponse", "BoardQuote",
                    "BoardReactionSummary", "BoardPerson", "CursorPage", "AttachmentResponse"
                )
            ), "$seen"
        )
        assertEquals(emptyList<String>(), fields.filter { it.contains("mail", ignoreCase = true) })
        assertEquals(listOf("BoardPerson.avatarUrl", "BoardPerson.id", "BoardPerson.name"), fields.filter { it.startsWith("BoardPerson.") }.sorted())

        val answers = listOf(
            face, note.copy(mentions = listOf(person), reactions = comment.reactions), CursorPage(listOf(comment), "next"),
            BoardResponse(2000, 1500, 240, 20, 15, 2, 1, listOf(face)), listOf(person)
        )
        answers.map(json::writeValueAsString).forEach { assertFalse(it.contains("mail", ignoreCase = true), it) }
    }

    @Test
    fun `a taken spot answers 409 with its sentence`() {
        pinAnswers(Mono.error(ResponseStatusException(HttpStatus.CONFLICT, "Someone just pinned a note here. Pick another spot.")))
        answer(pinCall(body))
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.errors[0].reason").value("Someone just pinned a note here. Pick another spot."))
    }

    @Test
    fun `a move answers 200 with the face`() {
        `when`(service.moveNote("bnt_1", "usr_1", MoveNoteRequest(120, 1380))).thenReturn(Mono.just(face))
        answer(put("/v1/board-notes/bnt_1/position").contentType(MediaType.APPLICATION_JSON).content("""{"x":120,"y":1380}"""))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.id").value("bnt_1"))
            .andExpect(jsonPath("$.commentCount").value(2))
            .andExpect(jsonPath("$.content").doesNotExist())
    }

    @Test
    fun `a delete answers 204 with no body, 404 when gone and 403 when not allowed`() {
        fun deleteAnswers(result: Mono<Void>): ResultActions {
            `when`(service.deleteNote("bnt_1", "usr_1")).thenReturn(result)
            return answer(delete("/v1/board-notes/bnt_1"))
        }
        deleteAnswers(Mono.empty()).andExpect(status().isNoContent).andExpect(content().string(""))
        deleteAnswers(Mono.error(ResourceNotFoundException("This was removed."))).andExpect(status().isNotFound)
            .andExpect(jsonPath("$.errors[0].reason").value("This was removed."))
        deleteAnswers(Mono.error(UnauthorizedException("No."))).andExpect(status().isForbidden)
    }
}
