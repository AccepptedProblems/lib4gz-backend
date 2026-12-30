package com.example.lib4gz.admin.service

import com.example.lib4gz.admin.model.*
import com.example.lib4gz.admin.repo.ActionKey
import com.example.lib4gz.admin.repo.AdminActionRepo
import com.example.lib4gz.admin.repo.AdminOverviewRepo
import com.example.lib4gz.admin.repo.AdminPeopleRepo
import com.example.lib4gz.admin.repo.PersonKey
import com.example.lib4gz.auth.model.entity.UserRole
import com.example.lib4gz.auth.model.entity.UserStatus
import com.example.lib4gz.auth.repo.RefreshTokenRepo
import com.example.lib4gz.common.activity.ActivityService
import com.example.lib4gz.common.exception.BadRequestException
import com.example.lib4gz.common.exception.BusinessException
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.paging.Cursor
import com.example.lib4gz.common.paging.CursorPage
import com.example.lib4gz.common.paging.PageLimit
import com.example.lib4gz.common.paging.cursorPageOf
import com.example.lib4gz.common.utils.searchPattern
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers

/** Every address of the admin site is closed to other roles by `security.json`, not here. */
@Service
class AdminService(
    private val overviewRepo: AdminOverviewRepo,
    private val peopleRepo: AdminPeopleRepo,
    private val actionRepo: AdminActionRepo,
    private val refreshTokenRepo: RefreshTokenRepo,
    private val activity: ActivityService,
    private val jdbc: JdbcTemplate,
    private val transactionTemplate: TransactionTemplate
) {

    fun overview(): Mono<OverviewResponse> = blocking {
        val today = activity.today()
        val since7 = today.minusDays(6)
        val since30 = today.minusDays(29)
        val start30 = activity.startOf(since30)
        OverviewResponse(
            users = overviewRepo.userCounts(since7, since30, activity.startOf(since7), start30),
            teachers = overviewRepo.teacherCounts(since7, since30),
            courses = overviewRepo.courseCount(),
            daily = overviewRepo.daily(since30, today, start30, activity.zone.id),
            recordedFrom = overviewRepo.recordedFrom()
        )
    }

    fun people(role: String?, filter: String?, q: String?, limit: String?, cursor: String?): Mono<CursorPage<AdminUserResponse>> = blocking {
        val size = PageLimit.of(limit)
        val after = Cursor.decode(cursor, 2)?.let { PersonKey(Cursor.long(it[0]), it[1]) }
        val teachersOnly = when (role) {
            null, "" -> false
            UserRole.TEACHER.name -> true
            else -> throw BadRequestException("The role filter can only be TEACHER.")
        }
        val rows = peopleRepo.findPage(teachersOnly, filterOf(filter), searchPattern(q), after, activity.today(), size + 1)
        cursorPageOf(rows, size, { Cursor.encode(it.joinedAt, it.id) }, { it })
    }

    fun person(id: String): Mono<AdminUserDetailResponse> = blocking { detailOf(id) }

    fun setTeacher(adminId: String, id: String, teacher: Boolean): Mono<AdminUserDetailResponse> = change(id) {
        val changed = if (teacher) {
            jdbc.update(
                "INSERT INTO user_global_roles (user_id, role) SELECT ?, 'TEACHER' WHERE NOT EXISTS " +
                    "(SELECT 1 FROM user_global_roles WHERE user_id = ? AND role = 'TEACHER')",
                id, id
            )
        } else {
            jdbc.update("DELETE FROM user_global_roles WHERE user_id = ? AND role = 'TEACHER'", id)
        }
        if (changed > 0) {
            actionRepo.add(adminId, if (teacher) AdminAction.TEACHER_GRANTED else AdminAction.TEACHER_REMOVED, id)
        }
    }

    /** Blocking ends every sign-in at once. An admin, the caller included, cannot be blocked. */
    fun setBlocked(adminId: String, id: String, blocked: Boolean): Mono<AdminUserDetailResponse> = change(id) {
        if (blocked && UserRole.ADMIN in peopleRepo.findOne(id)!!.roles) {
            throw BusinessException("An admin account cannot be blocked.")
        }
        val banned = UserStatus.BANNED.name
        val changed = if (blocked) {
            jdbc.update("UPDATE users SET status = ? WHERE id = ? AND status <> ?", banned, id, banned)
        } else {
            jdbc.update("UPDATE users SET status = ? WHERE id = ? AND status = ?", UserStatus.ACTIVE.name, id, banned)
        }
        if (changed > 0) {
            if (blocked) refreshTokenRepo.deleteAllForUser(id)
            actionRepo.add(adminId, if (blocked) AdminAction.USER_BLOCKED else AdminAction.USER_UNBLOCKED, id)
        }
    }

    fun actions(limit: String?, cursor: String?): Mono<CursorPage<AdminActionResponse>> = blocking {
        val size = PageLimit.of(limit)
        val after = Cursor.decode(cursor, 2)?.let { ActionKey(Cursor.long(it[0]), it[1]) }
        cursorPageOf(actionRepo.findPage(after, size + 1), size, { Cursor.encode(it.at, it.id) }, { it })
    }

    /** Holds the person's row, so of two admins acting at once the second sees what the first did. */
    private fun change(id: String, act: () -> Unit): Mono<AdminUserDetailResponse> = blocking {
        transactionTemplate.execute {
            jdbc.queryForList("SELECT id FROM users WHERE id = ? AND deleted_at IS NULL FOR NO KEY UPDATE", String::class.java, id)
                .firstOrNull() ?: throw notFound()
            act()
        }
        detailOf(id)
    }

    private fun detailOf(id: String): AdminUserDetailResponse {
        val user = peopleRepo.findOne(id) ?: throw notFound()
        val flags = peopleRepo.flagsOf(id)
        return AdminUserDetailResponse(
            user = user,
            emailVerified = flags.emailVerified,
            googleConnected = flags.googleConnected,
            activeDays = peopleRepo.activeDays(id, activity.today().minusDays(29)),
            created = peopleRepo.createdCourses(id),
            joined = peopleRepo.joinedCourses(id)
        )
    }

    private fun filterOf(raw: String?): PeopleFilter =
        if (raw.isNullOrBlank()) PeopleFilter.ALL
        else PeopleFilter.entries.firstOrNull { it.name == raw } ?: throw BadRequestException("There is no such filter.")

    private fun notFound() = ResourceNotFoundException("There is no such user.")

    private fun <T : Any> blocking(work: () -> T): Mono<T> =
        Mono.fromCallable(work).subscribeOn(Schedulers.boundedElastic())
}
