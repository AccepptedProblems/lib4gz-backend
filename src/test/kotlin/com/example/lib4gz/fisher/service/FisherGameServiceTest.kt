package com.example.lib4gz.fisher.service

import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.auth.service.anyValue
import com.example.lib4gz.auth.service.passThroughTransactionTemplate
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.courses.repo.CourseRepo
import com.example.lib4gz.courses.service.EnrollmentService
import com.example.lib4gz.fisher.model.entity.FisherGame
import com.example.lib4gz.fisher.model.entity.FisherGamePlayer
import com.example.lib4gz.fisher.model.entity.FisherGameState
import com.example.lib4gz.fisher.model.entity.FisherQuiz
import com.example.lib4gz.fisher.model.payload.FisherOpenRoomRequest
import com.example.lib4gz.common.paging.Cursor
import com.example.lib4gz.fisher.repo.FisherFinishedKey
import com.example.lib4gz.fisher.repo.FisherGamePlayerRepo
import com.example.lib4gz.fisher.repo.FisherGameRepo
import com.example.lib4gz.fisher.repo.FisherQuestionRepo
import com.example.lib4gz.fisher.repo.FisherQuizRepo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.AdditionalAnswers.returnsFirstArg
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Optional

private const val NOW = 1_700_000_000_000L
private const val MINUTE = 60_000L

/** The settings of `application.yaml`, built by hand; [url] is `live.url`. */
internal fun fisherProperties(url: String = "wss://live.example") = FisherProperties(
    live = FisherProperties.Live(enabled = false, url = url),
    maxRooms = 30, maxPlayers = 30, leadInMs = 5000, revealMs = 5000, breakMs = 10_000, startMs = 4000, pauseMaxMs = 300_000, emptyEndMs = 300_000,
    restartWaitMs = 20_000, lobbyExpiryMs = 1_800_000, gameExpiryMs = 900_000,
    sea = FisherProperties.Sea(1600, 900), swimSpeed = 600.0,
    hooks = listOf(260.0, 620.0, 980.0, 1340.0).map { FisherProperties.Hook(it, 330.0) },
    tapsPerSecond = 4, signInMs = 5000, maxUnsigned = 50, silentMs = 15_000, maxMessageBytes = 4096,
    looks = listOf("tangerine", "clown", "puffer", "angel", "tang", "betta", "koi", "guppy")
)

class FisherGameServiceTest {

    private val fisherGameRepo = mock(FisherGameRepo::class.java)
    private val fisherGamePlayerRepo = mock(FisherGamePlayerRepo::class.java)
    private val fisherQuizRepo = mock(FisherQuizRepo::class.java)
    private val fisherQuestionRepo = mock(FisherQuestionRepo::class.java)
    private val courseRepo = mock(CourseRepo::class.java)
    private val userRepo = mock(UserRepo::class.java)
    private val enrollmentService = mock(EnrollmentService::class.java)

    private fun service(url: String = "wss://live.example"): FisherGameServiceImpl {
        val properties = fisherProperties(url)
        return FisherGameServiceImpl(
            fisherGameRepo = fisherGameRepo,
            fisherGamePlayerRepo = fisherGamePlayerRepo,
            fisherQuizRepo = fisherQuizRepo,
            fisherQuestionRepo = fisherQuestionRepo,
            fisherGameEnding = FisherGameEnding(fisherGameRepo, fisherGamePlayerRepo, properties),
            fisherProperties = properties,
            courseRepo = courseRepo,
            userRepo = userRepo,
            enrollmentService = enrollmentService,
            transactionTemplate = passThroughTransactionTemplate(),
            clock = Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC)
        )
    }

    private val service = service()

    private val course = "crs_1"
    private val host = "usr_host"
    private val otherTeacher = "usr_teacher2"
    private val student = "usr_student"
    private val stranger = "usr_stranger"
    private lateinit var quiz: FisherQuiz

    @BeforeEach
    fun setUp() {
        quiz = FisherQuiz(id = "fqz_1", courseId = course, authorId = host, title = "Sea creatures")
        `when`(courseRepo.existsById(course)).thenReturn(true)
        for (teacher in listOf(host, otherTeacher)) {
            `when`(enrollmentService.isTeacherInCourse(course, teacher)).thenReturn(true)
            `when`(enrollmentService.isEnrolledInCourse(course, teacher)).thenReturn(true)
        }
        `when`(enrollmentService.isEnrolledInCourse(course, student)).thenReturn(true)
        `when`(fisherQuizRepo.lockByIdAndCourseId("fqz_1", course)).thenReturn(quiz)
        `when`(fisherQuestionRepo.countByQuizId("fqz_1")).thenReturn(3)
        `when`(fisherGameRepo.lockByStateIn(UNFINISHED)).thenReturn(emptyList())
        `when`(fisherGameRepo.findByCourseIdAndStateIn(course, UNFINISHED)).thenReturn(emptyList())
        `when`(fisherGameRepo.save(anyValue<FisherGame>())).then(returnsFirstArg<FisherGame>())
        `when`(fisherGameRepo.saveAndFlush(anyValue<FisherGame>())).then(returnsFirstArg<FisherGame>())
        @Suppress("UNCHECKED_CAST")
        `when`(fisherGamePlayerRepo.saveAll(anyValue<List<FisherGamePlayer>>()))
            .thenAnswer { (it.arguments[0] as Iterable<FisherGamePlayer>).toList() }
        `when`(userRepo.findById(host)).thenReturn(Optional.of(user(host, "Cô Lan")))
    }

    // ---- helpers ----

    private fun user(id: String, name: String) = User(id = id, email = "$id@x.vn", username = "u_$id", name = name)

    private fun game(
        id: String = "fgm_1",
        state: FisherGameState = FisherGameState.LOBBY,
        courseId: String = course,
        openedAt: Long = NOW - MINUTE,
        lastActivity: Long = openedAt,
        hostPlays: Boolean = false
    ) = FisherGame(
        id = id, courseId = courseId, quizId = "fqz_1", quizTitle = "Sea creatures", hostId = host, hostPlays = hostPlays,
        state = state, openedAt = openedAt, lastActivityAt = lastActivity, serverCounter = 4
    )

    private fun player(userId: String, slot: Int, points: Int, rightMs: Long = 0, place: Int? = null) = FisherGamePlayer(
        gameId = "fgm_1", userId = userId, courseId = course, look = "clown", slot = slot, points = points, rightMs = rightMs, place = place
    )

    private fun open(caller: String = host, quizId: String? = "fqz_1", on: FisherGameServiceImpl = service) =
        on.openRoom(course, caller, FisherOpenRoomRequest(quizId)).block()!!

    private fun conflict(call: () -> Unit): ResponseStatusException {
        val refusal = assertThrows(ResponseStatusException::class.java) { call() }
        assertEquals(HttpStatus.CONFLICT, refusal.statusCode)
        return refusal
    }

    private fun assertNoRoomWritten() {
        verify(fisherGameRepo, never()).saveAndFlush(anyValue<FisherGame>())
    }

    // ---- open a room ----

    @Test
    fun `a room opens as a lobby of the caller, who watches, with the quiz's title copied and the live address`() {
        val room = open()

        assertEquals("LOBBY", room.state)
        assertEquals(host, room.hostId)
        assertEquals("Cô Lan", room.hostName)
        assertEquals("fqz_1", room.quizId)
        assertEquals("Sea creatures", room.quizTitle)
        assertEquals(NOW, room.openedAt)
        assertEquals("wss://live.example/api/v1/courses/crs_1/games/tangerine-fisher/live", room.liveUrl)

        val saved = org.mockito.ArgumentCaptor.forClass(FisherGame::class.java)
        verify(fisherGameRepo).saveAndFlush(saved.capture())
        with(saved.value) {
            assertEquals(FisherGameState.LOBBY, state)
            assertEquals(course, courseId)
            assertFalse(hostPlays)
            assertEquals(NOW, openedAt)
            assertEquals(NOW, lastActivityAt)
            assertEquals(0, serverCounter)
            assertNull(serverName)
        }
    }

    @Test
    fun `an open locks the quiz row, counts its questions, takes the opens' lock, then counts the rooms and inserts`() {
        open()
        val order = inOrder(fisherQuizRepo, fisherQuestionRepo, fisherGameRepo)
        order.verify(fisherQuizRepo).lockByIdAndCourseId("fqz_1", course)
        order.verify(fisherQuestionRepo).countByQuizId("fqz_1")
        order.verify(fisherGameRepo).lockOpens(anyLong())
        order.verify(fisherGameRepo).lockByStateIn(UNFINISHED)
        order.verify(fisherGameRepo).saveAndFlush(anyValue<FisherGame>())
        verify(fisherQuizRepo, never()).findByIdAndCourseId(anyString(), anyString())
    }

    @Test
    fun `a student cannot open a room`() {
        assertThrows(UnauthorizedException::class.java) { open(student) }
        verifyNoInteractions(fisherQuizRepo, fisherGameRepo)
    }

    @Test
    fun `a blank live address refuses every room with 503`() {
        for (url in listOf("", "   ")) {
            val refusal = assertThrows(ResponseStatusException::class.java) { open(on = service(url)) }
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, refusal.statusCode)
            assertEquals("Live games are not switched on yet.", refusal.reason)
        }
        verifyNoInteractions(fisherQuizRepo, fisherGameRepo)
    }

    @Test
    fun `a quiz with no questions cannot open a room`() {
        `when`(fisherQuestionRepo.countByQuizId("fqz_1")).thenReturn(0)
        assertThrows(BadRequestException::class.java) { open() }
        assertNoRoomWritten()
    }

    @Test
    fun `a missing quiz id is a 400 and another course's or a deleted quiz a 404`() {
        assertThrows(BadRequestException::class.java) { open(quizId = null) }
        assertThrows(BadRequestException::class.java) { open(quizId = " ") }
        assertThrows(ResourceNotFoundException::class.java) { open(quizId = "fqz_gone") }
        assertNoRoomWritten()
    }

    @Test
    fun `a course with an unfinished room that has not expired cannot open another`() {
        for (state in UNFINISHED) {
            `when`(fisherGameRepo.lockByStateIn(UNFINISHED)).thenReturn(listOf(game(state = state, openedAt = NOW - 29 * MINUTE, lastActivity = NOW - 14 * MINUTE)))
            conflict { open() }
        }
        assertNoRoomWritten()
    }

    @Test
    fun `30 unfinished rooms over all courses refuse a 31st`() {
        val rooms = (1..30).map { game(id = "fgm_$it", courseId = "crs_other$it") }
        `when`(fisherGameRepo.lockByStateIn(UNFINISHED)).thenReturn(rooms)
        val refusal = conflict { open() }
        assertTrue(refusal.reason!!.startsWith("30 rooms are open"), refusal.reason)
        assertNoRoomWritten()

        `when`(fisherGameRepo.lockByStateIn(UNFINISHED)).thenReturn(rooms.drop(1))
        assertEquals("LOBBY", open().state)
    }

    @Test
    fun `two opens of one course that pass the count meet the unique index, and the loser gets a worded 409`() {
        `when`(fisherGameRepo.saveAndFlush(anyValue<FisherGame>())).thenThrow(
            DataIntegrityViolationException(
                "could not execute statement",
                RuntimeException("""ERROR: duplicate key value violates unique constraint "fisher_games_course_id_unfinished_key"""")
            )
        )
        val refusal = conflict { open() }
        assertEquals("This course already has an open room. Close it before opening another.", refusal.reason)
    }

    @Test
    fun `another integrity error on open is not passed off as an open room`() {
        `when`(fisherGameRepo.saveAndFlush(anyValue<FisherGame>())).thenThrow(DataIntegrityViolationException("fk"))
        assertThrows(DataIntegrityViolationException::class.java) { open() }
    }

    @Test
    fun `an open closes an expired lobby of its course and opens beside it`() {
        val stale = game(openedAt = NOW - 30 * MINUTE)
        `when`(fisherGameRepo.lockByStateIn(UNFINISHED)).thenReturn(listOf(stale))

        assertEquals("LOBBY", open().state)
        assertEquals(FisherGameState.CLOSED, stale.state)
        assertEquals(NOW, stale.finishedAt)
        assertEquals(5, stale.serverCounter)
    }

    @Test
    fun `an open finishes an expired started game early, ranked from its saved points, and it no longer counts`() {
        val stale = game(id = "fgm_1", state = FisherGameState.RUNNING, courseId = "crs_other", lastActivity = NOW - 15 * MINUTE)
        val others = (2..30).map { game(id = "fgm_$it", courseId = "crs_other$it") }
        val rows = listOf(player("usr_a", 0, 900, 4000), player("usr_b", 1, 1500, 9000), player(host, 2, 0))
        `when`(fisherGamePlayerRepo.findByGameIdOrderBySlotAsc("fgm_1")).thenReturn(rows)
        `when`(fisherGameRepo.lockByStateIn(UNFINISHED)).thenReturn(listOf(stale) + others)

        assertEquals("LOBBY", open().state)
        assertEquals(FisherGameState.FINISHED, stale.state)
        assertTrue(stale.endedEarly)
        assertEquals(NOW, stale.finishedAt)
        assertEquals(5, stale.serverCounter)
        // The host watches: their row ranks nowhere.
        assertEquals(listOf(2, 1, null), rows.map { it.place })
    }

    // ---- read the open room ----

    @Test
    fun `anyone enrolled reads the course's open room, and nobody else`() {
        `when`(fisherGameRepo.findByCourseIdAndStateIn(course, UNFINISHED)).thenReturn(listOf(game(state = FisherGameState.RUNNING)))
        val room = service.openRoomOf(course, student).block()!!.room!!
        assertEquals("fgm_1", room.id)
        assertEquals("RUNNING", room.state)
        assertEquals("wss://live.example/api/v1/courses/crs_1/games/tangerine-fisher/live", room.liveUrl)

        assertThrows(UnauthorizedException::class.java) { service.openRoomOf(course, stranger).block() }
    }

    @Test
    fun `a course with no unfinished room reads null`() {
        assertNull(service.openRoomOf(course, student).block()!!.room)
    }

    @Test
    fun `a read finds an expired lobby, locks it, closes it, and reads no room`() {
        val stale = game(openedAt = NOW - 31 * MINUTE)
        `when`(fisherGameRepo.findByCourseIdAndStateIn(course, UNFINISHED)).thenReturn(listOf(stale.copy()), emptyList())
        `when`(fisherGameRepo.lockById("fgm_1")).thenReturn(stale)

        assertNull(service.openRoomOf(course, student).block()!!.room)
        assertEquals(FisherGameState.CLOSED, stale.state)
        assertEquals(stale.openedAt + 30 * MINUTE, stale.finishedAt)
    }

    @Test
    fun `a read whose game was saved again before its lock leaves it running`() {
        // Read unlocked as expired; by the time of the lock a question had ended, so it is not.
        val read = game(state = FisherGameState.RUNNING, lastActivity = NOW - 16 * MINUTE)
        val locked = read.copy(lastActivityAt = NOW - MINUTE)
        `when`(fisherGameRepo.findByCourseIdAndStateIn(course, UNFINISHED)).thenReturn(listOf(read), listOf(locked))
        `when`(fisherGameRepo.lockById("fgm_1")).thenReturn(locked)

        assertEquals("RUNNING", service.openRoomOf(course, student).block()!!.room!!.state)
        verify(fisherGameRepo, never()).saveAndFlush(anyValue<FisherGame>())
    }

    // ---- close a room ----

    /** [game] as the close reads it, first with no lock, then locked. */
    private fun closable(game: FisherGame) {
        `when`(fisherGameRepo.findByIdAndCourseId(game.id, course)).thenReturn(game)
        `when`(fisherGameRepo.lockByIdAndCourseId(game.id, course)).thenReturn(game)
    }

    @Test
    fun `only the room's host closes it, and another teacher and a student are refused`() {
        val lobby = game()
        closable(lobby)
        for (caller in listOf(otherTeacher, student, stranger)) {
            assertThrows(UnauthorizedException::class.java) { service.closeRoom(course, "fgm_1", caller).block() }
        }
        assertEquals(FisherGameState.LOBBY, lobby.state)
        assertEquals(4, lobby.serverCounter)
        verify(fisherGameRepo, never()).saveAndFlush(anyValue<FisherGame>())
        // Nobody but the host takes the row lock that a live save waits on.
        verify(fisherGameRepo, never()).lockByIdAndCourseId(anyString(), anyString())
    }

    @Test
    fun `a closed lobby becomes CLOSED and its counter rises`() {
        val lobby = game()
        closable(lobby)

        service.closeRoom(course, "fgm_1", host).block()

        assertEquals(FisherGameState.CLOSED, lobby.state)
        assertEquals(NOW, lobby.finishedAt)
        assertFalse(lobby.endedEarly)
        assertEquals(5, lobby.serverCounter)
        verify(fisherGameRepo).saveAndFlush(lobby)
    }

    @Test
    fun `a closed running game is FINISHED, ended early, ranked from its saved points, its counter raised`() {
        val running = game(state = FisherGameState.RUNNING, hostPlays = true, lastActivity = NOW - MINUTE)
        // Equal points: the lower total time ranks higher. The playing host ranks like anyone.
        val rows = listOf(player(host, 0, 1400, 7000), player("usr_a", 1, 1400, 5000), player("usr_b", 2, 600, 1000))
        closable(running)
        `when`(fisherGamePlayerRepo.findByGameIdOrderBySlotAsc("fgm_1")).thenReturn(rows)

        service.closeRoom(course, "fgm_1", host).block()

        assertEquals(FisherGameState.FINISHED, running.state)
        assertTrue(running.endedEarly)
        assertEquals(NOW, running.finishedAt)
        assertEquals(5, running.serverCounter)
        assertEquals(listOf(2, 1, 3), rows.map { it.place })
        verify(fisherGamePlayerRepo).saveAll(rows)
    }

    @Test
    fun `a close of a room that already ended changes nothing`() {
        for (state in listOf(FisherGameState.CLOSED, FisherGameState.FINISHED)) {
            val over = game(state = state)
            closable(over)
            service.closeRoom(course, "fgm_1", host).block()
            assertEquals(state, over.state)
            assertEquals(4, over.serverCounter)
        }
        verify(fisherGameRepo, never()).saveAndFlush(anyValue<FisherGame>())
    }

    @Test
    fun `the host's close marks a lobby and a running game as closed by the host, in the end's own write`() {
        var markedAtFlush: Boolean? = null
        doAnswer { (it.arguments[0] as FisherGame).also { g -> markedAtFlush = g.closedByHost } }
            .`when`(fisherGameRepo).saveAndFlush(anyValue<FisherGame>())
        `when`(fisherGamePlayerRepo.findByGameIdOrderBySlotAsc("fgm_1")).thenReturn(emptyList())
        for (state in listOf(FisherGameState.LOBBY, FisherGameState.RUNNING)) {
            val room = game(state = state)
            closable(room)
            markedAtFlush = null

            service.closeRoom(course, "fgm_1", host).block()

            assertTrue(room.closedByHost, "$state")
            assertEquals(true, markedAtFlush, "$state: the mark goes out in the flush that ends the game")
            assertEquals(5, room.serverCounter)
        }
    }

    @Test
    fun `a close of a room that already ended, by expiry or another close, leaves its mark as it is`() {
        for ((state, mark) in listOf(FisherGameState.CLOSED to false, FisherGameState.FINISHED to false, FisherGameState.CLOSED to true)) {
            val over = game(state = state).also { it.closedByHost = mark }
            closable(over)
            service.closeRoom(course, "fgm_1", host).block()
            assertEquals(mark, over.closedByHost)
            assertEquals(4, over.serverCounter)
        }
        verify(fisherGameRepo, never()).saveAndFlush(anyValue<FisherGame>())
    }

    @Test
    fun `a close that finds its lobby expired ends it by expiry, not marked as the host's`() {
        val stale = game(openedAt = NOW - 31 * MINUTE)
        closable(stale)

        service.closeRoom(course, "fgm_1", host).block()

        assertEquals(FisherGameState.CLOSED, stale.state)
        assertEquals(stale.openedAt + 30 * MINUTE, stale.finishedAt)
        assertFalse(stale.closedByHost)
        assertEquals(5, stale.serverCounter)
    }

    @Test
    fun `expiry and a course delete end a game with no host's mark`() {
        val ending = FisherGameEnding(fisherGameRepo, fisherGamePlayerRepo, fisherProperties())
        `when`(fisherGamePlayerRepo.findByGameIdOrderBySlotAsc(anyString())).thenReturn(emptyList())
        val lobby = ending.settleLocked(game(openedAt = NOW - 31 * MINUTE), NOW)
        val running = ending.settleLocked(game(state = FisherGameState.RUNNING, lastActivity = NOW - 16 * MINUTE), NOW)
        assertEquals(listOf(FisherGameState.CLOSED, FisherGameState.FINISHED), listOf(lobby.state, running.state))
        assertFalse(lobby.closedByHost)
        assertFalse(running.closedByHost)

        for (state in listOf(FisherGameState.LOBBY, FisherGameState.RUNNING)) {
            val live = game(state = state)
            `when`(fisherGameRepo.lockByCourseIdAndStateIn(course, UNFINISHED)).thenReturn(listOf(live))
            ending.endCourse(course, NOW)
            assertTrue(live.state !in UNFINISHED, "$state")
            assertFalse(live.closedByHost, "$state")
            assertEquals(5, live.serverCounter)
        }
    }

    @Test
    fun `a close of another course's room or a missing one is a 404`() {
        assertThrows(ResourceNotFoundException::class.java) { service.closeRoom(course, "fgm_elsewhere", host).block() }
        verify(fisherGameRepo, never()).lockByIdAndCourseId(anyString(), anyString())
    }

    // ---- finished games and their rankings ----

    private fun finished(id: String = "fgm_1") = game(id = id, state = FisherGameState.FINISHED).also {
        it.finishedAt = NOW - MINUTE
        it.endedEarly = true
    }

    @Test
    fun `a ranking reads the game's own title and its ranked rows in place order, with names from users, after its quiz was deleted`() {
        `when`(fisherGameRepo.findByIdAndCourseId("fgm_1", course)).thenReturn(finished())
        val rows = listOf(player("usr_a", 1, 1500, place = 1), player("usr_b", 0, 900, place = 2))
        `when`(fisherGamePlayerRepo.findByGameIdAndPlaceIsNotNullOrderByPlaceAsc("fgm_1")).thenReturn(rows)
        `when`(userRepo.findAllById(listOf("usr_a", "usr_b"))).thenReturn(listOf(user("usr_a", "An"), user("usr_b", " ")))

        val ranking = service.ranking(course, "fgm_1", otherTeacher).block()!!

        assertEquals("Sea creatures", ranking.quizTitle)
        assertEquals(NOW - MINUTE, ranking.finishedAt)
        assertTrue(ranking.endedEarly)
        assertEquals(listOf("usr_a" to 1, "usr_b" to 2), ranking.ranking.map { it.id to it.place })
        // A blank name shows the username.
        assertEquals(listOf("An", "u_usr_b"), ranking.ranking.map { it.name })
        assertEquals(listOf(1500, 900), ranking.ranking.map { it.points })
        // The quiz is never read: the game holds its own copy.
        verifyNoInteractions(fisherQuizRepo, fisherQuestionRepo)
    }

    @Test
    fun `a student cannot read a ranking or the finished games`() {
        `when`(fisherGameRepo.findByIdAndCourseId("fgm_1", course)).thenReturn(finished())
        assertThrows(UnauthorizedException::class.java) { service.ranking(course, "fgm_1", student).block() }
        assertThrows(UnauthorizedException::class.java) { service.pageFinished(course, student, null, null).block() }
        verify(fisherGamePlayerRepo, never()).findByGameIdAndPlaceIsNotNullOrderByPlaceAsc(anyString())
    }

    @Test
    fun `a ranking of another course's game or of one not finished is a 404`() {
        assertThrows(ResourceNotFoundException::class.java) { service.ranking(course, "fgm_elsewhere", host).block() }
        for (state in listOf(FisherGameState.LOBBY, FisherGameState.RUNNING, FisherGameState.CLOSED)) {
            `when`(fisherGameRepo.findByIdAndCourseId("fgm_1", course)).thenReturn(game(state = state))
            assertThrows(ResourceNotFoundException::class.java) { service.ranking(course, "fgm_1", host).block() }
        }
    }

    @Test
    fun `a ranking read finishes an expired started game first`() {
        val stale = game(state = FisherGameState.RUNNING, lastActivity = NOW - 20 * MINUTE)
        `when`(fisherGameRepo.findByCourseIdAndStateIn(course, UNFINISHED)).thenReturn(listOf(stale.copy()))
        `when`(fisherGameRepo.lockById("fgm_1")).thenReturn(stale)
        `when`(fisherGamePlayerRepo.findByGameIdOrderBySlotAsc("fgm_1")).thenReturn(listOf(player("usr_a", 0, 700)))
        `when`(fisherGameRepo.findByIdAndCourseId("fgm_1", course)).thenReturn(stale)

        val ranking = service.ranking(course, "fgm_1", host).block()!!

        assertTrue(ranking.endedEarly)
        assertEquals(NOW - 5 * MINUTE, ranking.finishedAt)
    }

    // ---- the finished list, a page at a time ----

    private fun finishedAt(id: String, at: Long) = finished(id).also { it.finishedAt = at }

    @Test
    fun `a page of finished games refuses a student before any input is read or any row`() {
        for (cursor in listOf(null, "!!not-a-cursor")) {
            assertThrows(UnauthorizedException::class.java) { service.pageFinished(course, student, "6", cursor).block() }
            assertThrows(UnauthorizedException::class.java) { service.pageFinished(course, stranger, "6", cursor).block() }
        }
        verifyNoInteractions(fisherGameRepo, fisherGamePlayerRepo)
    }

    @Test
    fun `a page of finished games of an unknown course is a 404`() {
        `when`(courseRepo.existsById("crs_gone")).thenReturn(false)
        assertThrows(ResourceNotFoundException::class.java) { service.pageFinished("crs_gone", host, "6", null).block() }
        verifyNoInteractions(fisherGameRepo)
    }

    @Test
    fun `a page of finished games reads limit plus one, the limit clamped to 1 to 100 and 20 when it is no number`() {
        for ((raw, size) in listOf("6" to 6, "500" to 100, "0" to 1, "-4" to 1, "" to 20, "abc" to 20, null to 20)) {
            `when`(fisherGameRepo.findFinishedPage(course, null, size + 1)).thenReturn(emptyList())
            service.pageFinished(course, host, raw, null).block()
            verify(fisherGameRepo, org.mockito.Mockito.atLeastOnce()).findFinishedPage(course, null, size + 1)
        }
    }

    @Test
    fun `a page has nextCursor only when the extra row came back, and it names the last kept game`() {
        val rows = listOf(finishedAt("fgm_c", 300), finishedAt("fgm_b", 200), finishedAt("fgm_a", 100))
        `when`(fisherGameRepo.findFinishedPage(course, null, 3)).thenReturn(rows)
        `when`(fisherGamePlayerRepo.countRanked(listOf("fgm_c", "fgm_b"))).thenReturn(listOf(arrayOf<Any>("fgm_b", 4L)))

        val page = service.pageFinished(course, host, "2", null).block()!!

        assertEquals(listOf("fgm_c" to 0, "fgm_b" to 4), page.items.map { it.id to it.players })
        assertEquals(listOf("200", "fgm_b"), Cursor.decode(page.nextCursor, 2))
        assertEquals("Sea creatures", page.items.first().quizTitle)

        `when`(fisherGameRepo.findFinishedPage(course, null, 4)).thenReturn(rows)
        val last = service.pageFinished(course, host, "3", null).block()!!
        assertEquals(3, last.items.size)
        assertNull(last.nextCursor)
    }

    @Test
    fun `the cursor reaches the query as the last game's finish time and id`() {
        `when`(fisherGameRepo.findFinishedPage(course, FisherFinishedKey(200, "fgm_b"), 3)).thenReturn(emptyList())
        val page = service.pageFinished(course, host, "2", Cursor.encode(200L, "fgm_b")).block()!!
        assertTrue(page.items.isEmpty())
        assertNull(page.nextCursor)
        verify(fisherGameRepo).findFinishedPage(course, FisherFinishedKey(200, "fgm_b"), 3)
    }

    @Test
    fun `ranked players are counted for the page's games only, in one query, and none for an empty page`() {
        val rows = listOf(finishedAt("fgm_c", 300), finishedAt("fgm_b", 200), finishedAt("fgm_a", 100))
        `when`(fisherGameRepo.findFinishedPage(course, null, 3)).thenReturn(rows)
        `when`(fisherGamePlayerRepo.countRanked(anyValue<Collection<String>>())).thenReturn(emptyList())
        service.pageFinished(course, host, "2", null).block()
        verify(fisherGamePlayerRepo).countRanked(listOf("fgm_c", "fgm_b"))
        verify(fisherGamePlayerRepo, never()).countRanked(listOf("fgm_c", "fgm_b", "fgm_a"))

        `when`(fisherGameRepo.findFinishedPage(course, null, 21)).thenReturn(emptyList())
        service.pageFinished(course, host, null, null).block()
        verify(fisherGamePlayerRepo, org.mockito.Mockito.times(1)).countRanked(anyValue<Collection<String>>())
    }

    @Test
    fun `a malformed cursor is a 400 and nothing is read or settled`() {
        for (bad in listOf("!!", "abc", Cursor.encode("only-one"), Cursor.encode("not-a-number", "fgm_b"))) {
            assertThrows(BadRequestException::class.java, { service.pageFinished(course, host, "6", bad).block() }, bad)
        }
        verifyNoInteractions(fisherGameRepo, fisherGamePlayerRepo)
    }

    @Test
    fun `a page of finished games still settles the course's expired game first`() {
        val stale = game(state = FisherGameState.RUNNING, lastActivity = NOW - 20 * MINUTE)
        `when`(fisherGameRepo.findByCourseIdAndStateIn(course, UNFINISHED)).thenReturn(listOf(stale.copy()))
        `when`(fisherGameRepo.lockById("fgm_1")).thenReturn(stale)
        `when`(fisherGamePlayerRepo.findByGameIdOrderBySlotAsc("fgm_1")).thenReturn(listOf(player("usr_a", 0, 700)))
        `when`(fisherGameRepo.findFinishedPage(course, null, 21)).thenReturn(listOf(stale))

        service.pageFinished(course, host, null, null).block()

        val order = inOrder(fisherGameRepo)
        order.verify(fisherGameRepo).lockById("fgm_1")
        order.verify(fisherGameRepo).findFinishedPage(course, null, 21)
        assertEquals(FisherGameState.FINISHED, stale.state)
    }

    // ---- the quiz delete's check ----

    @Test
    fun `a quiz's expired game is ended by the delete's check and no longer blocks, and a live one does`() {
        val ending = FisherGameEnding(fisherGameRepo, fisherGamePlayerRepo, fisherProperties())
        val stale = game(openedAt = NOW - 45 * MINUTE)
        `when`(fisherGameRepo.lockByQuizIdAndStateIn("fqz_1", UNFINISHED)).thenReturn(listOf(stale))
        assertFalse(ending.hasUnfinished("fqz_1", NOW))
        assertEquals(FisherGameState.CLOSED, stale.state)

        `when`(fisherGameRepo.lockByQuizIdAndStateIn("fqz_1", UNFINISHED)).thenReturn(listOf(game(state = FisherGameState.RUNNING, lastActivity = NOW - 14 * MINUTE)))
        assertTrue(ending.hasUnfinished("fqz_1", NOW))
    }
}
