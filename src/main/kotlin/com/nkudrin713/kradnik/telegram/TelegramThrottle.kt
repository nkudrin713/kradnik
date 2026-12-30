package com.nkudrin713.kradnik.telegram

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

/** Only explicit flood responses are safe to retry. Share the latest deadline across all senders. */
@Component
class TelegramThrottle(private val jdbc: JdbcTemplate) {
    fun pause(seconds: Int) {
        jdbc.update("UPDATE telegram_throttle SET resume_at = greatest(resume_at, clock_timestamp() + ? * interval '1 second')", seconds.coerceAtLeast(1))
    }

    private fun remaining() = jdbc.queryForObject(
        "SELECT greatest(0, ceil(extract(epoch FROM resume_at - clock_timestamp()) * 1000))::bigint FROM telegram_throttle",
        Long::class.java,
    ) ?: 0L

    fun await() {
        while (true) Thread.sleep(remaining().takeIf { it > 0 } ?: return)
    }

    suspend fun awaitAsync() {
        while (true) delay(withContext(Dispatchers.IO) { remaining() }.takeIf { it > 0 } ?: return)
    }
}
