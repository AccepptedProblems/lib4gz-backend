package com.example.lib4gz.board.service

import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.auth.service.MarkingTransactionManager
import com.example.lib4gz.auth.service.RecordingNotifier
import com.example.lib4gz.auth.service.anyValue
import com.example.lib4gz.auth.service.passThroughTransactionTemplate
import com.example.lib4gz.board.FakeObjectStorage
import com.example.lib4gz.board.model.entity.BoardAttachment
import com.example.lib4gz.board.model.entity.BoardAttachmentStatus
import com.example.lib4gz.board.model.entity.BoardColor
import com.example.lib4gz.board.model.entity.BoardNote
import com.example.lib4gz.board.model.mapper.BoardMapper
import com.example.lib4gz.board.model.payload.BoardPerson
import com.example.lib4gz.board.model.payload.EditNoteRequest
import com.example.lib4gz.board.model.payload.MoveNoteRequest
import com.example.lib4gz.board.model.payload.PinNoteRequest
import com.example.lib4gz.board.repo.BoardAttachmentRepo
import com.example.lib4gz.board.repo.BoardCommentRepo
import com.example.lib4gz.board.repo.BoardCourseNoteRow
import com.example.lib4gz.board.repo.BoardFaceRow
import com.example.lib4gz.board.repo.BoardNoteRepo
import com.example.lib4gz.board.repo.BoardNoticeTitles
import com.example.lib4gz.board.repo.BoardPeopleRepo
import com.example.lib4gz.board.repo.BoardPersonRow
import com.example.lib4gz.board.repo.BoardPictureRow
import com.example.lib4gz.board.repo.BoardPlace
import com.example.lib4gz.board.repo.BoardReactionRepo
import com.example.lib4gz.board.repo.BoardSpot
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.common.paging.Cursor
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
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.data.domain.Limit
import org.springframework.http.HttpStatus
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException
import java.util.Optional

/**
 * Who may do what on a board, its two limits and its refusals, against repositories that keep [notes] in a
 * list. Who is a member is decided by the real enrolment service. The lock and the SQL are `BoardDatabaseTest`'s.
 */
class BoardServiceImplTest {

    private val boardNoteRepo = mock(BoardNoteRepo::class.java)
    private val enrollmentRepo = mock(EnrollmentRepo::class.java)
    private val courseRepo = mock(CourseRepo::class.java)
    private val userRepo = mock(UserRepo::class.java)
    private val entityManager = mock(EntityManager::class.java)

    private val enrollmentService = EnrollmentServiceImpl(
        enrollmentRepo, courseRepo, userRepo, EnrollmentMapper(), passThroughTransactionTemplate(), RecordingNotifier().mock
    )
    private val boardPeopleRepo = mock(BoardPeopleRepo::class.java)
    private val attachmentRepo = mock(BoardAttachmentRepo::class.java)
    private val storage = FakeObjectStorage()
    private val pictures = BoardPictures(attachmentRepo, AttachmentMapper(storage), storage)
    private val notifier = RecordingNotifier()
    private val service = BoardServiceImpl(
        BoardAccess(boardNoteRepo, enrollmentService), boardNoteRepo, userRepo, boardPeopleRepo,
        BoardPostReader(
            boardNoteRepo, mock(BoardCommentRepo::class.java), mock(BoardReactionRepo::class.java), boardPeopleRepo, pictures,
            BoardMapper()
        ),
        BoardTextRules(enrollmentService), pictures, BoardNotices(boardNoteRepo, enrollmentService, notifier.mock), BoardMapper(),
        BoardProperties(maxNotes = 15, maxNotesPerPerson = 2), TransactionTemplate(MarkingTransactionManager()), entityManager
    )

    private val creator = user("usr_creator")
    private val teacher = user("usr_teacher")
    private val learner = user("usr_learner")
    private val classmate = user("usr_classmate")
    private val course = Course(id = "crs_1", title = "C", createdBy = creator)

    private val notes = mutableListOf<BoardNote>()
    private val stored = mutableListOf<BoardAttachment>()

    private fun user(id: String) = User(id = id, email = "$id@x.com", username = id, name = "Name $id")

    private fun enrolled(user: User, role: EnrollmentRole) {
        val enrollment = Enrollment(course = course, user = user, role = role, status = EnrollmentStatus.ACTIVE)
        `when`(enrollmentRepo.findActiveEnrollment("crs_1", user.id)).thenReturn(enrollment)
    }

    /** The creator has no enrolment here. Neither has a stranger, a removed member or someone still waiting. */
    @BeforeEach
    fun stubs() {
        `when`(courseRepo.findById("crs_1")).thenReturn(Optional.of(course))
        enrolled(teacher, EnrollmentRole.TEACHER)
        enrolled(learner, EnrollmentRole.LEARNER)
        enrolled(classmate, EnrollmentRole.LEARNER)
        listOf(creator, teacher, learner, classmate).forEach { `when`(userRepo.findById(it.id)).thenReturn(Optional.of(it)) }

        `when`(boardNoteRepo.findVisibleCourseId("les_1")).thenReturn("crs_1")
        `when`(boardNoteRepo.lockVisibleLesson("les_1")).thenAnswer {
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive(), "a lock with no transaction holds nothing")
            "crs_1"
        }
        `when`(boardNoteRepo.findLessonId(anyString())).thenAnswer { find(it.arguments[0])?.lessonId }
        `when`(boardNoteRepo.findVisiblePlace(anyString())).thenAnswer { find(it.arguments[0])?.let { place() } }
        `when`(attachmentRepo.lockForWrite(anyValue(), anyString())).thenAnswer { call ->
            stored.filter { it.id in (call.arguments[0] as Collection<*>) || it.noteId == call.arguments[1] }
        }
        `when`(attachmentRepo.findShown(anyValue())).thenAnswer { call ->
            stored.filter { it.noteId in (call.arguments[0] as Collection<*>) }
                .map { BoardPictureRow(it.id, it.noteId!!, it.objectKey, it.contentType, it.sizeBytes, it.createdAt) }
        }
        `when`(boardNoteRepo.findById(anyString())).thenAnswer { Optional.ofNullable(find(it.arguments[0])) }
        `when`(boardNoteRepo.findSpots("les_1")).thenAnswer { notes.map { BoardSpot(it.id, it.author.id, it.x, it.y) } }
        `when`(boardNoteRepo.findNoticeTitles(anyString())).thenAnswer { call ->
            find(call.arguments[0])?.let { BoardNoticeTitles("Course", "Lesson", it.author.id) }
        }
        `when`(boardNoteRepo.findFaces("les_1")).thenAnswer { notes.map(::row) }
        `when`(boardNoteRepo.findFacesOf(anyValue())).thenAnswer { call -> notes.filter { it.id in (call.arguments[0] as Collection<*>) }.map(::row) }
        `when`(boardNoteRepo.isCourseVisible("crs_1")).thenReturn(true)
        `when`(boardNoteRepo.findNewestOfCourse(anyString(), anyValue())).thenAnswer { call ->
            notes.reversed().take((call.arguments[1] as Limit).max()).map { BoardCourseNoteRow(it.id, it.lessonId, "Lesson", it.content, it.editedAt, it.createdAt) }
        }
        `when`(boardNoteRepo.findFace(anyString())).thenAnswer { find(it.arguments[0])?.let(::row) }
        `when`(boardPeopleRepo.findPeople(anyValue())).thenAnswer { call ->
            (call.arguments[0] as Collection<*>).map { BoardPersonRow("$it", "Name $it", "$it", null) }
        }
        `when`(entityManager.persist(anyValue())).thenAnswer { notes += it.arguments[0] as BoardNote; null }
    }

    private fun place() = object : BoardPlace {
        override val lessonId = "les_1"
        override val courseId = "crs_1"
    }

    private fun upload(by: User = learner) = BoardAttachment(
        uploaderId = by.id, lessonId = "les_1", objectKey = "board/x", contentType = "image/jpeg", sizeBytes = 1
    ).also { stored += it }.id

    private fun find(id: Any) = notes.firstOrNull { it.id == id }

    private fun row(n: BoardNote) = BoardFaceRow(
        n.id, n.x, n.y, n.tilt, n.color, n.author.id, n.author.name, n.author.username, n.author.avatarUrl, 3, 4, n.createdAt
    )

    /** The nth of the 35 spots of a grid whose notes just fit side by side. */
    private fun spot(n: Int) = 120 + 260 * (n % 7) to 120 + 260 * (n / 7)

    private fun put(n: Int, author: User): BoardNote {
        val (x, y) = spot(n)
        return BoardNote(
            lessonId = "les_1", courseId = "crs_1", author = author, x = x, y = y, tilt = 1.0, color = BoardColor.PINK, content = "text"
        ).also { notes += it }
    }

    private fun pinAt(x: Int, y: Int, by: String = learner.id, attachmentIds: List<String> = emptyList()) =
        service.pinNote("les_1", by, PinNoteRequest(x, y, BoardColor.BLUE, "**Hi**", attachmentIds)).block()!!

    private fun pin(n: Int, by: String = learner.id) = spot(n).let { (x, y) -> pinAt(x, y, by) }

    private fun moveTo(note: BoardNote, x: Int, y: Int, by: String) =
        service.moveNote(note.id, by, MoveNoteRequest(x, y)).block()!!

    private fun assertConflict(sentence: String, call: () -> Any?) {
        val e = assertThrows(ResponseStatusException::class.java) { call() }
        assertEquals(HttpStatus.CONFLICT, e.statusCode)
        assertEquals(sentence, e.reason)
    }

    private fun assertRemoved(call: () -> Any?) =
        assertEquals("This was removed.", assertThrows(ResourceNotFoundException::class.java) { call() }.message)

    private fun assertRefused(call: () -> Any?) = assertThrows(UnauthorizedException::class.java) { call() }

    private fun assertNothingDeleted() = verify(boardNoteRepo, never()).delete(anyValue())

    private fun deleted() = mockingDetails(boardNoteRepo).invocations.filter { it.method.name == "delete" }.map { it.arguments[0] }

    // Pin

    @Test
    fun `a pin stores the note and answers it with the author's flags`() {
        val response = pinAt(120, 1380)

        val note = notes.single()
        assertEquals(listOf("les_1", "crs_1", "**Hi**"), listOf(note.lessonId, note.courseId, note.content))
        assertEquals(listOf(120, 1380), listOf(note.x, note.y))
        assertEquals(BoardColor.BLUE, note.color)
        assertEquals(learner, note.author)

        assertEquals(note.id, response.id)
        assertTrue(response.id.startsWith("bnt_"))
        assertEquals("les_1", response.lessonId)
        assertEquals("**Hi**", response.content)
        assertEquals(note.tilt, response.tilt)
        assertEquals(BoardPerson("usr_learner", "Name usr_learner", null), response.author)
        assertEquals(listOf(true, true, true), listOf(response.canEdit, response.canDelete, response.canMove))
        assertEquals(null, response.editedAt)
        assertEquals(emptyList<Any>(), response.mentions + response.attachments + response.reactions)
    }

    @Test
    fun `a learner pins two notes and not a third`() {
        repeat(2) { pin(it) }
        assertConflict("You already have 2 notes on this board.") { pin(2) }
        assertEquals(2, notes.size)
    }

    @Test
    fun `the notes of others do not use up a learner's allowance`() {
        repeat(5) { put(it, classmate) }
        pin(5)
        assertEquals(6, notes.size)
    }

    @ParameterizedTest
    @ValueSource(strings = ["usr_teacher", "usr_creator"])
    fun `a teacher pins up to the board's 15 and not a 16th`(id: String) {
        repeat(15) { pin(it, id) }
        assertConflict("This board is full.") { pin(15, id) }
        assertEquals(15, notes.size)
    }

    @Test
    fun `a full board says so before an allowance used up`() {
        put(0, learner)
        put(1, learner)
        (2..14).forEach { put(it, classmate) }
        assertConflict("This board is full.") { pin(15) }
    }

    @Test
    fun `a pin 260 points away stands and one 259 away is refused`() {
        pinAt(1000, 750, classmate.id)
        assertConflict("Someone just pinned a note here. Pick another spot.") { pinAt(1259, 1009) }
        assertEquals(1, notes.size)
        pinAt(1260, 1009)
        assertEquals(2, notes.size)
    }

    @Test
    fun `a pin off the board is refused, never slid`() {
        listOf(119 to 750, 1881 to 750, 1000 to 119, 1000 to 1381).forEach { (x, y) ->
            assertThrows(BadRequestException::class.java) { pinAt(x, y) }
        }
        assertEquals(0, notes.size)
    }

    @Test
    fun `a pin takes the author's own pictures and not a classmate's`() {
        assertThrows(BadRequestException::class.java) { pinAt(1000, 750, attachmentIds = listOf(upload(classmate))) }
        assertThrows(BadRequestException::class.java) { pinAt(1000, 750, attachmentIds = List(5) { upload() }) }
        assertEquals(0, notes.size)
        val ids = listOf(upload(), upload())
        assertEquals(ids, pinAt(1000, 750, attachmentIds = ids).attachments.map { it.id })
        assertEquals(BoardAttachmentStatus.READY, stored.last().status)
    }

    @Test
    fun `an edit of the pictures alone marks the note edited, and one that names none of them says nothing`() {
        val note = put(0, learner)
        val id = upload()
        val pictured = edit(note, learner.id, "text", pictures = listOf(id))
        assertEquals(listOf(id), pictured.attachments.map { it.id })
        assertTrue(pictured.editedAt != null)
        note.editedAt = null
        for (same in listOf(null, listOf(id))) {
            assertEquals(1, edit(note, learner.id, "text", pictures = same).attachments.size)
            assertEquals(null, note.editedAt)
        }
        assertEquals(emptyList<Any>(), edit(note, learner.id, "text", pictures = emptyList()).attachments)
        assertTrue(note.editedAt != null)
    }

    // Read and edit

    private fun edit(note: BoardNote, by: String, text: String = "new", color: BoardColor = BoardColor.PINK, pictures: List<String>? = null) =
        service.editNote(note.id, by, EditNoteRequest(text, color, pictures)).block()!!

    @Test
    fun `an opened note holds its text, whom it names and what the caller may do`() {
        val note = put(0, learner).also { it.content = "Hi <@usr_teacher> and <@usr_creator>, <@usr_teacher>" }
        val byAuthor = service.getNote(note.id, learner.id).block()!!
        assertEquals(note.content, byAuthor.content)
        assertEquals(
            listOf(BoardPerson("usr_teacher", "Name usr_teacher", null), BoardPerson("usr_creator", "Name usr_creator", null)),
            byAuthor.mentions
        )
        fun flags(by: String) = service.getNote(note.id, by).block()!!.let { listOf(it.canEdit, it.canDelete, it.canMove) }
        assertEquals(listOf(true, true, true), flags(learner.id))
        assertEquals(listOf(false, false, false), flags(classmate.id))
        assertEquals(listOf(false, true, false), flags(teacher.id))
        assertEquals(listOf(false, true, false), flags(creator.id))
    }

    @Test
    fun `the author edits text and colour, and the note says so`() {
        val note = put(0, learner)
        val response = edit(note, learner.id, " *new* \n", BoardColor.BLUE)
        assertEquals(" *new* \n", note.content)
        assertEquals(listOf(" *new* \n", BoardColor.BLUE), listOf(response.content, response.color))
        assertTrue(response.editedAt != null && note.editedAt == response.editedAt)
        assertEquals(120, note.x)
    }

    @Test
    fun `an edit that changes nothing leaves no mark`() {
        assertEquals(null, edit(put(0, learner), learner.id, "text", BoardColor.PINK, emptyList()).editedAt)
    }

    @ParameterizedTest
    @ValueSource(strings = ["usr_teacher", "usr_creator", "usr_classmate", "usr_stranger"])
    fun `nobody but the author edits a note`(id: String) {
        val note = put(0, learner)
        assertRefused { edit(note, id) }
        assertEquals("text", note.content)
    }

    @Test
    fun `a pin and an edit refuse a bad text, a tag of someone outside the course and an unknown picture`() {
        val note = put(0, learner)
        for (text in listOf("  \n", "a".repeat(2001), "a\u0000b", "Hi <@usr_stranger>")) {
            assertThrows(BadRequestException::class.java) { edit(note, learner.id, text) }
            assertThrows(BadRequestException::class.java) {
                service.pinNote("les_1", learner.id, PinNoteRequest(1000, 750, BoardColor.BLUE, text)).block()
            }
        }
        assertThrows(BadRequestException::class.java) { edit(note, learner.id, pictures = listOf("bat_1")) }
        assertEquals(listOf(note), notes)
        assertEquals("text", note.content)
        edit(note, learner.id, "a".repeat(2000))
    }

    @Test
    fun `a pin answers whom it names, the creator with no enrolment too`() {
        val text = "<@usr_creator> <@usr_classmate>"
        val response = service.pinNote("les_1", learner.id, PinNoteRequest(1000, 750, BoardColor.BLUE, text)).block()!!
        assertEquals(listOf("usr_creator", "usr_classmate"), response.mentions.map { it.id })
    }

    // Who is told

    /** Whom the calls of [write] tell, in one line per call, and that each came after the transaction. */
    private fun toldBy(write: () -> Any?): List<List<Any?>> {
        clearInvocations(notifier.mock)
        write()
        assertFalse(notifier.calledInTransaction.contains(true))
        return mockingDetails(notifier.mock).invocations.map {
            assertEquals("boardMentioned", it.method.name)
            it.arguments.toList()
        }
    }

    private fun pinText(text: String, by: User = learner) =
        service.pinNote("les_1", by.id, PinNoteRequest(1000, 750, BoardColor.BLUE, text)).block()!!

    @Test
    fun `a pin tells whom it tags once each, never its author`() {
        val told = toldBy { pinText("<@usr_teacher> <@usr_learner> <@usr_creator> <@usr_teacher>") }
        assertEquals(
            listOf(listOf<Any?>("usr_learner", listOf("usr_teacher", "usr_creator"), "crs_1", "Course", "les_1", "Lesson", notes.single().id, null)),
            told
        )
    }

    @Test
    fun `an edit of a note tells only whom it newly tags`() {
        val note = put(0, learner).also { it.content = "<@usr_teacher>" }
        fun told(text: String) = toldBy { edit(note, learner.id, text) }.map { it[1] }
        assertEquals(emptyList<Any?>(), told("new <@usr_teacher> <@usr_learner>"))
        assertEquals(listOf(listOf("usr_classmate")), told("<@usr_classmate> <@usr_teacher>"))
        assertEquals(emptyList<Any?>(), told("<@usr_classmate> <@usr_teacher>"))
    }

    @Test
    fun `whoever leaves while the note is saved hears nothing`() {
        doAnswer {
            notes += it.arguments[0] as BoardNote
            `when`(enrollmentRepo.findActiveEnrollment("crs_1", "usr_teacher")).thenReturn(null)
            null
        }.`when`(entityManager).persist(anyValue())
        assertEquals(emptyList<Any?>(), toldBy { pinText("<@usr_teacher>") })
    }

    @Test
    fun `a note that tags nobody, a refused one, a move and a delete tell nobody`() {
        val note = put(0, learner).also { it.content = "<@usr_teacher>" }
        val told = toldBy {
            pinText("text", classmate)
            assertConflict("Someone just pinned a note here. Pick another spot.") { pinText("<@usr_teacher>") }
            assertRefused { edit(note, classmate.id, "<@usr_creator>") }
            moveTo(note, 1880, 1380, learner.id)
            service.deleteNote(note.id, learner.id).block()
        }
        assertEquals(emptyList<Any?>(), told)
    }

    // Move

    @Test
    fun `the author moves a note, and its tilt stays`() {
        val note = put(0, learner)
        val face = moveTo(note, 1880, 1380, learner.id)
        assertEquals(listOf(1880, 1380), listOf(note.x, note.y))
        assertEquals(listOf(1880, 1380), listOf(face.x, face.y))
        assertEquals(1.0, face.tilt)
        assertEquals(null, note.editedAt)
    }

    @Test
    fun `a move does not count the note itself, on a full board too`() {
        val note = put(0, learner)
        (1..14).forEach { put(it, classmate) }
        moveTo(note, 120, 120, learner.id)
        notes.removeAt(1)
        moveTo(note, 121, 120, learner.id)
        assertEquals(121, note.x)
    }

    @Test
    fun `a move onto another note or off the board changes nothing`() {
        val note = put(0, learner)
        put(2, classmate)
        assertConflict("Someone just pinned a note here. Pick another spot.") { moveTo(note, 381, 120, learner.id) }
        assertThrows(BadRequestException::class.java) { moveTo(note, 119, 120, learner.id) }
        assertEquals(120, note.x)
        moveTo(note, 380, 120, learner.id)
        assertEquals(380, note.x)
    }

    @ParameterizedTest
    @ValueSource(strings = ["usr_teacher", "usr_creator", "usr_classmate"])
    fun `nobody but the author moves a note`(id: String) {
        val note = put(0, learner)
        assertRefused { moveTo(note, 1000, 750, id) }
        assertEquals(120, note.x)
    }

    // Delete

    @ParameterizedTest
    @ValueSource(strings = ["usr_learner", "usr_teacher", "usr_creator"])
    fun `the author and any teacher delete a note`(id: String) {
        val note = put(0, learner)
        service.deleteNote(note.id, id).block()
        assertEquals(listOf<Any>(note), deleted())
    }

    @Test
    fun `a classmate does not delete a note, nor a learner a teacher's`() {
        val note = put(0, learner)
        val teachers = put(1, teacher)
        assertRefused { service.deleteNote(note.id, classmate.id).block() }
        assertRefused { service.deleteNote(teachers.id, learner.id).block() }
        assertNothingDeleted()
    }

    // Who reaches the board at all

    @Test
    fun `a member reads the board and how many of its notes are theirs`() {
        put(0, learner)
        put(1, classmate)
        val board = service.getBoard("les_1", learner.id).block()!!
        assertEquals(
            listOf(2000, 1500, 240, 20, 15, 2, 1),
            listOf(board.width, board.height, board.noteSize, board.gap, board.maxNotes, board.maxNotesPerPerson, board.myNoteCount)
        )
        assertEquals(notes.map { it.id }, board.notes.map { it.id })
        assertEquals(listOf(3, 4), board.notes[0].let { listOf(it.reactionCount, it.commentCount) })
    }

    private fun feed(by: String, limit: String? = null, cursor: String? = null) =
        service.pageCourseNotes("crs_1", by, limit, cursor).block()!!

    @Test
    fun `a member reads the course's notes, newest first, with what each may do`() {
        val old = put(0, learner).also { it.content = "Hi <@usr_teacher>" }
        val new = put(1, classmate)
        val page = feed(learner.id)
        assertEquals(listOf(new.id, old.id), page.items.map { it.note.id })
        assertEquals(listOf("Lesson", "Lesson"), page.items.map { it.lessonTitle })
        assertEquals(service.getNote(old.id, learner.id).block(), page.items[1].note)
        assertEquals(null, page.nextCursor)
        fun flags(by: String) = feed(by).items.map { listOf(it.note.canEdit, it.note.canDelete, it.note.canMove) }
        assertEquals(listOf(listOf(false, false, false), listOf(true, true, true)), flags(learner.id))
        for (id in listOf(teacher.id, creator.id)) assertEquals(List(2) { listOf(false, true, false) }, flags(id))
    }

    @Test
    fun `a page of the course's notes is 10 without a limit, and names the next only when there is one`() {
        repeat(10) { put(it, classmate) }
        assertEquals(listOf(10, null), feed(learner.id).let { listOf(it.items.size, it.nextCursor) })
        put(10, classmate)
        for (limit in listOf(null, "", "ten")) {
            assertEquals(listOf(10, true), feed(learner.id, limit).let { listOf(it.items.size, it.nextCursor != null) })
        }
        assertEquals(11, feed(learner.id, "11").items.size)
    }

    @Test
    fun `a note deleted while its page is read is left out`() {
        val note = put(0, learner)
        val gone = put(1, classmate)
        doAnswer { listOf(row(note)) }.`when`(boardNoteRepo).findFacesOf(anyValue())
        assertEquals(listOf(note.id), feed(learner.id).items.map { it.note.id }, gone.id)
    }

    @Test
    fun `a broken cursor of the course's notes is a bad request`() {
        for (cursor in listOf("abc", "%%%", Cursor.encode(1), Cursor.encode("x", "bnt_1"), Cursor.encode(1, "bnt_\u0000"))) {
            assertThrows(BadRequestException::class.java) { feed(learner.id, cursor = cursor) }
        }
    }

    @Test
    fun `the notes of a hidden or missing course answer removed`() {
        assertRemoved { service.pageCourseNotes("crs_none", learner.id, null, null).block() }
        `when`(courseRepo.findById("crs_1")).thenReturn(Optional.empty())
        `when`(boardNoteRepo.isCourseVisible("crs_1")).thenReturn(false)
        for (id in listOf(learner.id, creator.id, "usr_stranger")) assertRemoved { feed(id) }
    }

    @Test
    fun `someone who is not a member is refused on every call, their own old note included`() {
        val stranger = user("usr_stranger")
        val own = put(0, stranger)
        assertRefused { service.getBoard("les_1", stranger.id).block() }
        assertRefused { feed(stranger.id) }
        assertRefused { pinAt(1000, 750, stranger.id) }
        assertRefused { moveTo(own, 1000, 750, stranger.id) }
        assertRefused { service.deleteNote(own.id, stranger.id).block() }
        assertRefused { service.getNote(own.id, stranger.id).block() }
        assertRefused { edit(own, stranger.id, "") }
        assertRefused { service.findPeople("les_1", stranger.id, null, null).block() }
        assertEquals(listOf(own), notes)
        assertEquals(120, own.x)
        assertNothingDeleted()
    }

    @Test
    fun `every call answers removed under a hidden lesson`() {
        val note = put(0, learner)
        `when`(boardNoteRepo.findVisibleCourseId("les_1")).thenReturn(null)
        doReturn(null).`when`(boardNoteRepo).findVisiblePlace(anyString())
        doReturn(null).`when`(boardNoteRepo).lockVisibleLesson("les_1")
        assertRemoved { service.getBoard("les_1", learner.id).block() }
        assertRemoved { pin(1) }
        assertRemoved { moveTo(note, 1000, 750, learner.id) }
        assertRemoved { service.deleteNote(note.id, learner.id).block() }
        assertRemoved { service.getNote(note.id, learner.id).block() }
        assertRemoved { edit(note, learner.id) }
        assertRemoved { service.findPeople("les_1", learner.id, null, null).block() }
        assertEquals(120, note.x)
        assertNothingDeleted()
    }

    @Test
    fun `every call on a note that is gone answers removed`() {
        val note = put(0, learner)
        notes.clear()
        assertRemoved { moveTo(note, 1000, 750, learner.id) }
        assertRemoved { service.deleteNote(note.id, learner.id).block() }
        assertRemoved { service.getNote(note.id, learner.id).block() }
        assertRemoved { edit(note, learner.id) }
    }

    /** Gone between the read of its lesson and the lock: the delete this call waited for. */
    @Test
    fun `a note deleted while the call waited for the lock answers removed`() {
        val note = put(0, learner)
        doAnswer { notes.clear(); "crs_1" }.`when`(boardNoteRepo).lockVisibleLesson("les_1")
        assertRemoved { moveTo(note, 1000, 750, learner.id) }
        notes += note
        assertRemoved { service.deleteNote(note.id, learner.id).block() }
        notes += note
        assertRemoved { edit(note, learner.id) }
        assertNothingDeleted()
    }

    @Test
    fun `a write holds the lesson before it loads a note or reads the spots`() {
        val note = put(0, learner)
        for (write in listOf({ moveTo(note, 1000, 750, learner.id) }, { edit(note, learner.id) })) {
            clearInvocations(boardNoteRepo)
            write()
            val order = mockingDetails(boardNoteRepo).invocations.map { it.method.name }
            assertEquals(listOf("findLessonId", "lockVisibleLesson"), order.take(2))
            assertFalse(order.contains("findVisibleCourseId") || order.contains("findVisiblePlace"))
        }
    }
}
