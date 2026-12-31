package com.nkudrin713.kradnik.queue.worker

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class DatabaseActivityTest {
    private val clock = TestTimeSource()
    private val activity = DatabaseActivity(clock)
    private var probes = 0

    @Test
    fun successfulQueriesAndProbesRestartTheTenSecondWindow() {
        activity.ensureReady { probes++ }
        assertEquals(1, probes)
        clock += 9.seconds
        activity.ensureReady { probes++ }
        assertEquals(1, probes)
        assertEquals(0, activity.record { 0 })
        clock += 9.seconds
        activity.ensureReady { probes++ }
        assertEquals(1, probes)
        clock += 1.seconds
        activity.ensureReady { probes++ }
        assertEquals(2, probes)
    }

    @Test
    fun failureInvalidatesRecentSuccessAndFailedProbesAreRetried() {
        activity.record { Unit }
        assertFailsWith<IllegalStateException> { activity.record<Unit> { error("query failed") } }
        assertFailsWith<IllegalStateException> { activity.ensureReady { error("probe failed") } }
        activity.ensureReady { probes++ }
        assertEquals(1, probes)
    }
}
