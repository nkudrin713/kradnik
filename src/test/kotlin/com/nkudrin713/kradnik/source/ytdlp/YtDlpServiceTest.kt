package com.nkudrin713.kradnik.source.ytdlp

import com.nkudrin713.kradnik.download.DownloadFailureReason
import com.nkudrin713.kradnik.download.TelegramUploadLimits
import com.nkudrin713.kradnik.process.Command
import com.nkudrin713.kradnik.process.ProcessExecutionResult
import com.nkudrin713.kradnik.process.ProcessRunner
import com.nkudrin713.kradnik.source.DownloadPlatform
import com.nkudrin713.kradnik.source.ExtractorSettings
import com.nkudrin713.kradnik.source.SourceRef
import com.nkudrin713.kradnik.source.SourceRequest
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.math.BigDecimal
import java.nio.file.Path
import kotlin.io.path.absolutePathString
import kotlin.io.path.fileSize
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class YtDlpServiceTest {
    @Test
    fun appliesRuntimeAudioQualityWithoutChangingSavedArguments(@TempDir directory: Path) = runTest {
        val initial = testRequest()
        val source = initial.copy(
            extractor = initial.requireExtractor().copy(extraArgs = listOf("-x", "--audio-quality", "96K", "--embed-metadata")),
            audioQuality = "40K",
        )
        val file = directory.resolve("track.mp3").apply { writeText("audio") }
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(stdout = "KRADNIK_FILEPATH:\"$file\"", timedOut = false, exitCode = 0)
        service.download(source, directory)
        val command = slot<Command>()
        coVerify { processRunner.run(capture(command)) }
        assertEquals("40K", command.captured.args[command.captured.args.indexOf("--audio-quality") + 1])
        assertFalse("96K" in command.captured.args)
        assertEquals(listOf("-x", "--audio-quality", "96K", "--embed-metadata"), source.requireExtractor().extraArgs)
    }

    @Test
    fun postMetadataKeepsEntriesAndAdapterOptions() = runTest {
        val initial = testRequest()
        val source = initial.copy(ref = initial.ref.copy(platform = DownloadPlatform.THREADS))
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = """{"id":"POST","webpage_url":"https://www.threads.com/t/POST/","entries":[{"id":"POST_6"},{"id":"POST_9"}]}""",
            timedOut = false,
            exitCode = 0,
        )
        val metadata = service.extractPostMetadata(source, formatSelector = null, options = listOf("--plugin-dirs", "yt-dlp-plugins", "--concat-playlist", "never"))
        assertEquals(listOf("POST_6", "POST_9"), metadata.entries?.map { it.id })
        val command = slot<Command>()
        coVerify { processRunner.run(capture(command)) }
        assertTrue("--dump-single-json" in command.captured.args)
        assertTrue("--plugin-dirs" in command.captured.args)
        val concat = command.captured.args.indexOf("--concat-playlist")
        assertEquals("never", command.captured.args[concat + 1])
        assertFalse("--print" in command.captured.args)
        assertEquals(32 * 1024 * 1024, command.captured.maxCapturedStdoutChars)
    }

    @Test
    fun rejectsMultipleFinalFilesInsteadOfSilentlyLosingVideos(@TempDir directory: Path) = runTest {
        val file = directory.resolve("video.mp4").apply { writeText("video") }
        val marker = "KRADNIK_FILEPATH:\"${file.absolutePathString()}\""
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(stdout = "$marker\n$marker", timedOut = false, exitCode = 0)
        assertFailsWith<YtDlpException> { service.download(testRequest(), directory) }
    }

    private val processRunner: ProcessRunner = mockk()

    private val service = YtDlpService(
        processRunner = processRunner,
    )
    private val localService = YtDlpService(
        processRunner = processRunner,
        uploadLimits = TelegramUploadLimits(
            maxUploadBytes = TelegramUploadLimits.LOCAL_MAX_UPLOAD_BYTES,
            localMode = true,
        ),
    )

    @Test
    fun extractMetadataParsesMetadata() = runTest {
        val output = """
            {
              "id": "video-id",
              "title": "Test video",
              "extractor": "youtube",
              "duration": 120,
              "ext": "webm",
              "width": 1080,
              "height": 1920,
              "fps": 30,
              "filesize_approx": 42000000,
              "format_id": "399+251"
            }
        """.trimIndent()

        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = output,
            timedOut = false,
            exitCode = 0,
        )

        val actual = service.extractMetadata(testRequest())

        assertEquals("Test video", actual.title)
        assertEquals(BigDecimal.valueOf(120), actual.duration)
        assertEquals(1080, actual.width)
        assertEquals(1920, actual.height)
        assertEquals(42000000, actual.filesizeApprox)
    }

    @Test
    fun extractMetadataIgnoresUnknownFields() = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = """{"id":"video-id","title":"Test video","formats":[{"format_id":"1"}]}""",
            timedOut = false,
            exitCode = 0,
        )

        val actual = service.extractMetadata(testRequest())

        assertEquals("Test video", actual.title)
    }

    @Test
    fun extractCatalogMetadataKeepsFormatsAndDoesNotPreselectFormat() = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = """{"id":"video-id","formats":[{"format_id":"22","height":720,"filesize":1000}]}""",
            timedOut = false,
            exitCode = 0,
        )

        val actual = service.extractCatalogMetadata(testRequest())

        assertEquals("22", actual.formats?.single()?.formatId)
        val command = slot<Command>()
        coVerify { processRunner.run(capture(command)) }
        assertFalse(command.captured.args.contains("-f"))
        assertEquals(32 * 1024 * 1024, command.captured.maxCapturedStdoutChars)
    }

    @Test
    fun extractsFlatPlaylistWithoutSingleVideoRestriction() = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = """{"id":"PL123","title":"Podcast","entries":[{"id":"video-1","duration":60}]}""",
            timedOut = false,
            exitCode = 0,
        )

        val actual = service.extractPlaylistMetadata("https://www.youtube.com/playlist?list=PL123")

        assertEquals("video-1", actual.entries?.single()?.id)
        val command = slot<Command>()
        coVerify { processRunner.run(capture(command)) }
        assertTrue(command.captured.args.contains("--flat-playlist"))
        assertFalse(command.captured.args.contains("--no-playlist"))
        assertEquals(32 * 1024 * 1024, command.captured.maxCapturedStdoutChars)
    }

    @Test
    fun extractsInstagramImageCarouselWithoutVideoFormats() = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = """
                {
                  "title":"Post by owner",
                  "entries":[
                    {"thumbnails":[{"id":"0","url":"https://scontent-a.cdninstagram.com/small.jpg"},{"id":"1","url":"https://scontent-a.cdninstagram.com/original.jpg"}]},
                    {"thumbnails":[{"id":"0","url":"https://scontent-b.cdninstagram.com/original.jpg"}]}
                  ]
                }
            """.trimIndent(),
            timedOut = false,
            exitCode = 0,
        )

        val actual = service.extractImageMetadata(testRequest())

        assertEquals(2, actual.entries?.size)
        assertEquals("1", actual.entries?.first()?.thumbnails?.last()?.id)
        val command = slot<Command>()
        coVerify { processRunner.run(capture(command)) }
        assertTrue(command.captured.args.contains("--ignore-no-formats-error"))
        assertFalse(command.captured.args.contains("--no-playlist"))
    }

    @Test
    fun extractMetadataIgnoresStderrOnSuccessfulProcess() = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = """{"id":"video-id","title":"Test video"}""",
            stderr = "runtime warning",
            timedOut = false,
            exitCode = 0,
        )

        val actual = service.extractMetadata(testRequest())

        assertEquals("Test video", actual.title)
    }

    @Test
    fun extractMetadataRejectsTruncatedStdout() = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = """{"id":"video-id"}""",
            stdoutTruncated = true,
            timedOut = false,
            exitCode = 0,
        )

        val exception = assertFailsWith<YtDlpException> {
            service.extractMetadata(testRequest())
        }

        assertTrue(exception.message!!.contains("capture limit"))
    }

    @Test
    fun extractMetadataCommandTimeout() = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = "",
            timedOut = true,
            exitCode = null,
        )

        val exception = assertFailsWith<YtDlpException> {
            service.extractMetadata(testRequest())
        }

        assertTrue(exception.message!!.contains("timed out"))
        assertEquals(DownloadFailureReason.SOURCE_TIMEOUT, exception.reason)
    }

    @Test
    fun extractMetadataCommandFailure() = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stderr = "yt-dlp error",
            timedOut = false,
            exitCode = 1,
        )

        val exception = assertFailsWith<YtDlpException> {
            service.extractMetadata(testRequest())
        }

        assertTrue(exception.message!!.contains("failed"))
        assertTrue(exception.message!!.contains("yt-dlp error"))
    }

    @Test
    fun extractMetadataAuthenticationRequired() = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stderr = "ERROR: [Instagram] id: login required. Use --cookies-from-browser or --cookies",
            timedOut = false,
            exitCode = 1,
        )

        val exception = assertFailsWith<YtDlpAuthenticationRequiredException> {
            service.extractMetadata(testRequest())
        }

        assertTrue(exception.message!!.contains("authentication required"))
        assertTrue(exception.message!!.contains("--cookies"))
    }

    @Test
    fun ambiguousAccessFailureDoesNotClaimAuthenticationIsRequired(@TempDir tempDir: Path) = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stderr = "ERROR: [Instagram] id: Requested content is not available, rate-limit reached or login required",
            timedOut = false,
            exitCode = 1,
        )

        val exception = assertFailsWith<YtDlpException> {
            service.download(testRequest(), tempDir)
        }

        assertEquals(DownloadFailureReason.SOURCE_REQUEST_FAILED, exception.reason)
    }

    @Test
    fun classifiesSourceErrorsInMetadataAndDownloads(@TempDir tempDir: Path) = runTest {
        val cases = mapOf(
            "ERROR: [youtube] id: Requested format is not available. Use --list-formats" to DownloadFailureReason.FORMAT_UNAVAILABLE,
            "ERROR: [Instagram] id: This content isn't available to everyone: It can't be seen by certain audiences." to DownloadFailureReason.SOURCE_UNAVAILABLE,
            "ERROR: Private video. Sign in to view. Use --cookies" to DownloadFailureReason.SOURCE_UNAVAILABLE,
            "ERROR: This video has been removed" to DownloadFailureReason.SOURCE_UNAVAILABLE,
            "ERROR: The uploader has not made this video available in your country" to DownloadFailureReason.SOURCE_UNAVAILABLE,
            "ERROR: Login required. Use --cookies" to DownloadFailureReason.AUTHENTICATION_REQUIRED,
            "ERROR: Sign in to confirm your age. Use --cookies" to DownloadFailureReason.AUTHENTICATION_REQUIRED,
            "ERROR: Sign in to confirm you’re not a bot. Use --cookies" to DownloadFailureReason.SOURCE_REQUEST_FAILED,
            "ERROR: HTTP Error 429: Too Many Requests. Use --cookies" to DownloadFailureReason.SOURCE_RATE_LIMITED,
            "ERROR: This content isn't available, try again later" to DownloadFailureReason.SOURCE_RATE_LIMITED,
            "ERROR: Connection timed out" to DownloadFailureReason.SOURCE_TIMEOUT,
            "ERROR: Connection reset by peer" to DownloadFailureReason.SOURCE_REQUEST_FAILED,
            "ERROR: HTTP Error 503: Service Unavailable" to DownloadFailureReason.SOURCE_REQUEST_FAILED,
            "ERROR: Unrecognized failure" to DownloadFailureReason.SOURCE_FAILED,
        )
        for ((diagnostic, reason) in cases) {
            coEvery { processRunner.run(any()) } returns ProcessExecutionResult(stderr = diagnostic, timedOut = false, exitCode = 1)
            val metadataFailure = assertFailsWith<YtDlpException>(diagnostic) { service.extractMetadata(testRequest()) }
            val downloadFailure = assertFailsWith<YtDlpException>(diagnostic) { service.download(testRequest(), tempDir) }
            assertEquals("HTTP Error 429" in diagnostic, metadataFailure.rateLimited, diagnostic)
            assertEquals("HTTP Error 429" in diagnostic, downloadFailure.rateLimited, diagnostic)
            assertEquals(reason, metadataFailure.reason, diagnostic)
            assertEquals(reason, downloadFailure.reason, diagnostic)
        }
    }

    @Test
    fun extractMetadataCommandEmptyOutput() = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = "",
            timedOut = false,
            exitCode = 0,
        )

        val exception = assertFailsWith<YtDlpException> {
            service.extractMetadata(testRequest())
        }

        assertTrue(exception.message!!.contains("empty output"))
    }

    @Test
    fun extractMetadataBuildsExpectedCommand() = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = """{"id":"video-id","title":"Test video"}""",
            timedOut = false,
            exitCode = 0,
        )

        service.extractMetadata(testRequest())

        val commandSlot = slot<Command>()
        coVerify { processRunner.run(capture(commandSlot)) }

        val command = commandSlot.captured
        assertEquals("yt-dlp", command.executable)
        assertEquals(null, command.workingDir)
        assertTrue(command.args.contains("--print"))
        assertFalse(command.args.contains("--dump-single-json"))
        assertTrue(command.args.containsAll(listOf("--output-na-placeholder", "null")))
        val template = command.args[command.args.indexOf("--print") + 1]
        assertTrue(template.contains("\"formats\":%(formats.:.{format_id,ext,height,fps,filesize,filesize_approx,vcodec,acodec,tbr,vbr,abr,language_preference})j"))
        assertTrue(template.contains("\"requested_formats\":%(requested_formats.:.{format_id,ext,height,fps,filesize,filesize_approx,vcodec,acodec,tbr,vbr,abr,language,language_preference})j"))
        assertFalse(template.contains("captions"))
        assertFalse(template.contains("subtitles"))
        assertTrue(command.args.contains("--no-playlist"))
        assertTrue(command.args.contains("--verbose"))
        assertFalse(command.args.contains("--no-warnings"))
        assertTrue(command.args.contains("-f"))
        assertTrue(command.args.contains("bv*+ba/b"))
        assertTrue(command.args.contains("https://example.com"))
    }

    @Test
    fun extractMetadataPassesAdapterOptions() = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = """{"id":"video-id","title":"Test video"}""",
            timedOut = false,
            exitCode = 0,
        )

        service.extractMetadata(youtubeRequest(), listOf("--extractor-args", YOUTUBE_PLAYER_CLIENT_ARG, "--extractor-args", YOUTUBE_PROVIDER_ARG))

        val commandSlot = slot<Command>()
        coVerify { processRunner.run(capture(commandSlot)) }
        assertContainsPoTokenProviderArgs(commandSlot.captured.args)
    }

    @Test
    fun extractMetadataDoesNotAddPoTokenProviderArgsForOtherPlatforms() = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = """{"id":"video-id","title":"Test video"}""",
            timedOut = false,
            exitCode = 0,
        )

        service.extractMetadata(testRequest())

        val commandSlot = slot<Command>()
        coVerify { processRunner.run(capture(commandSlot)) }
        assertFalse(commandSlot.captured.args.contains(YOUTUBE_PLAYER_CLIENT_ARG))
        assertFalse(commandSlot.captured.args.contains(YOUTUBE_PROVIDER_ARG))
    }

    @Test
    fun extractMetadataDoesNotAddPoTokenProviderArgsWhenDisabled() = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = """{"id":"video-id","title":"Test video"}""",
            timedOut = false,
            exitCode = 0,
        )

        service.extractMetadata(youtubeRequest())

        val commandSlot = slot<Command>()
        coVerify { processRunner.run(capture(commandSlot)) }
        assertFalse(commandSlot.captured.args.contains(YOUTUBE_PLAYER_CLIENT_ARG))
        assertFalse(commandSlot.captured.args.contains(YOUTUBE_PROVIDER_ARG))
    }

    @Test
    fun extractMetadataSuccess() = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = """{"id":"video-id","title":"Test video","filesize":1000}""",
            timedOut = false,
            exitCode = 0,
        )

        val actual = service.extractMetadata(testRequest())

        assertEquals("Test video", actual.title)
        assertEquals(1000, actual.filesize)
    }

    @Test
    fun extractMetadataTimeout() = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = "",
            timedOut = true,
            exitCode = null,
        )

        val exception = assertFailsWith<YtDlpException> {
            service.extractMetadata(testRequest())
        }

        assertTrue(exception.message!!.contains("command timed out"))
    }

    @Test
    fun extractMetadataFailure() = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stderr = "inspect error",
            timedOut = false,
            exitCode = 1,
        )

        val exception = assertFailsWith<YtDlpException> {
            service.extractMetadata(testRequest())
        }

        assertTrue(exception.message!!.contains("command failed"))
        assertTrue(exception.message!!.contains("inspect error"))
    }

    @Test
    fun extractMetadataEmptyOutput() = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = "",
            timedOut = false,
            exitCode = 0,
        )

        val exception = assertFailsWith<YtDlpException> {
            service.extractMetadata(testRequest())
        }

        assertTrue(exception.message!!.contains("empty output"))
    }

    @Test
    fun downloadSuccess(@TempDir tempDir: Path) = runTest {
        val file = tempDir.resolve("video.mp4")
        file.writeText("video")

        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = "KRADNIK_FILEPATH:\"${file.absolutePathString()}\"",
            timedOut = false,
            exitCode = 0,
        )

        val actual = service.download(testRequest(), tempDir)

        assertEquals(file, actual.file)
        assertEquals(file.fileSize(), actual.sizeBytes)
    }

    @Test
    fun downloadBuildsExpectedCommand(@TempDir tempDir: Path) = runTest {
        val file = tempDir.resolve("video.mp4")
        file.writeText("video")

        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = "KRADNIK_FILEPATH:\"${file.absolutePathString()}\"",
            stderr = "[debug] Command-line config: ['--max-filesize', '2000000000']",
            timedOut = false,
            exitCode = 0,
        )

        localService.download(testRequest(), tempDir)

        val commandSlot = slot<Command>()
        coVerify { processRunner.run(capture(commandSlot)) }

        val command = commandSlot.captured
        assertEquals("yt-dlp", command.executable)
        assertEquals(tempDir, command.workingDir)
        assertTrue(command.args.contains("--no-restrict-filenames"))
        assertTrue(command.args.contains("-f"))
        assertTrue(command.args.contains("bv*+ba/b"))
        assertTrue(command.args.contains("--print"))
        assertTrue(command.args.contains("after_move:KRADNIK_FILEPATH:%(filepath)j"))
        assertTrue(
            command.args.windowed(2).contains(
                listOf("--max-filesize", TelegramUploadLimits.LOCAL_MAX_UPLOAD_BYTES.toString()),
            ),
        )
        assertEquals(
            TelegramUploadLimits.LOCAL_MAX_UPLOAD_BYTES * 2,
            command.maxWorkingDirectoryBytes,
        )
        assertTrue(command.args.contains("--merge-output-format"))
        assertTrue(command.args.contains("mp4"))
        assertTrue(command.args.contains("https://example.com"))
    }

    @Test
    fun cloudDownloadUsesWorkspaceLimitWithoutSourceFileLimit(@TempDir tempDir: Path) = runTest {
        val file = tempDir.resolve("video.mp4")
        file.writeText("video")
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = "KRADNIK_FILEPATH:\"${file.absolutePathString()}\"",
            timedOut = false,
            exitCode = 0,
        )

        service.download(testRequest(), tempDir)

        val commandSlot = slot<Command>()
        coVerify { processRunner.run(capture(commandSlot)) }
        assertFalse(commandSlot.captured.args.contains("--max-filesize"))
        assertEquals(536_870_912L, commandSlot.captured.maxWorkingDirectoryBytes)
    }

    @Test
    fun downloadPassesAdapterOptions(@TempDir tempDir: Path) = runTest {
        val file = tempDir.resolve("video.mp4")
        file.writeText("video")
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = "KRADNIK_FILEPATH:\"${file.absolutePathString()}\"",
            timedOut = false,
            exitCode = 0,
        )

        service.download(youtubeRequest(), tempDir, listOf("--extractor-args", YOUTUBE_PLAYER_CLIENT_ARG, "--extractor-args", YOUTUBE_PROVIDER_ARG))

        val commandSlot = slot<Command>()
        coVerify { processRunner.run(capture(commandSlot)) }
        assertContainsPoTokenProviderArgs(commandSlot.captured.args)
    }

    @Test
    fun downloadUsesLastOutputLineAsFilepath(@TempDir tempDir: Path) = runTest {
        val file = tempDir.resolve("video.mp4")
        file.writeText("video")

        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = """
                log line
                KRADNIK_FILEPATH:"${file.absolutePathString()}"
                trailing log line
            """.trimIndent(),
            timedOut = false,
            exitCode = 0,
        )

        val actual = service.download(testRequest(), tempDir)

        assertEquals(file, actual.file)
    }

    @Test
    fun downloadMissingFilepath(@TempDir tempDir: Path) = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = "",
            timedOut = false,
            exitCode = 0,
        )

        val exception = assertFailsWith<YtDlpException> {
            service.download(testRequest(), tempDir)
        }

        assertTrue(exception.message!!.contains("did not print final filepath"))
    }

    @Test
    fun downloadFileNotFound(@TempDir tempDir: Path) = runTest {
        val missingFile = tempDir.resolve("missing.mp4")

        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = "KRADNIK_FILEPATH:\"${missingFile.absolutePathString()}\"",
            timedOut = false,
            exitCode = 0,
        )

        val exception = assertFailsWith<YtDlpException> {
            service.download(testRequest(), tempDir)
        }

        assertTrue(exception.message!!.contains("file not found"))
    }

    @Test
    fun downloadTimeout(@TempDir tempDir: Path) = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = "",
            timedOut = true,
            exitCode = null,
        )

        val exception = assertFailsWith<YtDlpException> {
            service.download(testRequest(), tempDir)
        }

        assertTrue(exception.message!!.contains("command timed out"))
    }

    @Test
    fun downloadFailsWhenWorkingDirectoryLimitIsExceeded(@TempDir tempDir: Path) = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            timedOut = false,
            exitCode = 137,
            workingDirectoryLimitExceeded = true,
        )

        assertFailsWith<YtDlpFileSizeLimitException> {
            localService.download(testRequest(), tempDir)
        }
    }

    @Test
    fun downloadFailure(@TempDir tempDir: Path) = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stderr = "download error",
            timedOut = false,
            exitCode = 1,
        )

        val exception = assertFailsWith<YtDlpException> {
            service.download(testRequest(), tempDir)
        }

        assertTrue(exception.message!!.contains("command failed"))
        assertTrue(exception.message!!.contains("download error"))
    }

    @Test
    fun downloadFailureKeepsSafeDetailsFromVerboseOutput(@TempDir tempDir: Path) = runTest {
        val initial = youtubeRequest()
        val request = initial.copy(extractor = initial.requireExtractor().copy(formatSelector = "ba/bestaudio"))
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            timedOut = false,
            exitCode = 1,
            stderrTruncated = true,
            stderr = """
                [debug] Command-line config: ['--max-filesize', '2000000000', 'https://example.com/?token=debug-secret']
                [debug] yt-dlp version stable@2026.07.04 from yt-dlp/yt-dlp
                [debug] [youtube] id: Retrieved a gvs PO Token for mweb client
                [info] id: Downloading 1 format(s): 251-1
                ERROR: unable to download video data: HTTP Error 403: Forbidden (https://media.example.com/?token=error-secret)
            """.trimIndent(),
            stdout = "stdout-secret",
        )

        val failure = assertFailsWith<YtDlpException> {
            service.download(request, tempDir, listOf("--extractor-args", "youtube:player_client=mweb"))
        }
        val message = failure.message.orEmpty()
        assertEquals(DownloadFailureReason.SOURCE_FAILED, failure.reason)
        val expectedDetails = listOf(
            "stage=download", "exit=1", "format=ba/bestaudio", "client=mweb", "selected=251-1",
            "version=stable@2026.07.04", "stderr_truncated", "gvs_token_retrieved", "HTTP Error 403",
        )
        for (expected in expectedDetails) {
            assertTrue(message.contains(expected), message)
        }
        assertFalse(message.contains("secret"), message)
        assertFalse(message.contains("https://"), message)
    }

    @Test
    fun metadataFailureKeepsWhyFormatsWereSkipped() = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            timedOut = false,
            exitCode = 1,
            stderr = """
                WARNING: [youtube] [pot] Error fetching PO Token from "bgutil:http" provider: (http://internal.example.com)
                WARNING: [youtube] id: mweb client https formats require a GVS PO Token which was not provided. They will be skipped as they may yield HTTP Error 403. Use --cookies if needed.
                WARNING: [youtube] id: Some mweb client https formats have been skipped as they are missing a URL. YouTube may have enabled the SABR-only streaming experiment for the current session.
                WARNING: [youtube] id: Only images are available for download.
                ERROR: [youtube] id: Requested format is not available.
            """.trimIndent(),
        )

        val failure = assertFailsWith<YtDlpException> { service.extractMetadata(youtubeRequest()) }
        val message = failure.message.orEmpty()
        assertEquals(DownloadFailureReason.FORMAT_UNAVAILABLE, failure.reason)
        val expectedDetails = listOf(
            "stage=metadata",
            "gvs_token_missing",
            "token_provider_warning",
            "sabr_formats_skipped",
            "images_only",
            "Requested format is not available",
        )
        for (expected in expectedDetails) {
            assertTrue(message.contains(expected), message)
        }
        assertFalse(message.contains("internal.example.com"), message)
        assertFalse(message.contains("http_403"), message)
    }

    @Test
    fun downloadRecognizesSourceSizeLimitReportedByYtDlp(@TempDir tempDir: Path) = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            timedOut = false,
            exitCode = 0,
            stderr = "[download] File is larger than max-filesize (3000000000 bytes > 2000000000 bytes). Aborting.",
        )

        assertFailsWith<YtDlpFileSizeLimitException> { localService.download(testRequest(), tempDir) }
    }

    @Test
    fun downloadInvalidFilepathJson(@TempDir tempDir: Path) = runTest {
        coEvery { processRunner.run(any()) } returns ProcessExecutionResult(
            stdout = "KRADNIK_FILEPATH:not-json",
            timedOut = false,
            exitCode = 0,
        )

        assertFailsWith<Exception> {
            service.download(testRequest(), tempDir)
        }
    }

    @Test
    fun matchesAuthoredTracksAgainstSelectedAudioBeforeRequestingCaptions() = runTest {
        val command = slot<Command>()
        val json = """{"language":"ru","requested_formats":[{"acodec":"aac","language":"en-US"}],"subtitles":{"en":[{}],"ru":[{}]}}"""
        coEvery { processRunner.run(capture(command)) } returns ProcessExecutionResult(false, 0, stdout = json)
        val dto = service.extractMetadata(youtubeRequest(), includeSubtitles = true)
        val template = command.captured.args[command.captured.args.indexOf("--print") + 1]
        assertTrue("%(subtitles)j" in template)
        assertFalse("automatic_captions" in template)
        assertEquals("en", dto.toMediaMetadata().captionLanguage)
        assertEquals(null, dto.copy(subtitles = dto.subtitles?.minus("en")).toMediaMetadata().captionLanguage)
        assertEquals(null, dto.copy(subtitles = null).toMediaMetadata().captionLanguage)
    }

    @Test
    fun onlyRequestsAuthoredCaptions(@TempDir directory: Path) = runTest {
        val command = slot<Command>()
        coEvery { processRunner.run(capture(command)) } returns ProcessExecutionResult(false, 0)
        val path = directory.resolve("captions.en.srt")
        path.writeText("test")
        assertEquals(path, service.downloadCaptions(youtubeRequest(), directory, "en", emptyList()))
        val args = command.captured.args
        assertTrue("--write-subs" in args && "--no-write-auto-subs" in args)
        assertTrue("--write-auto-subs" !in args && "--skip-download" in args)
    }

    private fun testRequest(): SourceRequest {
        return SourceRequest(
            SourceRef(DownloadPlatform.VK, "https://example.com", "https://example.com"),
            "test",
            ExtractorSettings("bv*+ba/b", listOf("--merge-output-format", "mp4")),
        )
    }

    private fun youtubeRequest(): SourceRequest {
        val initial = testRequest()
        return initial.copy(
            ref = initial.ref.copy(
                platform = DownloadPlatform.YOUTUBE,
                originalUrl = "https://youtube.com/watch?v=video-id",
                normalizedUrl = "https://youtube.com/watch?v=video-id",
            ),
            presetName = "youtube_h264_mobile_2gb",
        )
    }

    private fun assertContainsPoTokenProviderArgs(args: List<String>) {
        val expectedArgs = listOf(
            "--extractor-args",
            YOUTUBE_PLAYER_CLIENT_ARG,
            "--extractor-args",
            YOUTUBE_PROVIDER_ARG,
        )
        assertTrue(args.windowed(expectedArgs.size).contains(expectedArgs))
    }

    private companion object {
        private const val YOUTUBE_PLAYER_CLIENT_ARG = "youtube:player_client=mweb"
        private const val YOUTUBE_PROVIDER_ARG =
            "youtubepot-bgutilhttp:base_url=http://youtube-pot-provider:4416"
    }
}
