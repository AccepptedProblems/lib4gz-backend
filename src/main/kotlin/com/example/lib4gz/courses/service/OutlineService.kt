package com.example.lib4gz.courses.service

import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.UnauthorizedException
import com.example.lib4gz.courses.model.entity.Lesson
import com.example.lib4gz.courses.model.entity.Module
import com.example.lib4gz.courses.model.payload.CreateOutlineRequest
import com.example.lib4gz.courses.model.payload.OutlineResponse
import com.example.lib4gz.courses.repo.CourseRepo
import com.example.lib4gz.courses.repo.LessonRepo
import com.example.lib4gz.courses.repo.LessonTitleView
import com.example.lib4gz.courses.repo.ModuleRepo
import jakarta.persistence.EntityManager
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.text.Normalizer
import java.util.Locale

interface OutlineService {

    /**
     * Adds the modules and lessons of [request] to the end of the course, all or none. A module whose
     * title the course already has gains the lessons it lacks; a lesson its module already has is skipped.
     */
    fun createOutline(courseId: String, userId: String, request: CreateOutlineRequest): Mono<OutlineResponse>
}

/**
 * Nothing here is `@Transactional`: the one transaction takes the course's row first, so two outlines for
 * one course run one after another and the second reads what the first one left.
 */
@Service
class OutlineServiceImpl(
    private val courseRepo: CourseRepo,
    private val moduleRepo: ModuleRepo,
    private val lessonRepo: LessonRepo,
    private val enrollmentService: EnrollmentService,
    private val transactionTemplate: TransactionTemplate,
    private val entityManager: EntityManager
) : OutlineService {

    override fun createOutline(courseId: String, userId: String, request: CreateOutlineRequest): Mono<OutlineResponse> {
        return Mono.fromCallable {
            val outline = checkOutline(request)
            transactionTemplate.execute { addToCourse(courseId, userId, outline) }!!
        }.subscribeOn(Schedulers.boundedElastic())
    }

    private fun addToCourse(courseId: String, userId: String, outline: List<CheckedModule>): OutlineResponse {
        val course = courseRepo.lockById(courseId)
            ?: throw ResourceNotFoundException("Course not found with id: $courseId")

        if (!enrollmentService.isTeacherInCourse(courseId, userId)) {
            throw UnauthorizedException("Only teachers can create modules")
        }

        val lessonsByModule = lessonRepo.findTitlesByCourseId(courseId).groupBy { it.moduleId }
        val slots = moduleRepo.findByCourse_IdOrderByOrderIndexAscCreatedAtAsc(courseId)
            .mapTo(mutableListOf()) { ModuleSlot(it, lessonsByModule[it.id].orEmpty()) }
        var nextModuleIndex = (slots.maxOfOrNull { it.module.orderIndex } ?: -1) + 1

        // The first of two modules with one title gets the lessons.
        val slotByTitle = mutableMapOf<String, ModuleSlot>()
        slots.forEach { slotByTitle.putIfAbsent(OutlineTitle.key(it.module.title), it) }

        // persist, not save: with an id already set, save would first read each row back.
        var addedModules = 0
        var addedLessons = 0
        for (draft in outline) {
            val slot = slotByTitle.getOrPut(OutlineTitle.key(draft.title)) {
                val module = Module(course = course, title = draft.title, orderIndex = nextModuleIndex++)
                entityManager.persist(module)
                addedModules++
                ModuleSlot(module, emptyList(), changed = true).also { slots += it }
            }
            for (title in draft.lessons) {
                if (!slot.lessonTitles.add(OutlineTitle.key(title))) continue
                entityManager.persist(Lesson(module = slot.module, title = title, orderIndex = slot.nextLessonIndex++))
                addedLessons++
                slot.changed = true
            }
        }
        return OutlineResponse(addedModules, addedLessons, slots.filter { it.changed }.map { it.module.id })
    }

    /** A module of the course while an outline is added: the lesson titles it holds and where the next lesson goes. */
    private class ModuleSlot(val module: Module, lessons: List<LessonTitleView>, var changed: Boolean = false) {
        val lessonTitles: MutableSet<String> = lessons.mapTo(mutableSetOf()) { OutlineTitle.key(it.title) }
        var nextLessonIndex: Int = (lessons.maxOfOrNull { it.orderIndex } ?: -1) + 1
    }
}

// The limits of one paste. The Fast Create panel of the web app copies them.
internal const val MAX_OUTLINE_MODULES = 100
internal const val MAX_OUTLINE_LESSONS = 500
internal const val MAX_OUTLINE_TITLE_LENGTH = 500

/** A module that passed every rule, its titles cleaned. */
internal data class CheckedModule(val title: String, val lessons: List<String>)

internal fun checkOutline(request: CreateOutlineRequest): List<CheckedModule> {
    val modules = request.modules
    if (modules.isEmpty()) {
        throw BadRequestException("There is nothing to add. Write at least one module.")
    }
    if (modules.size > MAX_OUTLINE_MODULES) {
        throw BadRequestException("You can add at most $MAX_OUTLINE_MODULES modules at once; this has ${modules.size}. Add them in smaller parts.")
    }
    val lessonCount = modules.sumOf { it?.lessons?.size ?: 0 }
    if (lessonCount > MAX_OUTLINE_LESSONS) {
        throw BadRequestException("You can add at most $MAX_OUTLINE_LESSONS lessons at once; this has $lessonCount. Add them in smaller parts.")
    }
    return modules.mapIndexed { m, module ->
        CheckedModule(
            title = checkTitle("Module ${m + 1}", module?.title),
            lessons = module?.lessons.orEmpty().mapIndexed { l, title -> checkTitle("Lesson ${l + 1} of module ${m + 1}", title) }
        )
    }
}

private fun checkTitle(label: String, raw: String?): String {
    val title = OutlineTitle.clean(raw.orEmpty())
    if (title.isEmpty()) {
        throw BadRequestException("$label has no title.")
    }
    if (title.length > MAX_OUTLINE_TITLE_LENGTH) {
        throw BadRequestException("The title of ${label.replaceFirstChar { it.lowercase() }} is longer than $MAX_OUTLINE_TITLE_LENGTH characters. Shorten it.")
    }
    return title
}

/** How a title is saved, and when two titles are the same. The preview in the web app follows the same rules. */
internal object OutlineTitle {

    /** Exactly what `\s` matches in JavaScript; Java's own leaves out the non-breaking spaces and other Unicode ones. */
    private val SPACES = Regex("[\\s\\p{Z}\\uFEFF]+")

    fun clean(raw: String): String = raw.replace(SPACES, " ").trim(' ')

    /** Capitals, extra spaces and the Unicode form do not count; accents do. */
    fun key(title: String): String =
        clean(Normalizer.normalize(title, Normalizer.Form.NFC)).lowercase(Locale.ROOT)
}
