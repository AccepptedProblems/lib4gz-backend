package com.example.lib4gz.admin.service

import com.example.lib4gz.admin.model.AdminAction
import com.example.lib4gz.admin.model.AnnouncementResponse
import com.example.lib4gz.admin.model.CreateAnnouncementRequest
import com.example.lib4gz.admin.repo.AdminActionRepo
import com.example.lib4gz.admin.repo.AnnouncementKey
import com.example.lib4gz.admin.repo.AnnouncementRepo
import com.example.lib4gz.admin.repo.NewAnnouncement
import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.exception.ValidationException
import com.example.lib4gz.common.notification.inbox.ANNOUNCEMENT_LIFE_MS
import com.example.lib4gz.common.paging.Cursor
import com.example.lib4gz.common.paging.CursorPage
import com.example.lib4gz.common.paging.PageLimit
import com.example.lib4gz.common.paging.cursorPageOf
import com.example.lib4gz.common.utils.IdGenerator
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.net.URI

@Service
class AnnouncementService(
    private val announcementRepo: AnnouncementRepo,
    private val actionRepo: AdminActionRepo,
    private val transactionTemplate: TransactionTemplate
) {

    fun page(limit: String?, cursor: String?): Mono<CursorPage<AnnouncementResponse>> = blocking {
        val size = PageLimit.of(limit)
        val after = Cursor.decode(cursor, 2)?.let { AnnouncementKey(Cursor.long(it[0]), it[1]) }
        val rows = announcementRepo.findPage(after, System.currentTimeMillis(), size + 1)
        cursorPageOf(rows, size, { Cursor.encode(it.publishAt, it.id) }, { it })
    }

    fun create(adminId: String, request: CreateAnnouncementRequest): Mono<AnnouncementResponse> = blocking {
        val now = System.currentTimeMillis()
        val new = NewAnnouncement(
            id = IdGenerator.generate("anc"),
            audience = request.audience,
            title = textOf(request.title, "title", MAX_TITLE),
            body = textOf(request.body, "message", MAX_BODY),
            link = linkOf(request.link),
            publishAt = maxOf(request.publishAt ?: now, now),
            expiresAt = request.expiresAt
        )
        if (new.expiresAt != null && new.expiresAt <= new.publishAt) {
            throw ValidationException("The end must be later than the start.")
        }
        if (new.expiresAt != null && new.expiresAt > new.publishAt + ANNOUNCEMENT_LIFE_MS) {
            throw ValidationException("An announcement can show for at most 90 days.")
        }
        transactionTemplate.execute {
            announcementRepo.insert(new)
            actionRepo.add(adminId, AdminAction.ANNOUNCEMENT_CREATED, detail = new.title)
        }
        announcementRepo.findOne(new.id, System.currentTimeMillis())!!
    }

    fun end(adminId: String, id: String): Mono<AnnouncementResponse> = blocking {
        val now = System.currentTimeMillis()
        transactionTemplate.execute {
            val found = announcementRepo.findOne(id, now) ?: throw ResourceNotFoundException("There is no such announcement.")
            if (announcementRepo.end(id, now)) actionRepo.add(adminId, AdminAction.ANNOUNCEMENT_ENDED, detail = found.title)
        }
        announcementRepo.findOne(id, now)!!
    }

    private fun textOf(raw: String, name: String, max: Int): String {
        val text = raw.replace("\u0000", "").trim()
        if (text.isEmpty()) throw ValidationException("The $name must not be empty.")
        if (text.length > max) throw ValidationException("The $name can be at most $max characters.")
        return text
    }

    /** Only web addresses: the app opens it as it is, so a `javascript:` one would run there. */
    private fun linkOf(raw: String?): String? {
        val link = raw?.trim().orEmpty().ifEmpty { return null }
        val uri = runCatching { URI(link) }.getOrNull()
        if (link.length > MAX_LINK || uri?.scheme?.lowercase() !in setOf("https", "http") || uri?.host.isNullOrBlank()) {
            throw ValidationException("The link must be a full web address, starting with https://.")
        }
        return link
    }

    private fun <T : Any> blocking(work: () -> T): Mono<T> =
        Mono.fromCallable(work).subscribeOn(Schedulers.boundedElastic())

    companion object {
        const val MAX_TITLE = 200
        const val MAX_BODY = 2000
        const val MAX_LINK = 2000
    }
}
