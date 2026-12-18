package com.nkudrin713.kradnik.download.video

import com.nkudrin713.kradnik.download.domain.DownloadedFile
import com.nkudrin713.kradnik.download.domain.MediaMetadata
import com.nkudrin713.kradnik.download.domain.OutputType
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.limit.TelegramUploadLimits
import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import com.nkudrin713.kradnik.download.source.SourceRef
import com.nkudrin713.kradnik.download.source.SourceRequest
import com.nkudrin713.kradnik.process.Command
import com.nkudrin713.kradnik.process.ProcessExecutionResult
import com.nkudrin713.kradnik.process.ProcessRunner
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.io.RandomAccessFile
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TelegramVideoPreparerTest {
    private val processRunner: ProcessRunner = mockk()
    private val videoMetadataProbe: VideoMetadataProbe = mockk()
    private val preparer = TelegramVideoPreparer(
        processRunner = processRunner,
        videoMetadataProbe = videoMetadataProbe,
        videoPolicy = TelegramVideoPolicy(
            TelegramUploadLimits(TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES),
        ),
    )

    @Test
    fun returnsSmallCompatibleFileWithoutTranscoding(@TempDir tempDir: Path) = runTest {
        val file = DownloadedFile(tempDir.resolve("video.mp4"), TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES)
        coEvery { videoMetadataProbe.probe(file.file) } returns verticalMetadata()

        val actual = preparer.prepare(file, tempDir, jobId = 1)

        assertEquals(file, actual)
        coVerify(exactly = 0) { processRunner.run(any()) }
    }

    @Test
    fun transcodesSmallVp9Video(@TempDir tempDir: Path) = runTest {
        val source = tempDir.resolve("source.mp4")
        val file = DownloadedFile(source, 1_000)
        val preparedFile = tempDir.resolve("telegram-video.mp4")
        coEvery { videoMetadataProbe.probe(source) } returns verticalMetadata().copy(
            videoCodec = "vp9",
            codecTag = "vp09",
        )
        coEvery { processRunner.run(any()) } answers {
            Path.of(firstArg<Command>().args.last()).writeText("transcoded")
            processResult()
        }
        coEvery { videoMetadataProbe.probe(preparedFile) } returns verticalMetadata()

        val actual = preparer.prepare(file, tempDir, jobId = 1)

        assertEquals(preparedFile, actual.file)
        assertEquals("transcoded".length.toLong(), actual.sizeBytes)

        val command = slot<Command>()
        coVerify { processRunner.run(capture(command)) }
        assertEquals(true, command.captured.args.containsAll(listOf("-c:v", "libx264")))
        assertEquals(true, command.captured.args.containsAll(listOf("-c:a", "aac")))
        assertEquals(true, command.captured.args.containsAll(listOf("-pix_fmt", "yuv420p")))
        assertEquals(true, command.captured.args.containsAll(listOf("-movflags", "+faststart")))
    }

    @Test
    fun rejectsLargeHorizontalVideo(@TempDir tempDir: Path) = runTest {
        val file = DownloadedFile(tempDir.resolve("video.mp4"), TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES + 1)
        coEvery { videoMetadataProbe.probe(file.file) } returns horizontalMetadata()

        assertFailsWith<VideoTooLargeException> {
            preparer.prepare(file, tempDir, jobId = 1)
        }
        coVerify(exactly = 0) { processRunner.run(any()) }
    }

    @Test
    fun compressesLargeVerticalVideo(@TempDir tempDir: Path) = runTest {
        val source = tempDir.resolve("source.mp4")
        val file = DownloadedFile(source, TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES + 1)
        coEvery { videoMetadataProbe.probe(source) } returns verticalMetadata()
        coEvery { processRunner.run(any()) } answers {
            Path.of(firstArg<Command>().args.last()).writeText("compressed")
            processResult()
        }
        coEvery { videoMetadataProbe.probe(tempDir.resolve("telegram-video.mp4")) } returns verticalMetadata()

        val actual = preparer.prepare(file, tempDir, jobId = 1)

        assertEquals(tempDir.resolve("telegram-video.mp4"), actual.file)
        assertEquals("compressed".length.toLong(), actual.sizeBytes)
        coVerify { processRunner.run(any()) }
    }

    @Test
    fun failsWhenTranscodingProcessFails(@TempDir tempDir: Path) = runTest {
        val source = tempDir.resolve("source.mp4")
        val file = DownloadedFile(source, 1_000)
        coEvery { videoMetadataProbe.probe(source) } returns verticalMetadata().copy(videoCodec = "vp9")
        coEvery { processRunner.run(any()) } returns processResult(exitCode = 1, output = "ffmpeg error")

        assertFailsWith<VideoPrepareException> {
            preparer.prepare(file, tempDir, jobId = 1)
        }
    }

    @Test
    fun failsWhenTranscodingProcessTimesOut(@TempDir tempDir: Path) = runTest {
        val source = tempDir.resolve("source.mp4")
        val file = DownloadedFile(source, 1_000)
        coEvery { videoMetadataProbe.probe(source) } returns verticalMetadata().copy(videoCodec = "vp9")
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            timedOut = true,
            exitCode = null,
            stderr = "ffmpeg timeout",
        )

        assertFailsWith<VideoPrepareException> {
            preparer.prepare(file, tempDir, jobId = 1)
        }
    }

    @Test
    fun failsWhenPreparedVideoIsStillTooLarge(@TempDir tempDir: Path) = runTest {
        val source = tempDir.resolve("source.mp4")
        val file = DownloadedFile(source, TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES + 1)
        val preparedFile = tempDir.resolve("telegram-video.mp4")
        coEvery { videoMetadataProbe.probe(source) } returns verticalMetadata()
        coEvery { processRunner.run(any()) } answers {
            RandomAccessFile(Path.of(firstArg<Command>().args.last()).toFile(), "rw").use { output ->
                output.setLength(TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES + 1)
            }
            processResult()
        }
        coEvery { videoMetadataProbe.probe(preparedFile) } returns verticalMetadata()

        assertFailsWith<VideoTooLargeException> {
            preparer.prepare(file, tempDir, jobId = 1)
        }
    }

    @Test
    fun failsWhenPreparedVideoStillViolatesPolicy(@TempDir tempDir: Path) = runTest {
        val source = tempDir.resolve("source.mp4")
        val file = DownloadedFile(source, 1_000)
        val preparedFile = tempDir.resolve("telegram-video.mp4")
        coEvery { videoMetadataProbe.probe(source) } returns verticalMetadata().copy(videoCodec = "vp9")
        coEvery { processRunner.run(any()) } answers {
            Path.of(firstArg<Command>().args.last()).writeText("transcoded")
            processResult()
        }
        coEvery { videoMetadataProbe.probe(preparedFile) } returns verticalMetadata().copy(videoCodec = "vp9")

        assertFailsWith<VideoPrepareException> {
            preparer.prepare(file, tempDir, jobId = 1)
        }
    }

    @Test
    fun subtitleLimitIsInclusiveAndDoesNotTruncateFractions() {
        val policy = SubtitlePolicy()
        assertEquals(true, policy.allows("120.000".toBigDecimal()))
        assertEquals(false, policy.allows("120.001".toBigDecimal()))
        assertEquals(false, policy.allows(null))
        assertEquals(false, policy.allows(0.toBigDecimal()))
    }

    @Test
    fun checksActualDurationReusesTrackAndEncodesOncePerVideo(@TempDir directory: Path) = runTest {
        val file = DownloadedFile(directory.resolve("raw.mp4"), 100)
        val plan = SinglePlan(SourceRequest(SourceRef(DownloadPlatform.YOUTUBE, "url", "url"), "video"), OutputType.VIDEO, "key", subtitles = true)
        coEvery { videoMetadataProbe.probe(any()) } returns verticalMetadata().copy(durationSeconds = 120)
        coEvery { videoMetadataProbe.probe(file.file) } returnsMany listOf(121, 120, 120).map { verticalMetadata().copy(durationSeconds = it) }
        val commands = mutableListOf<Command>()
        coEvery { processRunner.run(capture(commands)) } answers {
            val cmd = firstArg<Command>()
            requireNotNull(cmd.workingDir).resolve(cmd.args.last()).writeText("mp4")
            processResult()
        }
        var downloads = 0
        val media = MediaMetadata(audioLanguage = "en", captionLanguage = "en")
        suspend fun prepare() = preparer.withSubtitles(file, directory, 1, plan, media) { _, workspace ->
            downloads++
            workspace.resolve("text.srt").also { it.writeText("1\n00:00:00,000 --> 00:00:01,000\nHello") }
        }
        assertEquals(null, prepare())
        repeat(2) {
            val result = requireNotNull(prepare())
            assertEquals(directory, result.file.parent)
            assertEquals(3L, result.sizeBytes)
            assertEquals(3L, java.nio.file.Files.size(result.file))
        }
        assertEquals(1, downloads)
        assertEquals(2, commands.size)
        commands.forEach {
            assertEquals("150", it.args[it.args.indexOf("-l") + 1])
            assertEquals("superfast", it.args[it.args.indexOf("-preset") + 1])
            assertEquals("27", it.args[it.args.indexOf("-crf") + 1])
            assertEquals(directory, it.workingDir?.parent)
        }
        assertEquals(true, commands.all { it.args.any { arg -> "subtitles=track.srt" in arg } })
    }

    @Test
    fun skipsCaptionRequestWhenNoAuthoredTrackMatches(@TempDir directory: Path) = runTest {
        val plan = SinglePlan(SourceRequest(SourceRef(DownloadPlatform.YOUTUBE, "url", "url"), "video"), OutputType.VIDEO, "key", subtitles = true)
        val commands = mutableListOf<Command>()
        coEvery { processRunner.run(capture(commands)) } answers {
            if ("gigaam" in firstArg<Command>().args) {
                directory.resolve("gigaam.srt").writeText("1\n00:00:00,000 --> 00:00:01,000\nHello")
            }
            processResult()
        }
        var requests = 0
        SubtitleTracks(processRunner).prepare(1, plan, directory.resolve("raw.mp4"), directory, MediaMetadata(audioLanguage = "ru")) { _, _ ->
            requests++
            null
        }
        assertEquals(0, requests)
        assertEquals(2, commands.size)
        assertEquals(true, "gigaam" in commands.last().args)
    }

    @Test
    fun choosesRecognizerByAudioLanguageAndFallsBackOnProcessFailure(@TempDir directory: Path) = runTest {
        val plan = SinglePlan(SourceRequest(SourceRef(DownloadPlatform.YOUTUBE, "url", "url"), "video"), OutputType.VIDEO, "key", subtitles = true)
        val stages = mutableListOf<String>()
        var failGiga = false
        var detected = "ru"
        coEvery { processRunner.run(any()) } answers {
            val cmd = firstArg<Command>()
            val stage = if ("-dl" in cmd.args) "language" else cmd.args[cmd.args.indexOf("--") + 1]
            assertEquals("100", cmd.args[cmd.args.indexOf("-l") + 1])
            stages.add(stage)
            when (stage) {
                "language" -> processResult(output = "whisper_full_with_state: auto-detected language: $detected (p = 0.99)")

                "gigaam", "whisper-cli" -> {
                    val name = if (stage == "gigaam") "gigaam.srt" else "speech.srt"
                    requireNotNull(cmd.workingDir).resolve(name).writeText("1\n00:00:00,000 --> 00:00:01,000\n$stage")
                    processResult(if (stage == "gigaam" && failGiga) 1 else 0)
                }

                else -> processResult()
            }
        }
        suspend fun check(language: String?, vararg expected: String) {
            stages.clear()
            val workspace = java.nio.file.Files.createTempDirectory(directory, "job")
            SubtitleTracks(processRunner).prepare(1, plan, workspace.resolve("raw.mp4"), workspace, MediaMetadata(audioLanguage = language)) { _, _ ->
                error("No authored captions")
            }
            assertEquals(listOf("ffmpeg") + expected, stages)
            assertEquals(expected.last(), java.nio.file.Files.readAllLines(workspace.resolve("track.srt")).last())
        }
        check("ru-RU", "gigaam")
        check("en", "whisper-cli")
        check(null, "language", "gigaam")
        detected = "de"
        check("und", "language", "whisper-cli")
        failGiga = true
        check("ru", "gigaam", "whisper-cli")
    }

    private fun verticalMetadata(): VideoMetadata {
        return VideoMetadata(
            width = 1080,
            height = 1920,
            sampleAspectRatio = "1:1",
            displayAspectRatio = "9:16",
            containerFormat = "mov,mp4,m4a,3gp,3g2,mj2",
            videoCodec = "h264",
            audioCodec = "aac",
            codecTag = "avc1",
            pixelFormat = "yuv420p",
        )
    }

    private fun horizontalMetadata(): VideoMetadata {
        return verticalMetadata().copy(
            width = 1920,
            height = 1080,
            displayAspectRatio = "16:9",
        )
    }

    private fun processResult(
        exitCode: Int? = 0,
        output: String = "",
    ): ProcessExecutionResult {
        return ProcessExecutionResult(
            timedOut = false,
            exitCode = exitCode,
            stderr = output,
        )
    }
}
