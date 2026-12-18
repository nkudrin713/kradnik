package com.nkudrin713.kradnik.download.video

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
) : Command {
    override val executable = "nice"
    override val args = listOf("-n", "19", "cpulimit", "-l", "75", "--") + command
    override val timeout = 8.minutes
}

internal class SubtitleTracks(private val runner: ProcessRunner) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private data class Key(val url: String, val language: String?, val audio: String?)
    private val cache = Collections.synchronizedMap(
        object : LinkedHashMap<Key, String>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, String>) = size > 64
        },
    )

    suspend fun prepare(
        plan: SinglePlan,
        input: Path,
        directory: Path,
        language: String?,
        captions: suspend (String, Path) -> Path?,
    ) {
        val selector = plan.source.extractor?.formatSelector
        val key = Key(plan.source.ref.normalizedUrl, language, selector?.substringAfter('+'))
        val track = cache[key] ?: run {
            val authored = language?.let {
                try {
                    captions(it, directory)?.let(::read)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: InterruptedException) {
                    throw error
                } catch (error: Exception) {
                    logger.warn("Caption download failed: {}", error.javaClass.simpleName)
                    null
                }
            }
            val text = authored ?: transcribe(input, directory)
            cache[key] = text
            text
        }
        Files.writeString(directory.resolve("track.srt"), track)
    }

    private fun read(path: Path): String? {
        if (!Files.isRegularFile(path) || Files.size(path) !in 1..131072L) return null
        return Files.readString(path).takeIf { " --> " in it }
    }

    private suspend fun transcribe(input: Path, directory: Path): String {
        execute(
            SubtitleCommand(
                directory, "ffmpeg", "-nostdin", "-loglevel", "error", "-i", input.toAbsolutePath().toString(),
                "-map", "0:a:0", "-vn", "-ac", "1", "-ar", "16000", "-c:a", "pcm_s16le", "speech.wav",
            ),
        )
        execute(
            SubtitleCommand(
                directory, "whisper-cli", "-m", "/app/whisper-base.bin", "-f", "speech.wav",
                "-l", "auto", "-t", "2", "-ml", "42", "-sow", "-osrt", "-of", "speech",
            ),
        )
        return read(directory.resolve("speech.srt")) ?: throw VideoPrepareException("No speech recognized")
    }

    private suspend fun execute(command: SubtitleCommand) {
        val result = runner.run(command)
        if (result.timedOut || result.exitCode != 0) throw VideoPrepareException("Subtitle processing failed")
    }
}
