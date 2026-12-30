package com.example.lib4gz.admin.model

import com.example.lib4gz.auth.model.entity.UserRole
import java.time.LocalDate

data class OverviewResponse(
    val users: UserCounts,
    val teachers: TeacherCounts,
    val courses: Long,
    val daily: List<DayCount>,
    /** The first day recorded as it happened; the days before it were rebuilt and miss people. Null: none yet. */
    val recordedFrom: LocalDate?
)

data class UserCounts(
    val total: Long,
    val active7: Long,
    val active30: Long,
    val new7: Long,
    val new30: Long,
    val blocked: Long
)

data class TeacherCounts(val total: Long, val active7: Long, val active30: Long, val withCourse: Long)

data class DayCount(val day: LocalDate, val active: Long, val joined: Long)

data class AdminUserResponse(
    val id: String,
    val name: String,
    val username: String,
    val email: String?,
    val avatarUrl: String?,
    val roles: List<UserRole>,
    val blocked: Boolean,
    val joinedAt: Long,
    val lastActiveDay: LocalDate?,
    val coursesJoined: Long,
    val coursesCreated: Long,
    val students: Long,
    val lastCourseAt: Long?
)

data class AdminUserDetailResponse(
    val user: AdminUserResponse,
    val emailVerified: Boolean,
    val googleConnected: Boolean,
    /** Of the last 30 days. */
    val activeDays: List<LocalDate>,
    val created: List<CreatedCourseResponse>,
    val joined: List<JoinedCourseResponse>
)

data class CreatedCourseResponse(
    val id: String,
    val title: String,
    val visibility: String,
    val students: Long,
    val lessons: Long,
    val createdAt: Long
)

data class JoinedCourseResponse(
    val id: String,
    val title: String,
    val role: String,
    val status: String,
    val requestedAt: Long,
    val lastVisitedAt: Long?
)

enum class PeopleFilter { ALL, ACTIVE_7, ACTIVE_30, INACTIVE_30, BLOCKED, NO_COURSE }

enum class AdminAction {
    TEACHER_GRANTED,
    TEACHER_REMOVED,
    USER_BLOCKED,
    USER_UNBLOCKED,
    ANNOUNCEMENT_CREATED,
    ANNOUNCEMENT_ENDED
}

data class AdminActionResponse(
    val id: String,
    val action: AdminAction,
    val adminId: String,
    val adminName: String,
    val targetUserId: String?,
    val targetName: String?,
    val detail: String?,
    val at: Long
)

enum class Audience { ALL, TEACHERS }

enum class AnnouncementState { SCHEDULED, LIVE, ENDED }

data class CreateAnnouncementRequest(
    val audience: Audience,
    val title: String,
    val body: String,
    val link: String? = null,
    /** Null: now. */
    val publishAt: Long? = null,
    /** Null: it leaves the bell after 90 days. */
    val expiresAt: Long? = null
)

data class AnnouncementResponse(
    val id: String,
    val audience: Audience,
    val title: String,
    val body: String,
    val link: String?,
    val publishAt: Long,
    val expiresAt: Long?,
    val state: AnnouncementState
)
