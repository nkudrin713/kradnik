package com.nkudrin713.kradnik.source.ytdlp

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.nkudrin713.kradnik.process.Command
import com.nkudrin713.kradnik.process.ProcessExecutionResult
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.io.DataInputStream
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Two exclusive pipes for the two menu workers. Transport failure falls back to the normal CLI. */
@Component
class CatalogProcessPool internal constructor(private val role: String, private val enabled: Boolean, private val script: String) {
    @Autowired
    constructor(
        @Value("\${kradnik.role:ALL}") role: String,
        @Value("\${download.yt-dlp.warm-catalog:true}") enabled: Boolean,
    ) : this(role, enabled, checkNotNull(CatalogProcessPool::class.java.getResource("/catalog_worker.py")).readText())

    private val log = LoggerFactory.getLogger(javaClass)
    private val mapper = jacksonObjectMapper()
    private val workers = List(2) { Worker() }
    private val idle = ArrayBlockingQueue<Worker>(workers.size)

    @Volatile
    private var closed = false

    @PostConstruct
    fun start() {
        if (!enabled || role == "WORKER") return
        for (worker in workers) {
            try {
                worker.open()
                idle.add(worker)
            } catch (_: IOException) {
                log.warn("Cannot start catalog worker, using CLI")
            }
        }
    }

    @PreDestroy
    fun close() {
        closed = true
        idle.clear()
        workers.forEach { it.stop() }
    }

    suspend fun run(command: Command): ProcessExecutionResult? = withContext(Dispatchers.IO) {
        val worker = idle.poll() ?: return@withContext null
        try {
            val limit = requireNotNull(command.maxCapturedStdoutChars)
            val request = mapper.writeValueAsBytes(listOf(command.args, limit))
            withTimeoutOrNull(command.timeout) {
                val process = worker.open()
                suspendCancellableCoroutine { continuation ->
                    continuation.invokeOnCancellation { worker.stop() }
                    try {
                        process.outputStream.apply {
                            write(request)
                            write(10)
                            flush()
                        }
                        continuation.resume(readReply(DataInputStream(process.inputStream), limit))
                    } catch (error: IOException) {
                        continuation.resumeWithException(error)
                    }
                }
            } ?: ProcessExecutionResult(timedOut = true, exitCode = null)
        } catch (_: IOException) {
            worker.stop()
            currentCoroutineContext().ensureActive()
            log.warn("Catalog worker unavailable, falling back to CLI")
            null
        } finally {
            if (!closed) idle.offer(worker)
        }
    }

    private fun readReply(input: DataInputStream, limit: Int): ProcessExecutionResult {
        val code = input.readInt()
        val size = input.readInt()
        val logSize = input.readInt()
        if (size !in 0..limit * 4 || logSize !in 0..262144) throw IOException("Invalid catalog frame")
        val truncated = input.readBoolean()
        val logTruncated = input.readBoolean()
        fun text(length: Int) = ByteArray(length).also(input::readFully).decodeToString()
        return ProcessExecutionResult(false, code, text(size), text(logSize), truncated, logTruncated)
    }

    private inner class Worker {
        private var process: Process? = null

        @Synchronized
        fun open(): Process {
            if (closed) throw IOException("Catalog pool closed")
            return process?.takeIf { it.isAlive } ?: ProcessBuilder("python3", "-u", "-c", script)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start().also { process = it }
        }

        @Synchronized
        fun stop() {
            process?.let { parent ->
                try {
                    parent.descendants().use { children -> children.forEach { it.destroyForcibly() } }
                } finally {
                    parent.destroyForcibly()
                }
            }
            process = null
        }
    }
}
