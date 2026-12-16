package com.nkudrin713.kradnik.download.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.TransientDataAccessException
import org.springframework.dao.TransientDataAccessResourceException
import java.sql.SQLException
import java.sql.SQLTransientConnectionException
import kotlin.time.Duration.Companion.seconds

private const val MAX_ATTEMPTS = 3
private val logger = LoggerFactory.getLogger("JobDatabaseRetry")

internal suspend fun <T> retryJobDatabaseOperation(operation: () -> T): T {
    var attempt = 1
    while (true) {
        currentCoroutineContext().ensureActive()
        try {
            return operation()
        } catch (error: Exception) {
            if (attempt == MAX_ATTEMPTS || !error.isRetryableDatabaseFailure(includeTransient = true)) throw error
            logger.warn("Retrying job database operation after attempt {}/{}", attempt, MAX_ATTEMPTS, error)
            attempt++
            delay(1.seconds)
        }
    }
}

internal fun Exception.isConnectionFailure(): Boolean = isRetryableDatabaseFailure(includeTransient = false)

private fun Exception.isRetryableDatabaseFailure(includeTransient: Boolean): Boolean {
    if (this is CancellationException || this is InterruptedException) return false
    return generateSequence<Throwable>(this) { it.cause }.any {
        (includeTransient && it is TransientDataAccessException) ||
            it is DataAccessResourceFailureException || it is TransientDataAccessResourceException ||
            it is SQLTransientConnectionException || (it is SQLException && it.sqlState?.startsWith("08") == true)
    }
}
