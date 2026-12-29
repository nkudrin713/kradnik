package com.nkudrin713.kradnik.process

import java.nio.file.Path
import kotlin.time.Duration

/**
 * Executes a [Command] without shell interpretation and returns a bounded [ProcessExecutionResult].
 * [DefaultProcessRunner] supplies the production timeout, cancellation, process-tree, and workspace-limit behavior.
 */
interface ProcessRunner {
    suspend fun run(command: Command): ProcessExecutionResult
}

/**
 * Describes an external process for [ProcessRunner] as an executable and argument vector without shell interpretation.
 * It also carries the working directory, timeout, and optional workspace-growth guard used during execution.
 */
interface Command {
    val executable: String
    val args: List<String>
    val workingDir: Path?
    val timeout: Duration

    /** Optional stdout capture limit for commands that return larger structured results. */
    val maxCapturedStdoutChars: Int?
        get() = null

    /** Optional hard growth limit enforced by [DefaultProcessRunner] against [workingDir] while the process is alive. */
    val maxWorkingDirectoryBytes: Long?
        get() = null
}

/**
 * Captures the bounded outcome returned by [ProcessRunner] for one [Command].
 * Truncation flags mean an earlier output prefix was discarded; [diagnosticOutput] preserves that fact while placing
 * stderr before stdout for failure reporting.
 */
data class ProcessExecutionResult(
    val timedOut: Boolean,
    val exitCode: Int?,
    val stdout: String = "",
    val stderr: String = "",
    val stdoutTruncated: Boolean = false,
    val stderrTruncated: Boolean = false,
    val workingDirectoryLimitExceeded: Boolean = false,
) {
    val diagnosticOutput: String
        get() = buildList {
            if (stdoutTruncated || stderrTruncated) {
                add("[process output truncated]")
            }
            addAll(listOf(stderr, stdout).filter(String::isNotBlank))
        }.joinToString(separator = "\n")
}
