package com.nkudrin713.kradnik.queue

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.springframework.stereotype.Component
import java.util.concurrent.ConcurrentHashMap

/** Tracks only currently executing jobs so a user cancellation can reach their coroutine. */
@Component
class ActiveDownloadRegistry {
    private data class Running(val claim: JobClaim, val job: Job, @Volatile var verified: Long)

    private val active = ConcurrentHashMap<Long, Running>()

    fun snapshot() = active.values.map { it.claim }

    fun verify(claim: JobClaim, valid: Boolean, time: Long) {
        val running = active[claim.id]?.takeIf { it.claim == claim } ?: return
        if (valid) running.verified = time else running.job.cancel()
    }

    fun expire() {
        val now = System.nanoTime()
        active.values.filter { now - it.verified > 45_000_000_000L }.forEach { it.job.cancel() }
    }

    suspend fun run(jobId: Long, block: suspend () -> Unit) = run(JobClaim(jobId, null), block)

    suspend fun run(claim: JobClaim, block: suspend () -> Unit) = coroutineScope {
        val jobId = claim.id
        val execution = launch(start = CoroutineStart.LAZY) { block() }
        val running = Running(claim, execution, System.nanoTime())
        check(active.putIfAbsent(jobId, running) == null) { "Job $jobId is already active" }
        try {
            execution.start()
            execution.join()
        } finally {
            active.remove(jobId, running)
        }
    }

    fun cancel(jobId: Long): Boolean = active[jobId]?.let {
        it.job.cancel(UserDownloadCancellationException(jobId))
        true
    } ?: false
}

class UserDownloadCancellationException(jobId: Long) : java.util.concurrent.CancellationException("Download job $jobId was cancelled by the user")
