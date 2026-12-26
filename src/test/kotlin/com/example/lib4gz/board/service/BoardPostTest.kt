package com.example.lib4gz.board.service

import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.auth.service.MarkingTransactionManager
import com.example.lib4gz.auth.service.RecordingNotifier
import com.example.lib4gz.auth.service.anyValue
import com.example.lib4gz.auth.service.passThroughTransactionTemplate
import com.example.lib4gz.board.FakeObjectStorage
import com.example.lib4gz.board.model.entity.BoardAttachment
import com.example.lib4gz.board.model.entity.BoardComment
import com.example.lib4gz.board.model.entity.BoardEmoji
import com.example.lib4gz.board.model.entity.BoardReaction
import com.example.lib4gz.board.model.mapper.BoardMapper
import com.example.lib4gz.board.model.payload.AddCommentRequest
import com.example.lib4gz.board.model.payload.EditCommentRequest
import com.example.lib4gz.board.repo.BoardAttachmentRepo
import com.example.lib4gz.board.repo.BoardCommentRepo
import com.example.lib4gz.board.repo.BoardCommentRow
import com.example.lib4gz.board.repo.BoardNoteRepo
import com.example.lib4gz.board.repo.BoardNoticeTitles
import com.example.lib4gz.board.repo.BoardPeopleRepo
import com.example.lib4gz.board.repo.BoardPersonRow
import com.example.lib4gz.board.repo.BoardPictureRow
import com.example.lib4gz.board.repo.BoardPlace
import com.example.lib4gz.board.repo.BoardReactionRepo
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.courses.model.entity.Course
import com.example.lib4gz.courses.model.entity.Enrollment
import com.example.lib4gz.courses.model.entity.EnrollmentRole
import com.example.lib4gz.courses.model.entity.EnrollmentStatus
import com.example.lib4gz.courses.model.mapper.EnrollmentMapper
import com.example.lib4gz.courses.repo.CourseRepo
import com.example.lib4gz.courses.repo.EnrollmentRepo
import com.example.lib4gz.courses.service.EnrollmentServiceImpl
import com.example.lib4gz.exercise.model.mapper.AttachmentMapper
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.transaction.support.TransactionTemplate
import reactor.core.publisher.Mono
import java.sql.SQLException
import java.util.Optional

/**
 * Who may comment and react, and what is refused, against repositories that keep [comments] and [reactions]
 * in lists. Who is a member is decided by the real enrolment service. The locks, the page and the SQL are
 * `BoardDatabaseTest`'s.
 */
class BoardPostTest {

    private val noteRepo = mock(BoardNoteRepo::class.java)
    private val commentRepo = mock(BoardCommentRepo::class.java)
    private val reactionRepo = mock(BoardReactionRepo::class.java)
    private val peopleRepo = mock(BoardPeopleRepo::class.java)
    private val enrollmentRepo = mock(EnrollmentRepo::class.java)
    private val courseRepo = mock(CourseRepo::class.java)
    private val userRepo = mock(UserRepo::class.java)
    private val entityManager = mock(EntityManager::class.java)

    private val enrollmentService = EnrollmentServiceImpl(
        enrollmentRepo, courseRepo, userRepo, EnrollmentMapper(), passThroughTransactionTemplate(), RecordingNotifier().mock
    )
    private val access = BoardAccess(noteRepo, enrollmentService)
    private val transactions = TransactionTemplate(MarkingTransactionManager())
    private val attachmentRepo = mock(BoardAttachmentRepo::class.java)
    private val storage = FakeObjectStorage()
    private val pictures = BoardPictures(attachmentRepo, AttachmentMapper(storage), storage)
    private val notifier = RecordingNotifier()
    private val commentService = BoardCommentServiceImpl(
        access, noteRepo, commentRepo, userRepo, BoardPostReader(noteRepo, commentRepo, reactionRepo, peopleRepo, pictures, BoardMapper()),
        BoardTextRules(enrollmentService), pictures, BoardNotices(noteRepo, enrollmentService, notifier.mock), transactions, entityManager
    )
    private val reactionService = BoardReactionServiceImpl(access, reactionRepo, userRepo, transactions, entityManager)

    private val creator = user("usr_creator")
    private val teacher = user("usr_teacher")
    private val learner = user("usr_learner")
    private val classmate = user("usr_classmate")
    private val stranger = user("usr_stranger")
    private val course = Course(id = "crs_1", title = "C", createdBy = creator)

    private val comments = mutableListOf<BoardComment>()
    private val reactions = mutableListOf<BoardReaction>()
    private val stored = mutableListOf<BoardAttachment>()

    private fun user(id: String) = User(id = id, email = "$id@x.com", username = id, name = "Name $id")

    /** Notes bnt_1 and bnt_2 lie on one board. The classmate wrote both. */
    @BeforeEach
    fun stubs() {
        `when`(courseRepo.findById("crs_1")).thenReturn(Optional.of(course))
        for ((user, role) in listOf(teacher to EnrollmentRole.TEACHER, learner to EnrollmentRole.LEARNER, classmate to EnrollmentRole.LEARNER)) {
            `when`(enrollmentRepo.findActiveEnrollment("crs_1", user.id))
                .thenReturn(Enrollment(course = course, user = user, role = role, status = EnrollmentStatus.ACTIVE))
        }
        for (user in listOf(creator, teacher, learner, classmate, stranger)) `when`(userRepo.getReferenceById(user.id)).thenReturn(user)
        for (note in listOf("bnt_1", "bnt_2")) {
            `when`(noteRepo.findVisiblePlace(note)).thenReturn(place())
            `when`(noteRepo.holdNote(note)).thenReturn(note)
            `when`(noteRepo.findNoticeTitles(note)).thenReturn(BoardNoticeTitles("Course", "Lesson", "usr_classmate"))
        }
        `when`(noteRepo.findVisibleCourseId("les_1")).thenReturn("crs_1")
        `when`(noteRepo.findVisiblePlaceOfComment(anyString())).thenAnswer { find(it.arguments[0])?.let { place() } }
        `when`(attachmentRepo.lockForWrite(anyValue(), anyString())).thenAnswer { call ->
            stored.filter { it.id in (call.arguments[0] as Collection<*>) || it.commentId == call.arguments[1] }
        }
        `when`(attachmentRepo.findShown(anyValue())).thenAnswer { call ->
            stored.filter { it.commentId in (call.arguments[0] as Collection<*>) }
                .map { BoardPictureRow(it.id, it.commentId!!, it.objectKey, it.contentType, it.sizeBytes, it.createdAt) }
        }
        `when`(noteRepo.holdNoteOfComment(anyString())).thenAnswer { find(it.arguments[0])?.noteId }
        `when`(commentRepo.findNoteId(anyString())).thenAnswer { find(it.arguments[0])?.noteId }
        `when`(commentRepo.lockById(anyString())).thenAnswer { find(it.arguments[0]) }
        `when`(commentRepo.findRow(anyString())).thenAnswer { find(it.arguments[0])?.let(::row) }
        `when`(commentRepo.delete(anyValue())).thenAnswer { comments.remove(it.arguments[0]); null }
        `when`(peopleRepo.findPeople(anyValue())).thenAnswer { call ->
            (call.arguments[0] as Collection<*>).map { BoardPersonRow("$it", "Name $it", "$it", null) }
        }
        `when`(reactionRepo.has(anyString(), anyString(), anyValue())).thenAnswer { call -> reactions.any { same(it, call.arguments) } }
        `when`(reactionRepo.remove(anyString(), anyString(), anyValue())).thenAnswer { call ->
            if (reactions.removeIf { same(it, call.arguments) }) 1 else 0
        }
        `when`(entityManager.persist(anyValue())).thenAnswer {
            when (val row = it.arguments[0]) {
                is BoardComment -> comments += row
                is BoardReaction -> reactions += row
            }
            null
        }
    }

    private fun place() = object : BoardPlace {
        override val lessonId = "les_1"
        override val courseId = "crs_1"
    }

    private fun upload(by: User = learner) = BoardAttachment(
        uploaderId = by.id, lessonId = "les_1", objectKey = "board/x", contentType = "image/jpeg", sizeBytes = 1
    ).also { stored += it }.id

    private fun find(id: Any) = comments.firstOrNull { it.id == id }

    private fun same(r: BoardReaction, key: Array<Any?>) = (r.noteId ?: r.commentId) == key[0] && r.user.id == key[1] && r.emoji == key[2]

    private fun row(c: BoardComment): BoardCommentRow {
        val original = c.replyToId?.let(::find)
        return BoardCommentRow(
            c.id, c.noteId, c.author.id, c.author.name, c.author.username, null, c.content, c.isReply, original?.id,
            original?.author?.id, original?.author?.name, original?.author?.username, null, original?.content, c.editedAt, c.createdAt
        )
    }

    private fun put(by: User, note: String = "bnt_1", text: String = "text") =
        BoardComment(noteId = note, author = by, content = text).also { comments += it }

    private fun add(by: User, text: String = "Hi", replyTo: String? = null, note: String = "bnt_1", pictures: List<String> = emptyList()) =
        commentService.addComment(note, by.id, AddCommentRequest(text, replyTo, pictures)).block()!!

    private fun edit(comment: BoardComment, by: User, text: String = "new", pictures: List<String>? = null) =
        commentService.editComment(comment.id, by.id, EditCommentRequest(text, pictures)).block()!!

    private fun delete(comment: BoardComment, by: User) = commentService.deleteComment(comment.id, by.id).block()

    private fun assertRefused(call: () -> Any?) = assertThrows(UnauthorizedException::class.java) { call() }

    private fun assertBad(sentence: String, call: () -> Any?) =
        assertEquals(sentence, assertThrows(BadRequestException::class.java) { call() }.message)

    private fun assertRemoved(call: () -> Any?) =
        assertEquals("This was removed.", assertThrows(ResourceNotFoundException::class.java) { call() }.message)

    private fun broken(sqlState: String) = DataIntegrityViolationException("x", RuntimeException(SQLException("y", sqlState)))

    // Comments

    @Test
    fun `a member comments, as typed`() {
        val response = add(learner, " **Hi** <@usr_creator> ")
        val stored = comments.single()
        assertEquals(" **Hi** <@usr_creator> ", stored.content)
        assertEquals(stored.id, response.id)
        assertTrue(response.id.startsWith("bcm_"))
        assertEquals(listOf("bnt_1", "usr_learner", " **Hi** <@usr_creator> "), listOf(response.noteId, response.author.id, response.content))
        assertEquals(listOf("usr_creator"), response.mentions.map { it.id })
        assertEquals(listOf(true, true, false), listOf(response.canEdit, response.canDelete, response.replyToDeleted))
        assertNull(response.replyTo)
        assertNull(response.editedAt)
    }

    @Test
    fun `a reply quotes the start of its original and names whom the quote tags`() {
        val original = put(teacher, text = "<@usr_classmate> " + "a".repeat(100))
        val response = add(learner, "yes <@usr_teacher>", original.id)
        assertEquals(listOf(original.id, "usr_teacher"), response.replyTo!!.let { listOf(it.id, it.author.id) })
        assertEquals(original.content.take(80), response.replyTo!!.excerpt)
        assertEquals(listOf("usr_teacher", "usr_classmate"), response.mentions.map { it.id })
        assertTrue(comments.last().isReply)
    }

    @Test
    fun `a reply to a comment of another note or to a missing one is refused`() {
        val elsewhere = put(teacher, note = "bnt_2")
        assertBad("You can only reply to a comment under the same note.") { add(learner, replyTo = elsewhere.id) }
        for (id in listOf("bcm_none", "", "bcm_\u0000")) assertRemoved { add(learner, replyTo = id) }
        assertEquals(listOf(elsewhere), comments)
    }

    @Test
    fun `an add and an edit refuse a bad text, a tag of someone outside the course and a picture they cannot take`() {
        val own = put(learner)
        val bad = mapOf(
            " \n" to "Write something first.",
            "a".repeat(601) to "A comment is at most 600 characters.",
            "a\u0000b" to "This text holds a character that cannot be saved. Remove it and try again.",
            "<@usr_stranger>" to "Someone you tagged is not in this course. Remove that tag and try again."
        )
        for ((text, sentence) in bad) {
            assertBad(sentence) { add(learner, text) }
            assertBad(sentence) { edit(own, learner, text) }
        }
        for (ids in listOf(listOf("bat_1"), listOf(upload(classmate)))) {
            assertBad("One of the pictures is no longer there. Remove it and add it again.") { add(learner, pictures = ids) }
            assertBad("One of the pictures is no longer there. Remove it and add it again.") { edit(own, learner, pictures = ids) }
        }
        assertBad("You can add up to 4 pictures.") { add(learner, pictures = List(5) { upload() }) }
        assertEquals(listOf(own), comments)
        assertEquals("text", own.content)
    }

    @Test
    fun `the author edits a comment and it says so, unless nothing changed`() {
        val own = put(learner)
        assertNull(edit(own, learner, "text").editedAt)
        val response = edit(own, learner, "a".repeat(600))
        assertEquals("a".repeat(600), own.content)
        assertTrue(response.editedAt != null)
    }

    @Test
    fun `a comment takes pictures, and an edit of them alone marks it edited`() {
        val id = upload()
        val comment = add(learner, pictures = listOf(id))
        assertEquals(listOf(id), comment.attachments.map { it.id })
        val own = comments.single()
        assertNull(edit(own, learner, "Hi").editedAt)
        val bare = edit(own, learner, "Hi", emptyList())
        assertEquals(listOf(emptyList<Any>(), true), listOf(bare.attachments, bare.editedAt != null))
    }

    @ParameterizedTest
    @ValueSource(strings = ["usr_teacher", "usr_creator", "usr_classmate", "usr_stranger"])
    fun `nobody but the author edits a comment`(id: String) {
        val own = put(learner)
        assertRefused { commentService.editComment(own.id, id, EditCommentRequest("new")).block() }
        assertEquals("text", own.content)
    }

    @Test
    fun `the author and any teacher delete a comment, a classmate does not`() {
        for (by in listOf(learner, teacher, creator)) {
            delete(put(learner), by)
            assertEquals(0, comments.size)
        }
        val own = put(learner)
        val teachers = put(teacher)
        assertRefused { delete(own, classmate) }
        assertRefused { delete(own, stranger) }
        assertRefused { delete(teachers, learner) }
        assertEquals(listOf(own, teachers), comments)
    }

    @Test
    fun `a comment that breaks a foreign key answers removed, and any other break stays what it is`() {
        doThrow(broken("23503")).`when`(commentRepo).flush()
        assertRemoved { add(learner) }
        doThrow(broken("23505")).`when`(commentRepo).flush()
        assertThrows(DataIntegrityViolationException::class.java) { add(learner) }
    }

    @Test
    fun `a note deleted while the comment was on its way answers removed`() {
        `when`(noteRepo.holdNote("bnt_1")).thenReturn(null)
        assertRemoved { add(learner) }
        assertEquals(0, comments.size)
    }

    // Who is told

    /** Each line asked for: the event, whom it tells and the comment that groups it, if one does. */
    private fun told(): List<String> = mockingDetails(notifier.mock).invocations.map { call ->
        val to = (call.arguments[1] as? Collection<*>)?.joinToString(",") ?: call.arguments[1]
        if (call.method.name == "boardCommentReplied") "boardCommentReplied $to ${call.arguments[2]}" else "${call.method.name} $to"
    }

    /** What [write] tells, and that it told it after its transaction. */
    private fun toldBy(write: () -> Any?): List<String> {
        clearInvocations(notifier.mock)
        write()
        assertFalse(notifier.calledInTransaction.contains(true))
        return told()
    }

    private fun leaves(user: User) = `when`(enrollmentRepo.findActiveEnrollment("crs_1", user.id)).thenReturn(null)

    @Test
    fun `a comment tells the note's author, with what the line names`() {
        val comment = add(learner)
        val call = mockingDetails(notifier.mock).invocations.single()
        assertEquals("boardNoteCommented", call.method.name)
        assertEquals(
            listOf<Any?>("usr_learner", "usr_classmate", "crs_1", "Course", "les_1", "Lesson", "bnt_1", comment.id), call.arguments.toList()
        )
        assertEquals(listOf(false), notifier.calledInTransaction)
    }

    @Test
    fun `a reply tells the comment's author, and the note's author of the comment`() {
        val original = put(teacher)
        val reply = add(learner, replyTo = original.id)
        assertEquals(listOf("boardCommentReplied usr_teacher ${original.id}", "boardNoteCommented usr_classmate"), told())
        assertEquals(
            listOf<Any?>("usr_learner", "usr_teacher", original.id, "crs_1", "Course", "les_1", "Lesson", "bnt_1", reply.id),
            mockingDetails(notifier.mock).invocations.first().arguments.toList()
        )
    }

    @Test
    fun `one person hears once of a write, a reply before a comment before a tag`() {
        val classmates = put(classmate)
        val teachers = put(teacher)
        val all = "<@usr_classmate> <@usr_teacher> <@usr_creator> <@usr_creator>"
        assertEquals(
            listOf("boardCommentReplied usr_classmate ${classmates.id}", "boardMentioned usr_teacher,usr_creator"),
            toldBy { add(learner, all, classmates.id) }
        )
        assertEquals(
            listOf("boardCommentReplied usr_teacher ${teachers.id}", "boardNoteCommented usr_classmate", "boardMentioned usr_creator"),
            toldBy { add(learner, all, teachers.id) }
        )
        assertEquals(listOf("boardNoteCommented usr_classmate", "boardMentioned usr_teacher,usr_creator"), toldBy { add(learner, all) })
    }

    @Test
    fun `nobody hears of what they did themselves`() {
        val own = put(classmate)
        assertEquals(emptyList<String>(), toldBy { add(classmate, "<@usr_classmate>") })
        assertEquals(emptyList<String>(), toldBy { add(classmate, "<@usr_classmate>", own.id) })
        assertEquals(emptyList<String>(), toldBy { edit(own, classmate, "<@usr_classmate>") })
        // A reply to oneself on another's note is still a comment on that note.
        assertEquals(listOf("boardNoteCommented usr_classmate"), toldBy { add(learner, "<@usr_learner>", put(learner).id) })
    }

    @Test
    fun `an edit tells only whom it newly tags`() {
        val own = put(learner, text = "<@usr_teacher>")
        assertEquals(emptyList<String>(), toldBy { edit(own, learner, "new <@usr_teacher>") })
        assertEquals(listOf("boardMentioned usr_classmate"), toldBy { edit(own, learner, "<@usr_classmate> <@usr_teacher>") })
        assertEquals(own.id, mockingDetails(notifier.mock).invocations.single().arguments.last())
        assertEquals(emptyList<String>(), toldBy { edit(own, learner, "<@usr_classmate> <@usr_teacher>") })
        assertEquals(emptyList<String>(), toldBy { edit(own, learner, "none", listOf(upload())) })
    }

    @Test
    fun `whom only the quote tags hears nothing`() {
        val original = put(teacher, text = "<@usr_creator>")
        assertEquals(
            listOf("boardCommentReplied usr_teacher ${original.id}", "boardNoteCommented usr_classmate"),
            toldBy { assertEquals(listOf("usr_creator"), add(learner, replyTo = original.id).mentions.map { it.id }) }
        )
    }

    @Test
    fun `whoever left the course hears nothing, and the creator needs no enrolment`() {
        val original = put(teacher)
        leaves(teacher)
        leaves(classmate)
        assertEquals(listOf("boardMentioned usr_creator"), toldBy { add(learner, "<@usr_creator>", original.id) })
        assertEquals(emptyList<String>(), toldBy { add(learner) })
    }

    /** In the course when the text is checked, gone when the line would be written. */
    @Test
    fun `whoever leaves while the comment is saved hears nothing`() {
        `when`(commentRepo.flush()).thenAnswer { leaves(teacher); null }
        assertEquals(listOf("boardNoteCommented usr_classmate"), toldBy { add(learner, "<@usr_teacher>") })
    }

    @Test
    fun `a refused write, a failed one and a delete tell nobody`() {
        val own = put(learner)
        assertBad("Someone you tagged is not in this course. Remove that tag and try again.") { add(learner, "<@usr_teacher> <@usr_stranger>") }
        assertRefused { edit(own, classmate, "<@usr_teacher>") }
        doThrow(broken("23503")).`when`(commentRepo).flush()
        assertRemoved { add(learner, "<@usr_teacher>") }
        delete(own, teacher)
        assertEquals(emptyList<String>(), told())
    }

    @Test
    fun `a look at the members that fails after the commit does not fail the comment`() {
        `when`(commentRepo.flush()).thenAnswer {
            `when`(enrollmentRepo.findActiveEnrollment("crs_1", "usr_classmate")).thenThrow(IllegalStateException("no connection"))
            null
        }
        assertEquals("Hi", add(learner).content)
        assertEquals(emptyList<String>(), told())
    }

    // Reactions

    private fun calls(comment: BoardComment): List<(String, String) -> Mono<Void>> = listOf(
        { by, emoji -> reactionService.reactToNote("bnt_1", by, emoji) },
        { by, emoji -> reactionService.reactToComment(comment.id, by, emoji) },
        { by, emoji -> reactionService.unreactToNote("bnt_1", by, emoji) },
        { by, emoji -> reactionService.unreactToComment(comment.id, by, emoji) }
    )

    @Test
    fun `a reaction is stored once however often it is sent, and taken back as often`() {
        val (reactNote, reactComment, unreactNote, unreactComment) = calls(put(teacher))
        repeat(2) { reactNote("usr_learner", "LIKE").block() }
        reactNote("usr_learner", "SAD").block()
        reactNote("usr_classmate", "LIKE").block()
        repeat(2) { reactComment("usr_learner", "LIKE").block() }
        assertEquals(
            listOf("bnt_1 usr_learner LIKE", "bnt_1 usr_learner SAD", "bnt_1 usr_classmate LIKE", "${comments[0].id} usr_learner LIKE"),
            reactions.map { "${it.noteId ?: it.commentId} ${it.user.id} ${it.emoji}" }
        )
        repeat(2) { unreactNote("usr_learner", "LIKE").block() }
        repeat(2) { unreactComment("usr_learner", "LIKE").block() }
        assertEquals(listOf("usr_learner" to BoardEmoji.SAD, "usr_classmate" to BoardEmoji.LIKE), reactions.map { it.user.id to it.emoji })
    }

    @Test
    fun `a reaction that lost to its own twin ends well, and one whose target went answers removed`() {
        val (reactNote, reactComment) = calls(put(teacher))
        doThrow(broken("23505")).`when`(reactionRepo).flush()
        reactNote("usr_learner", "LIKE").block()
        reactComment("usr_learner", "LIKE").block()
        doThrow(broken("23503")).`when`(reactionRepo).flush()
        assertRemoved { reactNote("usr_learner", "WOW").block() }
        assertRemoved { reactComment("usr_learner", "WOW").block() }
        doThrow(broken("23514")).`when`(reactionRepo).flush()
        assertThrows(DataIntegrityViolationException::class.java) { reactNote("usr_learner", "SAD").block() }
    }

    @Test
    fun `an emoji the board does not have is refused`() {
        for (call in calls(put(teacher))) for (emoji in listOf("like", "0", "FIRE", " LIKE")) {
            assertBad("The board has no such reaction.") { call("usr_learner", emoji).block() }
        }
        assertEquals(0, reactions.size)
    }

    // Who reaches a post at all

    @Test
    fun `someone who is not a member is refused on every call, before anything else is looked at`() {
        val own = put(stranger)
        for (call in calls(own)) assertRefused { call(stranger.id, "FIRE").block() }
        assertRefused { add(stranger, "", "bcm_none", pictures = listOf("bat_1")) }
        assertRefused { edit(own, stranger, "") }
        assertRefused { delete(own, stranger) }
        assertRefused { commentService.pageComments("bnt_1", stranger.id, null, "bad cursor").block() }
        assertEquals(listOf(own), comments)
        verifyNoInteractions(reactionRepo, peopleRepo, entityManager)
    }

    @Test
    fun `every call answers removed under a hidden lesson and for what is gone`() {
        val own = put(learner)
        val every = calls(own).map<(String, String) -> Mono<Void>, () -> Any?> { call -> { call(learner.id, "LIKE").block() } } + listOf(
            { add(learner) }, { edit(own, learner) }, { delete(own, learner) },
            { commentService.pageComments("bnt_1", learner.id, null, null).block() }
        )
        // The course deleted between the look at the lesson and the look at the membership.
        `when`(noteRepo.findVisibleCourseId("les_1")).thenReturn(null)
        `when`(courseRepo.findById("crs_1")).thenReturn(Optional.empty())
        every.forEach { assertRemoved(it) }
        // Hidden or gone, the one query of each answers nothing.
        `when`(noteRepo.findVisiblePlace("bnt_1")).thenReturn(null)
        doReturn(null).`when`(noteRepo).findVisiblePlaceOfComment(anyString())
        every.forEach { assertRemoved(it) }
        assertEquals(0, reactions.size)
        assertFalse(own.content == "new")
    }

    @Test
    fun `a bad cursor is refused`() {
        `when`(reactionRepo.summarize(anyValue(), anyString(), anyInt())).thenReturn(emptyList())
        assertThrows(BadRequestException::class.java) { commentService.pageComments("bnt_1", learner.id, null, "bad").block() }
    }
}
