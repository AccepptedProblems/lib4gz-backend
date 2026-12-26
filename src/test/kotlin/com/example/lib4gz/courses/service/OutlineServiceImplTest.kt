package com.example.lib4gz.courses.service

import com.example.lib4gz.auth.model.entity.User
import com.example.lib4gz.auth.service.MarkingTransactionManager
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.courses.model.entity.Course
import com.example.lib4gz.courses.model.entity.Lesson
import com.example.lib4gz.courses.model.entity.Module
import com.example.lib4gz.courses.model.payload.CreateOutlineRequest
import com.example.lib4gz.courses.model.payload.OutlineModuleDraft
import com.example.lib4gz.courses.model.payload.OutlineResponse
import com.example.lib4gz.courses.repo.CourseRepo
import com.example.lib4gz.courses.repo.LessonRepo
import com.example.lib4gz.courses.repo.LessonTitleView
import com.example.lib4gz.courses.repo.ModuleRepo
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import org.springframework.transaction.support.TransactionTemplate
import java.text.Normalizer

class OutlineServiceImplTest {

    private val courseRepo = mock(CourseRepo::class.java)
    private val moduleRepo = mock(ModuleRepo::class.java)
    private val lessonRepo = mock(LessonRepo::class.java)
    private val enrollmentService = mock(EnrollmentService::class.java)
    private val entityManager = mock(EntityManager::class.java)
    private val transactions = MarkingTransactionManager()
    private val service = OutlineServiceImpl(
        courseRepo, moduleRepo, lessonRepo, enrollmentService, TransactionTemplate(transactions), entityManager
    )

    private val teacher = User(id = "usr_t", email = "t@x.com", username = "teacher", name = "Teacher")
    private val course = Course(id = "crs_1", title = "English", createdBy = teacher)

    private val savedModules = mutableListOf<Module>()
    private val savedLessons = mutableListOf<Lesson>()

    @BeforeEach
    fun setUp() {
        `when`(courseRepo.lockById("crs_1")).thenReturn(course)
        `when`(enrollmentService.isTeacherInCourse("crs_1", "usr_t")).thenReturn(true)
        `when`(entityManager.persist(any())).thenAnswer {
            when (val entity = it.arguments[0]) {
                is Module -> savedModules += entity
                is Lesson -> savedLessons += entity
                else -> throw AssertionError("Unexpected entity: $entity")
            }
            null
        }
    }

    private fun module(id: String, title: String, orderIndex: Int) =
        Module(id = id, course = course, title = title, orderIndex = orderIndex)

    /** What the course holds, in the order the repo returns it. */
    private fun courseHas(vararg modules: Module, lessons: List<LessonTitleView> = emptyList()) {
        `when`(moduleRepo.findByCourse_IdOrderByOrderIndexAscCreatedAtAsc("crs_1")).thenReturn(modules.toList())
        `when`(lessonRepo.findTitlesByCourseId("crs_1")).thenReturn(lessons)
    }

    private fun draft(title: String, vararg lessons: String?) = OutlineModuleDraft(title, lessons.toList())

    private fun add(vararg modules: OutlineModuleDraft?, courseId: String = "crs_1", userId: String = "usr_t"): OutlineResponse =
        service.createOutline(courseId, userId, CreateOutlineRequest(modules.toList())).block()!!

    private fun refused(vararg modules: OutlineModuleDraft?): String {
        val message = assertThrows(BadRequestException::class.java) { add(*modules) }.message!!
        assertEquals(0, transactions.begun)
        verifyNoInteractions(courseRepo, entityManager)
        return message
    }

    @Test
    fun `an empty course gets the modules and lessons in the pasted order, a module without lessons included`() {
        courseHas()
        val response = add(draft("Present", "Simple", "Continuous"), draft("Past"))

        assertEquals(listOf("Present" to 0, "Past" to 1), savedModules.map { it.title to it.orderIndex })
        assertTrue(savedModules.all { it.course === course })
        assertEquals(listOf("Simple" to 0, "Continuous" to 1), savedLessons.map { it.title to it.orderIndex })
        assertTrue(savedLessons.all { it.module === savedModules[0] })
        assertEquals(OutlineResponse(2, 2, savedModules.map { it.id }), response)
    }

    @Test
    fun `order continues from the highest position there, gaps included`() {
        courseHas(module("mod_a", "A", 3), module("mod_b", "B", 7), lessons = listOf(
            LessonTitleView("mod_a", "a2", 9), LessonTitleView("mod_a", "a1", 4)
        ))
        add(draft("A", "a3", "a4"), draft("C"), draft("D"))
        assertEquals(listOf(10, 11), savedLessons.map { it.orderIndex })
        assertEquals(listOf(8, 9), savedModules.map { it.orderIndex })
    }

    @Test
    fun `a title the course has gains only the lessons it lacks, and changed ids come in course order`() {
        val tenses = module("mod_a", "Present  Tenses ", 0)
        val untouched = module("mod_b", "Articles", 1)
        val verbs = module("mod_c", "Verbs", 2)
        courseHas(tenses, untouched, verbs, lessons = listOf(
            LessonTitleView("mod_a", "Present simple", 0), LessonTitleView("mod_b", "A and an", 0)
        ))
        // Pasted out of course order: a new one first, then the last, then the first.
        val response = add(
            draft("Nouns"),
            draft("VERBS", "Be"),
            draft("present tenses", "PRESENT\nsimple", "Present perfect"),
            draft("articles", "a and AN")
        )

        assertEquals(listOf("Nouns"), savedModules.map { it.title })
        assertEquals(listOf("Be" to verbs, "Present perfect" to tenses), savedLessons.map { it.title to it.module })
        assertEquals(OutlineResponse(1, 2, listOf("mod_a", "mod_c", savedModules.single().id)), response)
        // The titles there are left as the teacher wrote them.
        assertEquals("Present  Tenses ", tenses.title)
    }

    @Test
    fun `all repeats adds nothing`() {
        courseHas(module("mod_a", "A", 0), lessons = listOf(LessonTitleView("mod_a", "one", 0)))
        assertEquals(OutlineResponse(0, 0, emptyList()), add(draft("a", "ONE"), draft("A")))
        verifyNoInteractions(entityManager)
    }

    @Test
    fun `of two modules with one title the first in the list gets the lessons, whatever the second holds`() {
        courseHas(module("mod_a", "Review", 0), module("mod_b", "review", 1), lessons = listOf(LessonTitleView("mod_b", "Quiz", 0)))
        assertEquals(OutlineResponse(0, 1, listOf("mod_a")), add(draft("Review", "Quiz")))
        assertEquals("mod_a", savedLessons.single().module.id)
    }

    @Test
    fun `a title repeated in the paste is one module, and a repeated lesson is skipped`() {
        courseHas()
        val response = add(draft("Past", "Simple", "simple "), draft("Other", "Simple"), draft("PAST", " SIMPLE", "Perfect"))

        assertEquals(listOf("Past", "Other"), savedModules.map { it.title })
        assertEquals(
            listOf(Triple("Past", "Simple", 0), Triple("Other", "Simple", 0), Triple("Past", "Perfect", 1)),
            savedLessons.map { Triple(it.module.title, it.title, it.orderIndex) }
        )
        assertEquals(OutlineResponse(2, 3, savedModules.map { it.id }), response)
    }

    @Test
    fun `Vietnamese matches in both Unicode forms, and accents count`() {
        val title = "Thì hiện tại đơn"
        val nfd = Normalizer.normalize(title, Normalizer.Form.NFD)
        assertTrue(nfd != title)
        courseHas(module("mod_a", nfd, 0), lessons = listOf(LessonTitleView("mod_a", "Luyện tập", 0)))

        val response = add(
            draft(title.uppercase(), Normalizer.normalize("luyện TẬP", Normalizer.Form.NFD), "Luyen tap"),
            draft("Thi hien tai don")
        )
        assertEquals(listOf("Luyen tap"), savedLessons.map { it.title })
        assertEquals("mod_a", savedLessons.single().module.id)
        assertEquals(listOf("Thi hien tai don"), savedModules.map { it.title })
        assertEquals(1, response.addedModules)
    }

    @Test
    fun `titles are saved trimmed, with every run of white space as one space`() {
        courseHas()
        add(draft("\u00A0 Past \r\n\t\u00A0tenses\u202F", "\uFEFFUsed\u2003to\u3000do\u2028"))
        assertEquals("Past tenses", savedModules.single().title)
        assertEquals("Used to do", savedLessons.single().title)
    }

    @Test
    fun `every space JavaScript knows counts as a space, in a title already stored too`() {
        val spaces = "\t\n\u000B\u000C\r \u00A0\u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009\u200A" +
            "\u2028\u2029\u202F\u205F\u3000\uFEFF"
        for (space in spaces) {
            val code = "U+%04X".format(space.code)
            assertEquals("a b", OutlineTitle.clean("$space${space}a$space${space}b$space"), code)
            assertEquals(OutlineTitle.key("A B"), OutlineTitle.key("a${space}b$space"), code)
            assertEquals("", OutlineTitle.clean("$space"), code)
        }
        // Not white space in JavaScript, so not here: a zero-width space and a next-line control.
        for (other in "\u200B\u0085") assertEquals("a${other}b", OutlineTitle.clean("a${other}b"))

        courseHas(module("mod_a", "\u00A0Past\u202Ftenses", 0), lessons = listOf(LessonTitleView("mod_a", "Used\u00A0to", 0)))
        assertEquals(OutlineResponse(0, 0, emptyList()), add(draft("Past tenses", "Used to")))
    }

    @Test
    fun `an empty outline is refused before any transaction`() {
        assertEquals("There is nothing to add. Write at least one module.", refused())
    }

    @Test
    fun `a blank or missing title is refused, with where it is`() {
        assertEquals("Module 2 has no title.", refused(draft("A"), draft(" \n ")))
        assertEquals("Module 1 has no title.", refused(draft("\u00A0\u202F")))
        assertEquals("Module 1 has no title.", refused(null))
        assertEquals("Lesson 2 of module 1 has no title.", refused(draft("A", "x", "\u00A0")))
        assertEquals("Lesson 1 of module 2 has no title.", refused(draft("A"), draft("B", null)))
    }

    @Test
    fun `a title over 500 characters is refused, and 500 inside spaces is not`() {
        val long = "x".repeat(501)
        assertEquals("The title of module 1 is longer than 500 characters. Shorten it.", refused(draft(long)))
        assertEquals("The title of lesson 1 of module 1 is longer than 500 characters. Shorten it.", refused(draft("A", long)))

        courseHas()
        val longest = "y".repeat(500)
        add(draft("  $longest  ", " $longest\n"))
        assertEquals(longest, savedModules.single().title)
        assertEquals(longest, savedLessons.single().title)
    }

    @Test
    fun `101 modules or 501 lessons in all are refused, and 100 with 500 are added`() {
        assertEquals(
            "You can add at most 100 modules at once; this has 101. Add them in smaller parts.",
            refused(*Array(101) { draft("M$it") })
        )
        val lessons = Array<String?>(250) { "L$it" }
        assertEquals(
            "You can add at most 500 lessons at once; this has 501. Add them in smaller parts.",
            refused(draft("A", *lessons), draft("B", *lessons), draft("C", "one more"))
        )

        courseHas()
        val five = Array<String?>(5) { "L$it" }
        val response = add(*Array(100) { draft("M$it", *five) })
        assertEquals(100 to 500, response.addedModules to response.addedLessons)
        // Read once each, however many titles there are.
        verify(moduleRepo, times(1)).findByCourse_IdOrderByOrderIndexAscCreatedAtAsc("crs_1")
        verify(lessonRepo, times(1)).findTitlesByCourseId("crs_1")
    }

    @Test
    fun `an unknown course is not found`() {
        val error = assertThrows(ResourceNotFoundException::class.java) { add(draft("A"), courseId = "crs_x") }
        assertEquals("Course not found with id: crs_x", error.message)
        verifyNoInteractions(entityManager)
    }

    @Test
    fun `a student is refused and nothing is added`() {
        assertThrows(UnauthorizedException::class.java) { add(draft("A"), userId = "usr_s") }
        verifyNoInteractions(entityManager, moduleRepo, lessonRepo)
    }

    @Test
    fun `the course is locked before anything is read, in one transaction`() {
        courseHas()
        add(draft("A", "one"))
        val order = inOrder(courseRepo, enrollmentService, lessonRepo, moduleRepo)
        order.verify(courseRepo).lockById("crs_1")
        order.verify(enrollmentService).isTeacherInCourse("crs_1", "usr_t")
        order.verify(lessonRepo).findTitlesByCourseId("crs_1")
        order.verify(moduleRepo).findByCourse_IdOrderByOrderIndexAscCreatedAtAsc("crs_1")
        assertEquals(1, transactions.begun)
    }
}
