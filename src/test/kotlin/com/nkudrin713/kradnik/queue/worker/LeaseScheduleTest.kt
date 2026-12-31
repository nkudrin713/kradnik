package com.nkudrin713.kradnik.queue.worker

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class LeaseScheduleTest {
    private val clock = TestTimeSource()
    private val schedule = LeaseSchedule(clock)
    private val checks = mutableListOf<Int>()
    private val renewals = mutableListOf<Int>()

    private fun tick(second: Int, listening: Boolean) {
        clock += 1.seconds
        schedule.tick(listening) { renew ->
            checks += second
            if (renew) renewals += second
        }
    }

    @Test
    fun checksEveryFiveSecondsAndRenewsInTheSameCall() {
        for (second in 1..60) tick(second, listening = true)
        assertEquals((5..60 step 5).toList(), checks)
        assertEquals(listOf(15, 30, 45, 60), renewals)
    }

    @Test
    fun disconnectChecksEveryTickAndReconnectDoesNotPostponeRenewal() {
        for (second in 1..20) tick(second, listening = second !in 12..14)
        assertEquals(listOf(5, 10, 12, 13, 14, 15, 20), checks)
        assertEquals(listOf(15), renewals)
    }

    @Test
    fun failedRenewalRetriesOnTheNextTick() {
        clock += 15.seconds
        assertFailsWith<IllegalStateException> {
            schedule.tick(listening = true) { error("database unavailable") }
        }
        tick(16, listening = true)
        assertEquals(listOf(16), renewals)
    }
}
