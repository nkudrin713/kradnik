package com.nkudrin713.kradnik.download.video

import com.nkudrin713.kradnik.download.domain.MediaMetadata
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.process.Command
import com.nkudrin713.kradnik.process.ProcessRunner
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource
import java.time.Duration as JavaDuration

@Component
class SubtitlePolicy(
    @Value($$"${download.subtitles.max-duration:2m}") private val limit: JavaDuration = JavaDuration.ofMinutes(2),
) {
    fun allows(seconds: BigDecimal?): Boolean = seconds != null && seconds.signum() > 0 && seconds <= BigDecimal.valueOf(limit.toMillis(), 3)
}

internal class SubtitleCommand(
    override val workingDir: Path,
    vararg command: String,
    cpuPercent: Int = 100,
) : Command {
    override val executable = "nice"
    override val args = listOf("-n", "19", "cpulimit", "-l", cpuPercent.toString(), "--") + command
    override val timeout = 8.minutes
}

private val logger = LoggerFactory.getLogger(SubtitleTracks::class.java)

internal inline fun <T> timedSubtitleStage(jobId: Long, stage: String, action: () -> T): T {
    val start = TimeSource.Monotonic.markNow()
    try {
        return action()
    } finally {
        logger.info("JOB[{}] subtitles stage={} elapsedMs={}", jobId, stage, start.elapsedNow().inWholeMilliseconds)
    }
}

internal class SubtitleTracks(private val runner: ProcessRunner) {
    private data class Key(val url: String, val language: String?, val audio: String?)
    private val cache = Collections.synchronizedMap(
        object : LinkedHashMap<Key, String>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, String>) = size > 64
        },
    )

    suspend fun prepare(
        jobId: Long,
        plan: SinglePlan,
        input: Path,
        directory: Path,
        media: MediaMetadata,
        captions: suspend (String, Path) -> Path?,
    ) {
        val selector = plan.source.extractor?.formatSelector
        val key = Key(plan.source.ref.normalizedUrl, media.audioLanguage, selector?.substringAfter('+'))
        val track = cache[key]?.also { logger.info("JOB[{}] subtitles source=cache", jobId) } ?: run {
            val authored = media.captionLanguage?.let { language ->
                try {
                    timedSubtitleStage(jobId, "captions") { captions(language, directory)?.let(::read) }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: InterruptedException) {
                    throw error
                } catch (error: Exception) {
                    logger.warn("JOB[{}] caption download failed: {}", jobId, error.javaClass.simpleName)
                    null
                }
            }
            if (authored != null) logger.info("JOB[{}] subtitles source=authored", jobId)
            val text = authored ?: transcribe(jobId, input, directory, media.audioLanguage)
            cache[key] = text
            text
        }
        Files.writeString(directory.resolve("track.srt"), track)
    }

    private fun read(path: Path): String? {
        if (!Files.isRegularFile(path) || Files.size(path) !in 1..131072L) return null
        return Files.readString(path).takeIf { " --> " in it }
    }

    private suspend fun transcribe(jobId: Long, input: Path, directory: Path, audioLanguage: String?): String {
        execute(
            jobId,
            "audio",
            SubtitleCommand(
                directory, "ffmpeg", "-nostdin", "-loglevel", "error", "-i", input.toAbsolutePath().toString(),
                "-map", "0:a:0", "-vn", "-ac", "1", "-ar", "16000", "-c:a", "pcm_s16le", "speech.wav",
            ),
        )
        val language = audioLanguage?.lowercase()?.substringBefore('-')?.substringBefore('_')
            ?.takeUnless { it.isBlank() || it in setOf("und", "unknown", "mul", "zxx", "auto") }
            ?: detectLanguage(jobId, directory)
        if (language == "ru" || language == "rus") {
            val result = timedSubtitleStage(jobId, "gigaam") {
                runner.run(SubtitleCommand(directory, "gigaam"))
            }
            if (!result.timedOut && result.exitCode == 0) {
                logger.info("JOB[{}] subtitles source=gigaam", jobId)
                return read(directory.resolve("gigaam.srt")) ?: throw VideoPrepareException("No speech recognized")
            }
            logger.warn("JOB[{}] GigaAM failed, exit={}, timedOut={}, trying Whisper", jobId, result.exitCode, result.timedOut)
        }
        logger.info("JOB[{}] subtitles source=whisper", jobId)
        execute(
            jobId,
            "whisper",
            SubtitleCommand(
                directory, "whisper-cli", "-m", "/app/whisper-base.bin", "-f", "speech.wav",
                "-l", "auto", "-t", "2", "-ml", "42", "-sow", "-osrt", "-of", "speech",
            ),
        )
        return read(directory.resolve("speech.srt")) ?: throw VideoPrepareException("No speech recognized")
    }

    private suspend fun detectLanguage(jobId: Long, directory: Path): String? {
        val result = timedSubtitleStage(jobId, "language") {
            runner.run(
                SubtitleCommand(
                    directory, "whisper-cli", "-m", "/app/whisper-base.bin", "-f", "speech.wav",
                    "-l", "auto", "-dl", "-t", "2",
                ),
            )
        }
        if (result.timedOut || result.exitCode != 0) return null
        return Regex("auto-detected language: ([a-z]+)").find(result.diagnosticOutput)?.groupValues?.get(1)
    }

    private suspend fun execute(jobId: Long, stage: String, command: SubtitleCommand) {
        val result = timedSubtitleStage(jobId, stage) { runner.run(command) }
        if (result.timedOut || result.exitCode != 0) throw VideoPrepareException("Subtitle processing failed")
    }
}
