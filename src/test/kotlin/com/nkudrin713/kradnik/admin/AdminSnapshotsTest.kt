package com.nkudrin713.kradnik.admin

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AdminSnapshotsTest {
    @Test
    fun queueAndClusterReadsFollowDashboardActivityWithoutResamplingCachedData() {
        val clock = AdminTestClock()
        val queries = mockk<AdminQueries>(relaxed = true)
        val cluster = mockk<ClusterSnapshots>()
        val remote = WorkerView("remote", "download", "IDLE")
        every { cluster.merge(any()) } answers {
            val local = firstArg<DashboardSnapshot>()
            local.copy(runtime = local.runtime.copy(workers = local.runtime.workers + remote))
        }
        val snapshots = AdminSnapshots(queries, AdminRuntime(true, clock), clock, cluster = cluster)
        fun tick(seconds: Long) {
            clock.advance(seconds)
            snapshots.collect()
        }

        snapshots.collect()
        tick(8)
        verify(exactly = 1) { queries.queues() }
        tick(2)
        val sample = clock.instant()
        tick(2)
        val cached = snapshots.snapshot()
        assertEquals(sample, cached.queuesUpdatedAt)
        assertEquals(sample, cached.history.single().at)
        assertTrue(remote in cached.runtime.workers)
        verify(exactly = 2) { cluster.merge(any()) }
        verify(exactly = 2) { queries.queues() }

        tick(2)
        tick(12)
        tick(2)
        verify(exactly = 4) { queries.queues() }
        tick(8)
        verify(exactly = 5) { queries.queues() }
        verify(exactly = 5) { cluster.merge(any()) }
        verify(exactly = 3) { queries.outcomes() }
    }

    @Test
    fun idleAggregatesRefreshEveryMinuteWhilePersistenceKeepsItsOwnSchedule() {
        val clock = AdminTestClock()
        val queries = mockk<AdminQueries>(relaxed = true)
        val store = mockk<AdminStatisticsStore>(relaxed = true)
        val statistics = mockk<AdminStatistics>(relaxed = true)
        val cluster = mockk<ClusterSnapshots>()
        every { cluster.merge(any()) } answers { firstArg() }
        val snapshots = AdminSnapshots(queries, AdminRuntime(true, clock), clock, statistics, store, cluster = cluster)
        fun advance(seconds: Long) {
            clock.advance(seconds)
            snapshots.collect()
        }

        snapshots.collect()
        repeat(5) { advance(10) }
        verify(exactly = 1) { queries.outcomes() }
        verify(exactly = 1) { statistics.refresh(true) }
        verify(exactly = 6) { statistics.flush() }
        verify(exactly = 6) { store.saveHistory(any()) }
        advance(10)
        verify(exactly = 2) { queries.outcomes() }
        verify(exactly = 2) { statistics.refresh(true) }
        advance(20)
        snapshots.snapshot()
        verify(exactly = 2) { queries.outcomes() }
        advance(2)
        verify(exactly = 3) { queries.outcomes() }
        advance(8)
        verify(exactly = 3) { queries.outcomes() }
        advance(2)
        verify(exactly = 4) { queries.outcomes() }
        advance(10)
        verify(exactly = 4) { queries.outcomes() }
        verify(exactly = 4) { statistics.refresh(true) }
    }

    @Test
    fun requestsShareSnapshotAndFailureRetainsLastSuccessfulDatabaseData() {
        val clock = AdminTestClock()
        val queries = mockk<AdminQueries>()
        val queues = listOf(QueueView("single", "queued", 7, clock.instant()))
        every { queries.queues() } returns queues
        every { queries.outcomes() } returns listOf(OutcomeView(15, "single", "failed", 2))
        val allTime = listOf(AllTimeOutcome("completed", 12))
        every { queries.allTimeOutcomes() } returns allTime
        every { queries.jobTrend() } returns listOf(JobDay(java.time.LocalDate.parse("2026-09-26"), 1, 0, 0))
        every { queries.users() } returns UserSummary(1, 0, 0, 1, 1, 1, 1, clock.instant(), clock.instant())
        every { queries.userTrend() } returns emptyList()
        every { queries.allTimeUserTrend() } returns listOf(UserDay(java.time.LocalDate.parse("2026-09-01"), 2, 1))
        every { queries.allTimeJobTrend() } returns listOf(JobDay(java.time.LocalDate.parse("2026-09-01"), 4, 1, 0))
        val snapshots = AdminSnapshots(queries, AdminRuntime(true, clock), clock)
        snapshots.collect()
        repeat(1000) { snapshots.snapshot() }
        verify(exactly = 1) { queries.queues() }
        verify(exactly = 1) { queries.outcomes() }
        verify(exactly = 1) { queries.allTimeOutcomes() }
        val old = snapshots.snapshot()
        assertTrue(old.allTimeTrendsAvailable)
        verify(exactly = 1) { queries.allTimeUserTrend() }
        verify(exactly = 1) { queries.allTimeJobTrend() }
        every { queries.queues() } throws IllegalStateException("database unavailable")
        clock.advance(2)
        snapshots.collect()
        val failed = snapshots.snapshot()
        assertFalse(failed.queuesAvailable)
        assertTrue(failed.outcomesAvailable)
        assertEquals(old.queuesUpdatedAt, failed.queuesUpdatedAt)
        assertEquals(queues, failed.queues)
        verify(exactly = 1) { queries.outcomes() }
        clock.advance(8)
        snapshots.collect()
        verify(exactly = 2) { queries.outcomes() }
        every { queries.queues() } returns emptyList()
        clock.advance(2)
        snapshots.collect()
        assertTrue(snapshots.snapshot().queuesAvailable)
        assertTrue(snapshots.snapshot().queues.isEmpty())
        val lastUsers = snapshots.snapshot().users
        every { queries.users() } throws IllegalStateException("database unavailable")
        clock.advance(60)
        snapshots.collect()
        assertFalse(snapshots.snapshot().usersAvailable)
        assertEquals(lastUsers, snapshots.snapshot().users)
        verify(exactly = 1) { queries.allTimeOutcomes() }
        every { queries.allTimeOutcomes() } throws IllegalStateException("count timed out")
        every { queries.allTimeUserTrend() } throws IllegalStateException("trend timed out")
        clock.advance(900)
        snapshots.collect()
        assertFalse(snapshots.snapshot().allTimeOutcomesAvailable)
        assertEquals(allTime, snapshots.snapshot().allTimeOutcomes)
        assertEquals(old.allTimeOutcomesUpdatedAt, snapshots.snapshot().allTimeOutcomesUpdatedAt)
        assertTrue(snapshots.snapshot().jobTrendAvailable)
        assertFalse(snapshots.snapshot().allTimeTrendsAvailable)
        assertEquals(old.allTimeUserTrend, snapshots.snapshot().allTimeUserTrend)
        assertEquals(old.allTimeJobTrend, snapshots.snapshot().allTimeJobTrend)
        assertEquals(old.allTimeTrendsUpdatedAt, snapshots.snapshot().allTimeTrendsUpdatedAt)
        verify(exactly = 2) { queries.allTimeUserTrend() }
        verify(exactly = 1) { queries.allTimeJobTrend() }
    }

    @Test
    fun historyIsBoundedByTimeAndSize() {
        val clock = AdminTestClock()
        val queries = mockk<AdminQueries>()
        every { queries.queues() } returns emptyList()
        every { queries.outcomes() } returns emptyList()
        every { queries.allTimeOutcomes() } returns emptyList()
        every { queries.jobTrend() } returns emptyList()
        every { queries.users() } returns UserSummary(0, 0, 0, 0, 0, 0, 0, null, null)
        every { queries.userTrend() } returns emptyList()
        every { queries.allTimeUserTrend() } returns listOf(UserDay(java.time.LocalDate.parse("2026-09-01"), 2, 1))
        every { queries.allTimeJobTrend() } returns listOf(JobDay(java.time.LocalDate.parse("2026-09-01"), 4, 1, 0))
        val snapshots = AdminSnapshots(queries, AdminRuntime(true, clock), clock)
        repeat(2000) {
            snapshots.collect()
            clock.advance(6)
        }
        assertTrue(snapshots.snapshot().history.size <= 720)
        assertTrue(snapshots.snapshot().history.first().at >= clock.instant().minusSeconds(3606))
    }
}
