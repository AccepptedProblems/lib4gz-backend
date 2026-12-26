package com.example.lib4gz.courses.model.payload

// Requests

/**
 * `POST /v1/courses/{courseId}/outline`: modules and their lessons, titles only, in the order to add them.
 * A missing list is an empty one, and a null item is let through to the service, which refuses it with its number.
 */
data class CreateOutlineRequest(
    val modules: List<OutlineModuleDraft?> = emptyList()
)

data class OutlineModuleDraft(
    val title: String,
    val lessons: List<String?> = emptyList()
)

// Responses
data class OutlineResponse(
    val addedModules: Int,
    val addedLessons: Int,
    // New modules and those that gained a lesson, in course order
    val changedModuleIds: List<String>
)
