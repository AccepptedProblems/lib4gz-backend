package com.example.lib4gz.auth.service

import com.example.lib4gz.auth.model.payload.Token
import com.example.lib4gz.common.notification.NotifierService
import org.mockito.ArgumentMatchers
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionStatus
import org.springframework.transaction.support.AbstractPlatformTransactionManager
import org.springframework.transaction.support.DefaultTransactionStatus
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate

/** Base64 HMAC key long enough for HS256; same shape as the application.yaml default. */
const val TEST_JWT_SECRET = "404E635266556A586E3272357F4428472B4B6250645367566B5970"

/** Kotlin-safe `any()`: Mockito's returns null, which a non-null parameter rejects. */
@Suppress("UNCHECKED_CAST")
fun <T> anyValue(): T {
    ArgumentMatchers.any<T>()
    return null as T
}

/** A RefreshTokenService whose `issue` returns `refresh-<userId>` without storing anything. */
fun fakeRefreshTokenService(): RefreshTokenService {
    val service = mock(RefreshTokenService::class.java)
    `when`(service.issue(ArgumentMatchers.anyString())).thenAnswer { Token("refresh-${it.arguments[0]}", Long.MAX_VALUE) }
    return service
}

/** A TransactionTemplate whose `execute` simply runs the callback, so services run without a database. */
fun passThroughTransactionTemplate(): TransactionTemplate {
    val tx = mock(TransactionTemplate::class.java)
    `when`(tx.execute(ArgumentMatchers.any<TransactionCallback<Any>>())).thenAnswer {
        (it.arguments[0] as TransactionCallback<*>).doInTransaction(mock(TransactionStatus::class.java))
    }
    return tx
}

/** No database, but Spring's own bookkeeping: inside it `isActualTransactionActive` is true. */
class MarkingTransactionManager : AbstractPlatformTransactionManager() {
    var begun = 0
    override fun doGetTransaction(): Any = Any()
    override fun doBegin(transaction: Any, definition: TransactionDefinition) {
        begun++
    }
    override fun doCommit(status: DefaultTransactionStatus) {}
    override fun doRollback(status: DefaultTransactionStatus) {}
}

/** A NotifierService mock that records, for each call, whether a transaction was open when it was made. */
class RecordingNotifier {
    val calledInTransaction = mutableListOf<Boolean>()
    val mock: NotifierService = mock(NotifierService::class.java) {
        calledInTransaction += TransactionSynchronizationManager.isActualTransactionActive()
        null
    }
}
