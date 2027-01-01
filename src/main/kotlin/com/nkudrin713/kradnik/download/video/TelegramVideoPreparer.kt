package com.nkudrin713.kradnik.download.video

import com.nkudrin713.kradnik.download.DownloadFailure
import com.nkudrin713.kradnik.download.DownloadFailureReason
import com.nkudrin713.kradnik.download.DownloadedFile
import com.nkudrin713.kradnik.download.SinglePlan
import com.nkudrin713.kradnik.process.Command
import com.nkudrin713.kradnik.process.ProcessRunner
import com.nkudrin713.kradnik.source.MediaMetadata
import com.nkudrin713.kradnik.speech.SubtitleCommand
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.time.Duration
import kotlin.time.toKotlinDuration
import java.time.Duration as JavaDuration

/**
 * Probes downloaded media with [VideoMetadataProbe] and applies [TelegramVideoPolicy] before upload.
 * Incompatible video is transcoded through [ProcessRunner] and then
 * probed and evaluated again; only a second accepted result is returned to
 * [DownloadJobProcessor][com.nkudrin713.kradnik.queue.worker.DownloadJobProcessor].
 */
@Service
class TelegramVideoPreparer(
    private val processRunner: ProcessRunner,
    private val videoMetadataProbe: VideoMetadataProbe,
    private val videoPolicy: TelegramVideoPolicy,
    @Value($$"${download.video.ffmpeg-timeout:20m}")
    private val ffmpegTimeout: JavaDuration = JavaDuration.ofMinutes(20),
    private val subtitlePolicy: SubtitlePolicy = SubtitlePolicy(),
) {
    private val tracks = SubtitleTracks(processRunner)
    private val logger = LoggerFactory.getLogger(javaClass)

    init {
        require(!ffmpegTimeout.isNegative && !ffmpegTimeout.isZero) {
            "download.video.ffmpeg-timeout must be positive"
        }
    }

    /**
     * Probes [file] and returns it unchanged when [TelegramVideoPolicy] accepts it.
     * Otherwise, transcodes once into `telegram-video.mp4` under [outputDir] and validates the result again.
     * The caller owns both the input and output workspace; this method does not delete either file.
     *
     * @throws VideoTooLargeException if the policy rejects the source or prepared file for its size.
     * @throws VideoPrepareException if ffmpeg fails or the prepared file remains incompatible.
     */
    suspend fun prepare(
        file: DownloadedFile,
        outputDir: Path,
        jobId: Long,
    ): DownloadedFile {
        val sourceMetadata = videoMetadataProbe.probe(file.file)
        return when (val decision = videoPolicy.evaluate(sourceMetadata, file.sizeBytes)) {
            TelegramVideoPolicyDecision.Accepted -> file

            TelegramVideoPolicyDecision.RejectedTooLarge -> throw VideoTooLargeException(file.sizeBytes)

            is TelegramVideoPolicyDecision.Transcode -> transcode(
                file = file,
                sourceMetadata = sourceMetadata,
                issues = decision.issues,
                outputDir = outputDir,
                jobId = jobId,
            )
        }
    }

    suspend fun withSubtitles(
        file: DownloadedFile,
        outputDir: Path,
        jobId: Long,
        plan: SinglePlan,
        media: MediaMetadata,
        captions: suspend (String, Path) -> Path?,
    ): DownloadedFile? {
        val metadata = videoMetadataProbe.probe(file.file)
        if (!subtitlePolicy.allows(metadata.durationSeconds?.toBigDecimal())) return null
        return try {
            val directory = withContext(Dispatchers.IO) { Files.createTempDirectory(outputDir, "subtitles-") }
            tracks.prepare(jobId, plan, file.file, directory, media, captions)
            val video = transcode(file, metadata, emptySet(), directory, jobId, subtitles = true)
            // The local Bot API runs as a different user and cannot traverse the private track directory.
            val output = withContext(Dispatchers.IO) { Files.move(video.file, outputDir.resolve("${directory.fileName}.mp4")) }
            video.copy(file = output)
        } catch (error: CancellationException) {
            throw error
        } catch (error: InterruptedException) {
            throw error
        } catch (error: Exception) {
            logger.warn("JOB[{}] sending video without subtitles: {}", jobId, error.javaClass.simpleName)
            null
        }
    }

    private suspend fun transcode(
        file: DownloadedFile,
        sourceMetadata: VideoMetadata,
        issues: Set<TelegramVideoIssue>,
        outputDir: Path,
        jobId: Long,
        subtitles: Boolean = false,
    ): DownloadedFile {
        logger.info(
            "JOB[{}] transcoding video for Telegram: reasons={}, sourceSizeMb={}, container={}, " +
                "videoCodec={}, audioCodec={}, pixelFormat={}, width={}, height={}",
            jobId,
            issues,
            formatMegabytes(file.sizeBytes),
            sourceMetadata.containerFormat,
            sourceMetadata.videoCodec,
            sourceMetadata.audioCodec,
            sourceMetadata.pixelFormat,
            sourceMetadata.width,
            sourceMetadata.height,
        )

        val preparedFile = outputDir.resolve("telegram-video.mp4")
        if (subtitles) {
            timedSubtitleStage(jobId, "render") { renderSubtitles(file.file, preparedFile, sourceMetadata) }
        } else {
            transcodeForTelegram(file.file, preparedFile)
        }

        val preparedSize = withContext(Dispatchers.IO) {
            Files.size(preparedFile)
        }
        val preparedMetadata = videoMetadataProbe.probe(preparedFile)
        when (val decision = videoPolicy.evaluate(preparedMetadata, preparedSize)) {
            TelegramVideoPolicyDecision.Accepted -> Unit

            TelegramVideoPolicyDecision.RejectedTooLarge -> throw VideoTooLargeException(preparedSize)

            is TelegramVideoPolicyDecision.Transcode -> {
                if (TelegramVideoIssue.FILE_SIZE in decision.issues) {
                    throw VideoTooLargeException(preparedSize)
                }
                throw VideoPrepareException(
                    "Prepared video violates Telegram policy: issues=${decision.issues}",
                )
            }
        }

        logger.info(
            "JOB[{}] video prepared for Telegram: sizeMb={}, container={}, videoCodec={}, " +
                "audioCodec={}, pixelFormat={}, width={}, height={}",
            jobId,
            formatMegabytes(preparedSize),
            preparedMetadata.containerFormat,
            preparedMetadata.videoCodec,
            preparedMetadata.audioCodec,
            preparedMetadata.pixelFormat,
            preparedMetadata.width,
            preparedMetadata.height,
        )

        return DownloadedFile(
            file = preparedFile,
            sizeBytes = preparedSize,
        )
    }

    private suspend fun renderSubtitles(input: Path, output: Path, metadata: VideoMetadata) {
        val width = minOf(metadata.width, if (metadata.isVertical) 1080 else 1920)
        val height = minOf(metadata.height, if (metadata.isVertical) 1920 else 1080)
        val scale = "scale=$width:$height:force_original_aspect_ratio=decrease:force_divisible_by=2"
        val style = "FontName=DejaVu Sans,FontSize=16,Bold=1,Outline=1.2,Shadow=0,MarginV=20"
        val audio = if (metadata.audioCodec == "aac") "copy" else "aac"
        val result = processRunner.run(
            SubtitleCommand(
                output.parent, "ffmpeg", "-nostdin", "-loglevel", "error", "-threads", "2", "-i", input.toAbsolutePath().toString(),
                "-map", "0:v:0", "-map", "0:a:0?", "-filter_threads", "1",
                "-vf", "$scale,setsar=1,subtitles=track.srt:force_style='$style'",
                "-c:v", "libx264", "-threads", "3", "-preset", "superfast", "-crf", "27",
                "-x264-params", "aq-mode=0:subme=0", "-pix_fmt", "yuv420p",
                "-c:a", audio, "-movflags", "+faststart", output.fileName.toString(),
                cpuPercent = 175,
            ),
        )
        if (result.timedOut || result.exitCode != 0) throw VideoPrepareException("Subtitle rendering failed")
    }

    private suspend fun transcodeForTelegram(input: Path, output: Path) {
        val result = processRunner.run(
            FfmpegCommand(
                args = listOf(
                    "-y",
                    "-hide_banner",
                    "-loglevel", "error",
                    "-i", input.toString(),
                    "-map", "0:v:0",
                    "-map", "0:a:0?",
                    "-vf", "scale=min(1080\\,iw):-2,setsar=1",
                    "-c:v", "libx264",
                    "-preset", "fast",
                    "-crf", "30",
                    "-profile:v", "main",
                    "-pix_fmt", "yuv420p",
                    "-c:a", "aac",
                    "-b:a", "96k",
                    "-movflags", "+faststart",
                    output.toString(),
                ),
                timeout = ffmpegTimeout.toKotlinDuration(),
            ),
        )

        if (result.timedOut || result.exitCode != 0) {
            throw VideoPrepareException("ffmpeg failed: ${result.diagnosticOutput.takeLast(500)}")
        }
    }

    private fun formatMegabytes(bytes: Long): String {
        return String.format(Locale.US, "%.2f", bytes / BYTES_IN_MEGABYTE)
    }

    private companion object {
        private const val BYTES_IN_MEGABYTE = 1024.0 * 1024.0
    }
}

private data class FfmpegCommand(
    override val args: List<String>,
    override val timeout: Duration,
    override val workingDir: Path? = null,
    override val executable: String = "ffmpeg",
) : Command

class VideoTooLargeException(sizeBytes: Long) :
    DownloadFailure(
        DownloadFailureReason.TOO_LARGE,
        "Video is too large for Telegram upload: sizeMb=${
            String.format(Locale.US, "%.2f", sizeBytes / (1024.0 * 1024.0))
        }",
    )

class VideoPrepareException(message: String) : DownloadFailure(DownloadFailureReason.PROCESSING_FAILED, message)
