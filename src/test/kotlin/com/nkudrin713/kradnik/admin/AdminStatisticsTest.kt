package com.nkudrin713.kradnik.admin

import com.nkudrin713.kradnik.observability.RuntimeError
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AdminStatisticsTest {
    @Test
    fun localAndRemoteCountsRespectEachWindowBoundary() {
        val clock = AdminTestClock()
        val store = mockk<AdminStatisticsStore>()
        val statistics = AdminStatistics(true, clock, store)
        val ages = listOf(1440L, 1439L, 60L, 59L, 15L, 14L, 0L)
        var previous = ages.first()
        for (age in ages) {
            clock.advance((previous - age) * 60)
            statistics.error(RuntimeError.WORKER)
            previous = age
        }
        val minute = clock.instant().epochSecond / 60
        every { store.errorsExcept(any()) } returns (ages + -1L).map { ErrorMinute(minute - it, RuntimeError.METADATA, 3) }
        statistics.restore()
        val windows = statistics.snapshot()
        assertEquals(listOf(15, 60, 1440), windows.map { it.minutes })
        assertEquals(listOf(2L, 4L, 6L), windows.map { it.counts["WORKER"] })
        assertEquals(listOf(6L, 12L, 18L), windows.map { it.counts["METADATA"] })
    }

    @Test
    fun failedRestoreAndAmbiguousSaveRetryDoNotLoseOrDoubleCountCurrentProcessErrors() {
        val clock = AdminTestClock()
        val store = mockk<AdminStatisticsStore>()
        every { store.errorsExcept(any()) } throws IllegalStateException("database unavailable")
        val statistics = AdminStatistics(true, clock, store)
        statistics.restore()
        statistics.error(RuntimeError.METADATA)
        every { store.saveErrors(any(), any()) } throws IllegalStateException("response lost")
        statistics.flush()
        assertFalse(statistics.health().available)
        val minute = clock.instant().epochSecond / 60
        every { store.errorsExcept(any()) } returns listOf(ErrorMinute(minute, RuntimeError.METADATA, 4))
        every { store.saveErrors(any(), any()) } answers {
            // A concurrent error during I/O must remain pending for the next flush.
            statistics.error(RuntimeError.METADATA)
        }
        statistics.flush()
        assertEquals(6L, statistics.snapshot().first().counts["METADATA"])
        assertTrue(statistics.health().restored)
        assertTrue(statistics.health().available)
        every { store.saveErrors(any(), any()) } returns Unit
        statistics.flush()
        verify { store.saveErrors(any(), listOf(ErrorMinute(minute, RuntimeError.METADATA, 2))) }
        statistics.flush()
        assertEquals(6L, statistics.snapshot().first().counts["METADATA"])
    }

    @Test
    fun shutdownFlushesPendingCountersAndOldMinutesExpire() {
        val clock = AdminTestClock()
        val store = mockk<AdminStatisticsStore>(relaxed = true)
        every { store.errorsExcept(any()) } returns emptyList()
        val statistics = AdminStatistics(true, clock, store)
        statistics.error(RuntimeError.WORKER)
        statistics.stop()
        verify { store.saveErrors(any(), match { it.single().count == 1L }) }
        clock.advance(86400)
        assertEquals(0L, statistics.snapshot().last().counts["WORKER"])
    }
}
