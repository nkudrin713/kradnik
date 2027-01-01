package com.nkudrin713.kradnik.download.video

import com.nkudrin713.kradnik.download.DownloadedFile
import com.nkudrin713.kradnik.download.OutputType
import com.nkudrin713.kradnik.download.SinglePlan
import com.nkudrin713.kradnik.download.TelegramUploadLimits
import com.nkudrin713.kradnik.process.Command
import com.nkudrin713.kradnik.process.ProcessExecutionResult
import com.nkudrin713.kradnik.process.ProcessRunner
import com.nkudrin713.kradnik.source.DownloadPlatform
import com.nkudrin713.kradnik.source.MediaMetadata
import com.nkudrin713.kradnik.source.SourceRef
import com.nkudrin713.kradnik.source.SourceRequest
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
            assertEquals("175", it.args[it.args.indexOf("-l") + 1])
            assertEquals("2", it.args[it.args.indexOf("-threads") + 1])
            assertEquals("3", it.args[it.args.lastIndexOf("-threads") + 1])
            assertEquals("1", it.args[it.args.indexOf("-filter_threads") + 1])
            assertEquals("aq-mode=0:subme=0", it.args[it.args.indexOf("-x264-params") + 1])
            assertEquals("superfast", it.args[it.args.indexOf("-preset") + 1])
            assertEquals("27", it.args[it.args.indexOf("-crf") + 1])
            assertEquals(directory, it.workingDir?.parent)
        }
        assertEquals(true, commands.all { it.args.any { arg -> "subtitles=track.srt" in arg } })
    }

    @Test
    fun usesSameRecognizerWithoutTrustingLanguageTags(@TempDir directory: Path) = runTest {
        val plan = SinglePlan(SourceRequest(SourceRef(DownloadPlatform.YOUTUBE, "url", "url"), "video"), OutputType.VIDEO, "key", subtitles = true)
        val commands = mutableListOf<Command>()
        coEvery { processRunner.run(capture(commands)) } answers {
            val cmd = firstArg<Command>()
            if ("tinyasr" in cmd.args) {
                requireNotNull(cmd.workingDir).resolve("speech.srt").writeText("1\n00:00:00,000 --> 00:00:01,000\nHello")
            }
            processResult()
        }
        for (language in listOf(null, "und", "en", "ru-RU")) {
            commands.clear()
            val workspace = java.nio.file.Files.createTempDirectory(directory, "job")
            SubtitleTracks(processRunner).prepare(1, plan, workspace.resolve("raw.mp4"), workspace, MediaMetadata(audioLanguage = language)) { _, _ ->
                error("No authored captions")
            }
            assertEquals(2, commands.size)
            assertEquals(true, "ffmpeg" in commands.first().args)
            assertEquals(listOf("-f", "s16le", "speech.pcm"), commands.first().args.takeLast(3))
            assertEquals(listOf("-n", "19", "cpulimit", "-l", "100", "--", "tinyasr"), commands.last().args)
            assertEquals("Hello", java.nio.file.Files.readAllLines(workspace.resolve("track.srt")).last())
        }
    }

    @Test
    fun rejectsEmptyOrFailedRecognition(@TempDir directory: Path) = runTest {
        val plan = SinglePlan(SourceRequest(SourceRef(DownloadPlatform.YOUTUBE, "url", "url"), "video"), OutputType.VIDEO, "key", subtitles = true)
        for (exit in listOf(0, 1)) {
            coEvery { processRunner.run(any()) } answers {
                processResult(if ("tinyasr" in firstArg<Command>().args) exit else 0)
            }
            directory.resolve("speech.srt").writeText(if (exit == 0) "" else "1\n00:00:00,000 --> 00:00:01,000\nPartial")
            assertFailsWith<VideoPrepareException> {
                SubtitleTracks(processRunner).prepare(1, plan, directory.resolve("raw.mp4"), directory, MediaMetadata()) { _, _ -> null }
            }
        }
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
