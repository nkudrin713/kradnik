package com.nkudrin713.kradnik.queue.worker

import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Only operations on the main pool count. LISTEN and polling use separate sessions. */
internal class DatabaseActivity(private val clock: TimeSource = TimeSource.Monotonic) {
    @Volatile
    private var lastSuccess: TimeMark? = null

    fun <T> record(query: () -> T): T = try {
        query().also { lastSuccess = clock.markNow() }
    } catch (error: Exception) {
        lastSuccess = null
        throw error
    }

    fun ensureReady(probe: () -> Unit) {
        val success = lastSuccess
        if (success == null || success.elapsedNow() >= 10.seconds) record(probe)
    }
}
