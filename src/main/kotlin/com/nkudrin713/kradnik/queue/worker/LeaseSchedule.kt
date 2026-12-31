package com.nkudrin713.kradnik.queue.worker

import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Called once per second on a single scheduled task, independent of the local watchdog. */
internal class LeaseSchedule(private val clock: TimeSource = TimeSource.Monotonic) {
    private var lastRenewal = clock.markNow()
    private var lastCheck = lastRenewal

    fun tick(listening: Boolean, validate: (renew: Boolean) -> Unit) {
        val renew = lastRenewal.elapsedNow() >= 15.seconds
        if (!renew && listening && lastCheck.elapsedNow() < 5.seconds) return

        // Renewal also validates ownership. Advance deadlines only after a successful call.
        val start = clock.markNow()
        validate(renew)
        lastCheck = start
        if (renew) lastRenewal = start
    }
}
