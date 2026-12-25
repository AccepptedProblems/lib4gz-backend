package com.example.lib4gz.common.notification.inbox

import com.example.lib4gz.common.exception.ResourceNotFoundException
import com.example.lib4gz.common.paging.Cursor
import com.example.lib4gz.common.paging.CursorPage
import com.example.lib4gz.common.paging.PageLimit
import com.example.lib4gz.common.paging.cursorPageOf
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers

/** What a person reads and marks in their own bell. `callerId` is always the signed-in person. */
@Service
class InboxService(
    private val inboxRepo: InboxRepo,
    private val transactionTemplate: TransactionTemplate
) {

    /** [limit] and [cursor] are the raw query text. */
    fun page(callerId: String, limit: String?, cursor: String?): Mono<CursorPage<InboxItemResponse>> = blocking {
        val size = PageLimit.of(limit)
        val after = Cursor.decode(cursor, 2)?.let { InboxKey(Cursor.long(it[0]), it[1]) }
        val rows = inboxRepo.findPage(callerId, after, System.currentTimeMillis(), size + 1)
        cursorPageOf(rows, size, { Cursor.encode(it.at, it.id) }) { it }
    }

    fun unseenCount(callerId: String): Mono<UnseenCountResponse> = blocking {
        UnseenCountResponse(inboxRepo.countUnseen(callerId, System.currentTimeMillis()))
    }

    fun markSeen(callerId: String): Mono<Void> = blocking {
        transactionTemplate.execute { inboxRepo.markSeen(callerId, System.currentTimeMillis()) }
    }.then()

    fun markRead(callerId: String, id: String): Mono<Void> = blocking {
        transactionTemplate.execute {
            if (!inboxRepo.markRead(callerId, id, System.currentTimeMillis())) {
                throw ResourceNotFoundException("This notification is no longer here.")
            }
        }
    }.then()

    fun markAllRead(callerId: String): Mono<Void> = blocking {
        transactionTemplate.execute { inboxRepo.markAllRead(callerId, System.currentTimeMillis()) }
    }.then()

    private fun <T> blocking(work: () -> T): Mono<T> =
        Mono.fromCallable { work() }.subscribeOn(Schedulers.boundedElastic())
}
