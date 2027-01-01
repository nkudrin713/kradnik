package com.nkudrin713.kradnik.speech

import com.nkudrin713.kradnik.process.Command
import com.nkudrin713.kradnik.process.ProcessExecutionResult
import com.nkudrin713.kradnik.process.ProcessRunner
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

internal class SubtitleCommand(
    override val workingDir: Path,
    vararg command: String,
    cpuPercent: Int = 100,
    override val timeout: Duration = 8.minutes,
) : Command {
    override val executable = "nice"
    override val args = listOf("-n", "19", "cpulimit", "-l", cpuPercent.toString(), "--") + command
}

internal class SpeechRecognizer(private val runner: ProcessRunner) {
    suspend fun recognize(
        input: Path,
        directory: Path,
        subtitles: Boolean = false,
        videoNote: Boolean = false,
        execute: (suspend (String, Command) -> ProcessExecutionResult)? = null,
    ) {
        val limits = if (subtitles) emptyArray() else arrayOf("-protocol_whitelist", "file", "-format_whitelist", "ogg,mov,mp3,aac,matroska,webm")
        // A short lead-in prevents VAD from clipping the first word in AAC circles.
        // Never shift timed subtitle tracks.
        val output = when {
            subtitles -> emptyArray()
            videoNote -> arrayOf("-af", "adelay=300:all=1", "-t", "601")
            else -> arrayOf("-t", "601")
        }
        val audio = SubtitleCommand(
            directory, "ffmpeg", "-nostdin", "-loglevel", "error", *limits, "-i", input.toAbsolutePath().toString(),
            "-map", "0:a:0", "-vn", "-ac", "1", "-ar", "16000", *output, "-f", "s16le", "speech.pcm",
            timeout = if (subtitles) 8.minutes else 30.seconds,
        )
        val decoded = execute?.invoke("audio", audio) ?: runner.run(audio)
        check(!decoded.timedOut && decoded.exitCode == 0)
        if (!subtitles) {
            val leadIn = if (videoNote) 9600L else 0L
            check(Files.size(directory.resolve("speech.pcm")) - leadIn in 1..19_200_000L)
        }
        val command = if (subtitles) SubtitleCommand(directory, "tinyasr") else SubtitleCommand(directory, "tinyasr", "--text", timeout = 2.minutes)
        val recognized = execute?.invoke("tinyasr", command) ?: runner.run(command)
        check(!recognized.timedOut && recognized.exitCode == 0)
    }
}
