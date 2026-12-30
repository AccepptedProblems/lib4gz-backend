package com.example.lib4gz.admin

import com.example.lib4gz.MigrationCheckGuard
import com.example.lib4gz.auth.job.RefreshTokenCleanupJob
import com.example.lib4gz.auth.job.RegistrationCleanupJob
import com.example.lib4gz.auth.repo.UserRepo
import com.example.lib4gz.auth.service.RefreshTokenService
import com.example.lib4gz.board.job.BoardAttachmentSweepJob
import com.example.lib4gz.common.activity.ActivityService
import com.example.lib4gz.common.config.security.JwtProvider
import com.example.lib4gz.common.notification.inbox.InboxCleanupJob
import com.example.lib4gz.exercise.job.AttachmentSweepJob
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request
import java.time.LocalDate
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/** The admin addresses against a real Postgres, through the real security filters. See `Lib4gzApplicationTests`. */
@EnabledIfEnvironmentVariable(named = "MIGRATION_CHECK", matches = "true")
@Import(MigrationCheckGuard::class)
@SpringBootTest(
    properties = [
        "spring.flyway.enabled=\${MIGRATION_CHECK:false}",
        "spring.jpa.hibernate.ddl-auto=\${MIGRATION_SCHEMA_CHECK:none}",
        "spring.jpa.properties.hibernate.boot.allow_jdbc_metadata_access=false",
    ]
)
@AutoConfigureMockMvc
class AdminDatabaseTest {

    @MockitoBean private lateinit var registrationCleanupJob: RegistrationCleanupJob
    @MockitoBean private lateinit var attachmentSweepJob: AttachmentSweepJob
    @MockitoBean private lateinit var boardAttachmentSweepJob: BoardAttachmentSweepJob
    @MockitoBean private lateinit var refreshTokenCleanupJob: RefreshTokenCleanupJob
    @MockitoBean private lateinit var inboxCleanupJob: InboxCleanupJob

    @Autowired private lateinit var mvc: MockMvc
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var dataSource: DataSource
    @Autowired private lateinit var jwt: JwtProvider
    @Autowired private lateinit var userRepo: UserRepo
    @Autowired private lateinit var activity: ActivityService
    @Autowired private lateinit var refreshTokens: RefreshTokenService
    @Autowired private lateinit var encoder: PasswordEncoder
    @Autowired private lateinit var json: ObjectMapper
    @Autowired private lateinit var transactions: TransactionTemplate

    private lateinit var admin: String

    @BeforeEach
    fun setUp() {
        assumeTrue(MigrationCheckGuard.isLocal(MigrationCheckGuard.urlOf(dataSource)))
        admin = newUser("ADMIN")
    }

    private class Answer(val status: Int, val body: JsonNode)

    private fun newUser(vararg roles: String, tag: String = "a", password: String? = null): String {
        val id = "usr_$tag" + UUID.randomUUID().toString().replace("-", "").take(12)
        val now = System.currentTimeMillis()
        jdbc.update(
            "INSERT INTO users (id, username, name, email, password_hash, email_verified, status, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, ?, true, 'ACTIVE', ?, ?)",
            id, id, "Name $id", "$id@x.com", password?.let(encoder::encode), now, now
        )
        (roles.toList() + "USER").forEach { jdbc.update("INSERT INTO user_global_roles (user_id, role) VALUES (?, ?)", id, it) }
        return id
    }

    private fun newCourse(owner: String, deleted: Boolean = false): String {
        val id = "crs_" + UUID.randomUUID().toString().replace("-", "").take(12)
        val now = System.currentTimeMillis()
        jdbc.update(
            "INSERT INTO courses (id, code, title, visibility, created_by, created_at, updated_at, deleted_at) VALUES (?, ?, ?, 'PRIVATE', ?, ?, ?, ?)",
            id, id.takeLast(10), "Course $id", owner, now, now, if (deleted) now else null
        )
        enroll(id, owner, "TEACHER")
        return id
    }

    private fun enroll(course: String, user: String, role: String = "LEARNER", status: String = "ACTIVE") {
        val now = System.currentTimeMillis()
        jdbc.update(
            "INSERT INTO enrollments (id, course_id, user_id, role, status, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
            "enr_" + UUID.randomUUID().toString().take(20), course, user, role, status, now, now
        )
    }

    private fun usedOn(user: String, daysAgo: Long) {
        jdbc.update("INSERT INTO user_activity_days (user_id, day) VALUES (?, ?)", user, activity.today().minusDays(daysAgo))
    }

    private fun call(method: HttpMethod, path: String, user: String?, body: String? = null): Answer {
        val ask = request(method, java.net.URI(path)).contentType(MediaType.APPLICATION_JSON)
        if (user != null) ask.header("access_token", jwt.generateAccessToken(userRepo.findById(user).get()).token)
        if (body != null) ask.content(body)
        val first = mvc.perform(ask).andReturn()
        val done = if (first.request.isAsyncStarted) mvc.perform(asyncDispatch(first)).andReturn() else first
        return Answer(done.response.status, json.readTree(done.response.getContentAsString(Charsets.UTF_8).ifBlank { "{}" }))
    }

    private fun get(path: String, user: String? = admin) = call(HttpMethod.GET, path, user)

    private fun ids(path: String) = get(path).body["items"].map { it["id"].asText() }

    private fun actionsOn(user: String) =
        jdbc.queryForList("SELECT action FROM admin_actions WHERE target_user_id = ? ORDER BY created_at, id", String::class.java, user)

    @Test
    fun `only an admin reaches any admin address`() {
        val student = newUser()
        val teacher = newUser("TEACHER")
        val addresses = listOf(
            HttpMethod.GET to "/v1/admin/overview",
            HttpMethod.GET to "/v1/admin/users",
            HttpMethod.GET to "/v1/admin/users/$student",
            HttpMethod.PUT to "/v1/admin/users/$student/teacher",
            HttpMethod.DELETE to "/v1/admin/users/$student/teacher",
            HttpMethod.PUT to "/v1/admin/users/$student/block",
            HttpMethod.DELETE to "/v1/admin/users/$student/block",
            HttpMethod.GET to "/v1/admin/actions",
            HttpMethod.GET to "/v1/admin/announcements",
            HttpMethod.POST to "/v1/admin/announcements",
            HttpMethod.POST to "/v1/admin/announcements/x/end",
        )
        for ((method, path) in addresses) {
            assertEquals(401, call(method, path, null).status, "$method $path signed out")
            assertEquals(403, call(method, path, student).status, "$method $path as a student")
            assertEquals(403, call(method, path, teacher).status, "$method $path as a teacher")
        }
        assertEquals(200, get("/v1/admin/overview").status)
        assertEquals(emptyList<String>(), actionsOn(student))
    }

    @Test
    fun `an admin who loses the role is refused with the same token`() {
        val token = jwt.generateAccessToken(userRepo.findById(admin).get()).token
        jdbc.update("DELETE FROM user_global_roles WHERE user_id = ? AND role = 'ADMIN'", admin)
        val answer = mvc.perform(request(HttpMethod.GET, "/v1/admin/overview").header("access_token", token)).andReturn()
        assertEquals(403, answer.response.status)
    }

    @Test
    fun `the overview counts each person once, on the right side of each window`() {
        val before = get("/v1/admin/overview").body
        val today = newUser(); usedOn(today, 0); usedOn(today, 1); usedOn(today, 5)
        val sixDays = newUser("TEACHER"); usedOn(sixDays, 6); newCourse(sixDays); newCourse(sixDays, deleted = true)
        val sevenDays = newUser("TEACHER"); usedOn(sevenDays, 7)
        val month = newUser(); usedOn(month, 29)
        val older = newUser(); usedOn(older, 30)
        val old = newUser()
        jdbc.update("UPDATE users SET created_at = ? WHERE id = ?", activity.startOf(activity.today().minusDays(6)) - 1, old)
        val after = get("/v1/admin/overview").body

        fun grew(group: String, name: String) = after[group][name].asLong() - before[group][name].asLong()
        assertEquals(6, grew("users", "total"))
        assertEquals(2, grew("users", "active7"))
        assertEquals(4, grew("users", "active30"))
        assertEquals(5, grew("users", "new7"))
        assertEquals(6, grew("users", "new30"))
        assertEquals(2, grew("teachers", "total"))
        assertEquals(1, grew("teachers", "active7"))
        assertEquals(2, grew("teachers", "active30"))
        assertEquals(1, grew("teachers", "withCourse"))
        assertEquals(1, after["courses"].asLong() - before["courses"].asLong())
        val daily = after["daily"]
        assertEquals(30, daily.size())
        assertEquals(activity.today().toString(), daily.last()["day"].asText())
        assertEquals(1, daily.last()["active"].asLong() - before["daily"].last()["active"].asLong())
        assertEquals(5, daily.last()["joined"].asLong() - before["daily"].last()["joined"].asLong())
        assertEquals(1, daily[23]["joined"].asLong() - before["daily"][23]["joined"].asLong() + daily[22]["joined"].asLong() - before["daily"][22]["joined"].asLong())
    }

    @Test
    fun `signing in and renewing each record the day once`() {
        val user = newUser(password = "long enough")
        val login = call(HttpMethod.POST, "/v1/auth/login", null, """{"username":"$user","password":"long enough"}""")
        assertEquals(200, login.status)
        val renew = call(HttpMethod.POST, "/v1/auth/refresh-token", null, """{"refreshToken":"${login.body["refreshToken"]["token"].asText()}"}""")
        assertEquals(200, renew.status)
        assertEquals(
            listOf(activity.today()),
            jdbc.query("SELECT day FROM user_activity_days WHERE user_id = ? AND NOT recovered", { r, _ -> r.getObject(1, LocalDate::class.java) }, user)
        )
        assertEquals(activity.today().toString(), get("/v1/admin/users/$user").body["user"]["lastActiveDay"].asText())
    }

    @Test
    fun `a visit that cannot be recorded does not fail`() {
        activity.recordVisit("usr_nobody")
    }

    @Test
    fun `the people list filters, searches and pages without losing or repeating anyone`() {
        val tag = "q" + UUID.randomUUID().toString().take(6)
        val active = newUser(tag = tag); usedOn(active, 0)
        val lastMonth = newUser(tag = tag); usedOn(lastMonth, 20)
        val away = newUser(tag = tag); usedOn(away, 40)
        val teacher = newUser("TEACHER", tag = tag)
        val busyTeacher = newUser("TEACHER", tag = tag); newCourse(busyTeacher)
        val blocked = newUser(tag = tag); call(HttpMethod.PUT, "/v1/admin/users/$blocked/block", admin)
        val all = setOf(active, lastMonth, away, teacher, busyTeacher, blocked)

        fun found(rest: String) = ids("/v1/admin/users?q=$tag$rest").toSet()
        assertEquals(all, found(""))
        assertEquals(all, ids("/v1/admin/users?q=${tag.uppercase()}").toSet())
        assertEquals(setOf(active), found("&filter=ACTIVE_7"))
        assertEquals(setOf(active, lastMonth), found("&filter=ACTIVE_30"))
        assertEquals(all - active - lastMonth, found("&filter=INACTIVE_30"))
        assertEquals(setOf(blocked), found("&filter=BLOCKED"))
        assertEquals(setOf(teacher, busyTeacher), found("&role=TEACHER"))
        assertEquals(setOf(teacher), found("&role=TEACHER&filter=NO_COURSE"))
        assertEquals(emptySet<String>(), ids("/v1/admin/users?q=${tag}%25").toSet())

        val walked = mutableListOf<String>()
        var cursor: String? = null
        do {
            val page = get("/v1/admin/users?q=$tag&limit=2" + (cursor?.let { "&cursor=$it" } ?: "")).body
            walked += page["items"].map { it["id"].asText() }
            cursor = page["nextCursor"].takeUnless { it.isNull }?.asText()
        } while (cursor != null)
        assertEquals(6, walked.size)
        assertEquals(all, walked.toSet())

        assertEquals(400, get("/v1/admin/users?filter=NOPE").status)
        assertEquals(400, get("/v1/admin/users?role=ADMIN").status)
        assertEquals(400, get("/v1/admin/users?cursor=nope").status)
    }

    @Test
    fun `a teacher's figures count learners once and leave out deleted courses`() {
        val teacher = newUser("TEACHER")
        val one = newCourse(teacher)
        val two = newCourse(teacher)
        val gone = newCourse(teacher, deleted = true)
        val alice = newUser(); val bob = newUser(); val waiting = newUser(); val helper = newUser()
        enroll(one, alice); enroll(two, alice); enroll(two, bob)
        enroll(one, waiting, status = "PENDING"); enroll(one, helper, role = "TEACHER"); enroll(gone, waiting)

        val detail = get("/v1/admin/users/$teacher").body
        assertEquals(2, detail["user"]["students"].asInt())
        assertEquals(2, detail["user"]["coursesCreated"].asInt())
        assertEquals(0, detail["user"]["coursesJoined"].asInt())
        assertEquals(setOf(one to 1, two to 2), detail["created"].map { it["id"].asText() to it["students"].asInt() }.toSet())
        assertEquals(2, get("/v1/admin/users/$alice").body["user"]["coursesJoined"].asInt())
        assertEquals("PENDING", get("/v1/admin/users/$waiting").body["joined"].single()["status"].asText())
        assertEquals(404, get("/v1/admin/users/usr_nobody").status)
    }

    @Test
    fun `making and removing a teacher takes effect at once and is written down once`() {
        val user = newUser()
        val course = """{"title":"T","visibility":"PRIVATE"}"""
        assertEquals(403, call(HttpMethod.POST, "/v1/courses", user, course).status)

        repeat(2) { assertEquals(200, call(HttpMethod.PUT, "/v1/admin/users/$user/teacher", admin).status) }
        val created = call(HttpMethod.POST, "/v1/courses", user, course)
        assertTrue(created.status in 200..201, "status ${created.status}")

        repeat(2) { assertEquals(200, call(HttpMethod.DELETE, "/v1/admin/users/$user/teacher", admin).status) }
        assertEquals(403, call(HttpMethod.POST, "/v1/courses", user, course).status)
        assertEquals(200, get("/v1/courses/${created.body["id"].asText()}", user).status)
        assertEquals(listOf("TEACHER_GRANTED", "TEACHER_REMOVED"), actionsOn(user))
        assertEquals(404, call(HttpMethod.PUT, "/v1/admin/users/usr_nobody/teacher", admin).status)
    }

    @Test
    fun `a blocked person is refused everywhere until unblocked`() {
        val user = newUser(password = "long enough")
        val signIn = """{"username":"$user","password":"long enough"}"""
        val session = refreshTokens.issue(user).token
        assertEquals(200, get("/v1/users/me", user).status)

        assertEquals(true, call(HttpMethod.PUT, "/v1/admin/users/$user/block", admin).body["user"]["blocked"].asBoolean())
        assertEquals(401, get("/v1/users/me", user).status)
        assertEquals(401, call(HttpMethod.POST, "/v1/auth/refresh-token", null, """{"refreshToken":"$session"}""").status)
        val refused = call(HttpMethod.POST, "/v1/auth/login", null, signIn)
        assertEquals(403, refused.status)
        assertEquals("This account is blocked.", refused.body["errors"][0]["reason"].asText())
        assertEquals(401, call(HttpMethod.POST, "/v1/auth/login", null, signIn.replace("long enough", "wrong")).status)
        assertEquals(listOf(user), userRepo.findBlockedAmong(listOf(user, admin)))

        call(HttpMethod.DELETE, "/v1/admin/users/$user/block", admin)
        assertEquals(200, call(HttpMethod.POST, "/v1/auth/login", null, signIn).status)
        assertEquals(200, get("/v1/users/me", user).status)
        assertEquals(listOf("USER_BLOCKED", "USER_UNBLOCKED"), actionsOn(user))
    }

    @Test
    fun `a profile saved while the person is blocked keeps the block`() {
        val user = newUser()
        transactions.execute {
            val open = userRepo.findById(user).get()
            CompletableFuture.runAsync { call(HttpMethod.PUT, "/v1/admin/users/$user/block", admin) }.get(10, TimeUnit.SECONDS)
            open.name = "New name"
            userRepo.saveAndFlush(open)
        }
        val after = userRepo.findById(user).get()
        assertEquals("New name", after.name)
        assertTrue(after.isBlocked())
        assertEquals(listOf("USER_BLOCKED"), actionsOn(user))
    }

    @Test
    fun `an inactive account can be blocked too`() {
        val user = newUser()
        jdbc.update("UPDATE users SET status = 'INACTIVE' WHERE id = ?", user)
        assertEquals(true, call(HttpMethod.PUT, "/v1/admin/users/$user/block", admin).body["user"]["blocked"].asBoolean())
        assertEquals(listOf("USER_BLOCKED"), actionsOn(user))
    }

    @Test
    fun `no admin can be blocked, the caller included`() {
        val other = newUser("ADMIN")
        for (target in listOf(admin, other)) {
            assertEquals(400, call(HttpMethod.PUT, "/v1/admin/users/$target/block", admin).status)
            assertEquals(emptyList<String>(), actionsOn(target))
        }
        assertEquals(200, get("/v1/admin/overview").status)
    }

    private fun announce(audience: String, more: String = "") =
        call(HttpMethod.POST, "/v1/admin/announcements", admin, """{"audience":"$audience","title":" Hi ","body":"There"$more}""")

    private fun bell(user: String) = get("/v1/notifications?limit=100", user).body["items"].map { it["id"].asText() }

    @Test
    fun `an announcement reaches only its audience, and leaves when ended`() {
        val student = newUser(); val teacher = newUser("TEACHER")
        val all = announce("ALL", ""","link":"https://library4gz.com/x"""")
        assertEquals(201, all.status)
        assertEquals("LIVE", all.body["state"].asText())
        assertEquals("Hi", all.body["title"].asText())
        val teachers = announce("TEACHERS").body["id"].asText()
        val later = announce("ALL", ""","publishAt":${System.currentTimeMillis() + 3_600_000}""").body
        assertEquals("SCHEDULED", later["state"].asText())
        val everyone = all.body["id"].asText()

        assertEquals(listOf(true, false, false), listOf(everyone, teachers, later["id"].asText()).map { it in bell(student) })
        assertEquals(listOf(true, true, false), listOf(everyone, teachers, later["id"].asText()).map { it in bell(teacher) })

        for (id in listOf(everyone, teachers, later["id"].asText())) {
            repeat(2) { assertEquals("ENDED", call(HttpMethod.POST, "/v1/admin/announcements/$id/end", admin).body["state"].asText()) }
        }
        assertTrue(bell(teacher).none { it == everyone || it == teachers })
        assertEquals(everyone, get("/v1/admin/announcements?limit=100").body["items"].first { it["id"].asText() == everyone }["id"].asText())
        assertEquals(6, jdbc.queryForObject("SELECT COUNT(*) FROM admin_actions WHERE admin_id = ? AND detail = 'Hi'", Int::class.java, admin))
        assertEquals(404, call(HttpMethod.POST, "/v1/admin/announcements/nope/end", admin).status)
    }

    @Test
    fun `an announcement that cannot be shown is refused`() {
        assertEquals(400, announce("ALL", ""","link":"javascript:alert(1)"""").status)
        assertEquals(400, announce("ALL", ""","link":"library4gz.com"""").status)
        assertEquals(400, announce("ALL", ""","expiresAt":1""").status)
        val day = 86_400_000L
        val now = System.currentTimeMillis()
        assertEquals(400, announce("ALL", ""","expiresAt":${now + 91 * day}""").status)
        assertEquals(400, announce("ALL", ""","publishAt":${now + day},"expiresAt":${now + 92 * day}""").status)
        assertEquals(201, announce("ALL", ""","publishAt":${now + 5 * day},"expiresAt":${now + 94 * day}""").status)
        assertEquals(400, announce("STUDENTS").status)
        assertEquals(400, call(HttpMethod.POST, "/v1/admin/announcements", admin, """{"audience":"ALL","title":" ","body":"x"}""").status)
        assertEquals(400, call(HttpMethod.POST, "/v1/admin/announcements", admin, """{"audience":"ALL","title":"${"x".repeat(201)}","body":"x"}""").status)
    }

    @Test
    fun `the history names both people, newest first`() {
        val user = newUser()
        call(HttpMethod.PUT, "/v1/admin/users/$user/teacher", admin)
        call(HttpMethod.PUT, "/v1/admin/users/$user/block", admin)
        val first = get("/v1/admin/actions?limit=1").body
        assertEquals("USER_BLOCKED", first["items"][0]["action"].asText())
        assertEquals("Name $user", first["items"][0]["targetName"].asText())
        assertEquals("Name $admin", first["items"][0]["adminName"].asText())
        val second = get("/v1/admin/actions?limit=1&cursor=${first["nextCursor"].asText()}").body
        assertEquals("TEACHER_GRANTED", second["items"][0]["action"].asText())
    }
}
