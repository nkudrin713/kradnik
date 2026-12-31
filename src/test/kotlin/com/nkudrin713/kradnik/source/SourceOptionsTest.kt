package com.nkudrin713.kradnik.source

import com.nkudrin713.kradnik.download.AudioDownloader
import com.nkudrin713.kradnik.download.DownloadFailureReason
import com.nkudrin713.kradnik.download.PlaylistAudioEntry
import com.nkudrin713.kradnik.process.Command
import com.nkudrin713.kradnik.process.ProcessExecutionResult
import com.nkudrin713.kradnik.process.ProcessRunner
import com.nkudrin713.kradnik.source.threads.ThreadsSourceAdapter
import com.nkudrin713.kradnik.source.youtube.YouTubeSourceAdapter
import com.nkudrin713.kradnik.source.ytdlp.YtDlpException
import com.nkudrin713.kradnik.source.ytdlp.YtDlpService
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SourceOptionsTest {
    private val runner = mockk<ProcessRunner>()
    private val service = YtDlpService(runner)
    private val commands = mutableListOf<Command>()

    @Test
    fun youtubeOwnsProviderSettingsForMetadataPlaylistAndDownload(@TempDir directory: Path) = runTest {
        val adapter = YouTubeSourceAdapter(service, " http://provider:4416/ ")
        val request = adapter.resolve("https://youtu.be/video").primary
        coEvery { runner.run(any()) } answers {
            commands += firstArg<Command>()
            ProcessExecutionResult(stdout = """{"id":"video","title":"Title","formats":[{"format_id":"18","height":360,"vcodec":"avc1","acodec":"aac"}],"entries":[{"id":"video"}]}""", timedOut = false, exitCode = 0)
        }
        adapter.inspect(request.source)
        val prepared = adapter.prepare(request)
        adapter.playlist("https://youtube.com/playlist?list=PL", "320K")
        val file = directory.resolve("video.mp4").apply { writeText("video") }
        coEvery { runner.run(any()) } answers {
            commands += firstArg<Command>()
            ProcessExecutionResult(stdout = "KRADNIK_FILEPATH:\"$file\"", timedOut = false, exitCode = 0)
        }
        adapter.download(request, prepared, directory)
        assertEquals(4, commands.size)
        assertFalse("-f" in commands.first().args)
        assertTrue("--flat-playlist" in commands[2].args)
        for (command in listOf(commands[1], commands.last())) {
            assertEquals(request.source.requireExtractor().formatSelector, command.args[command.args.indexOf("-f") + 1])
        }
        assertTrue("youtube:player_client=visionos" in commands.first().args)
        assertTrue(commands.drop(1).all { "youtube:player_client=default" in it.args })
        assertTrue(commands.all { "youtubepot-bgutilhttp:base_url=http://provider:4416" in it.args })
        assertTrue(commands.none { "--plugin-dirs" in it.args })
    }

    @Test
    fun incompleteCatalogUsesDefaultButRateLimitsAreNotRetried() = runTest {
        val adapter = YouTubeSourceAdapter(service, "http://provider:4416")
        val request = adapter.resolve("https://youtu.be/video").primary.source
        coEvery { runner.run(any()) } answers {
            commands += firstArg<Command>()
            ProcessExecutionResult(false, 0, """{"formats":[{"format_id":"140","acodec":"aac"}]}""")
        }
        adapter.inspect(request)
        assertEquals(2, commands.size)
        assertTrue("youtube:player_client=visionos" in commands.first().args)
        assertTrue("youtube:player_client=default" in commands.last().args)
        commands.clear()
        coEvery { runner.run(any()) } answers {
            commands += firstArg<Command>()
            ProcessExecutionResult(false, 1, stderr = "ERROR: HTTP Error 429")
        }
        assertTrue(assertFailsWith<YtDlpException> { adapter.inspect(request) }.rateLimited)
        assertEquals(1, commands.size)
    }

    @Test
    fun missingSelectedStreamFailsWithoutRefreshingTheMenuOrSwitchingFormats() = runTest {
        val adapter = YouTubeSourceAdapter(service)
        val video = adapter.resolve("https://youtu.be/video").primary
        coEvery { runner.run(any()) } answers {
            commands += firstArg<Command>()
            ProcessExecutionResult(stdout = """{"formats":[{"format_id":"137","height":1080,"vcodec":"avc1"},{"format_id":"140","acodec":"aac"}]}""", timedOut = false, exitCode = 0)
        }
        val formats = adapter.inspect(video.source).metadata.formats.orEmpty()
        assertEquals(listOf("137", "140"), formats.map { it.formatId })
        val selected = adapter.select(video, MediaSelection.Video("137", "140", "video_1080"))
        coEvery { runner.run(any()) } answers {
            commands += firstArg<Command>()
            ProcessExecutionResult(stderr = "ERROR: Requested format is not available.", timedOut = false, exitCode = 1)
        }

        val failure = assertFailsWith<YtDlpException> { adapter.prepare(selected) }
        assertEquals(DownloadFailureReason.FORMAT_UNAVAILABLE, failure.reason)
        assertEquals(2, commands.size)
        assertFalse("-f" in commands.first().args)
        val args = commands.last().args
        assertEquals("137+140", args[args.indexOf("-f") + 1])
    }

    @Test
    fun playlistUsesOneFlatListingAndOneDownloadPerTrack(@TempDir directory: Path) = runTest {
        val adapter = YouTubeSourceAdapter(service)
        val downloader = AudioDownloader(SourceRegistry(listOf(adapter)))
        coEvery { runner.run(any()) } answers {
            commands += firstArg<Command>()
            ProcessExecutionResult(stdout = """{"entries":[{"id":"one"},{"id":"two"}]}""", timedOut = false, exitCode = 0)
        }
        val plan = requireNotNull(adapter.playlist("https://youtube.com/playlist?list=PL", "320K"))
        assertTrue("--flat-playlist" in commands.single().args)
        assertEquals(listOf("one", "two"), plan.entries.map { it.sourceId })
        coEvery { runner.run(any()) } answers {
            commands += firstArg<Command>()
            val file = directory.resolve("track-$'{'commands.size'}.mp3").apply { writeText("audio") }
            ProcessExecutionResult(stdout = "KRADNIK_FILEPATH:\"$file\"", timedOut = false, exitCode = 0)
        }
        for (entry in plan.entries) downloader.download(entry, directory, plan.source)
        assertEquals(plan.entries.map { it.url }, commands.drop(1).map { it.args.last() })
        assertTrue(commands.drop(1).all { "-x" in it.args && "--flat-playlist" !in it.args })
    }

    @Test
    fun youtubeAudioMetadataAndDownloadsUseDefaultClientsWithProvider(@TempDir directory: Path) = runTest {
        val adapter = YouTubeSourceAdapter(service, " http://provider:4416/ ")
        val url = "https://youtu.be/video"
        val request = requireNotNull(adapter.resolve(url).audio)
        val legacy = request.copy(
            source = request.source.copy(presetName = "default_audio", extractor = request.source.requireExtractor().copy(extraArgs = listOf("-x", "--audio-format", "mp3"))),
        )
        coEvery { runner.run(any()) } answers {
            commands += firstArg<Command>()
            ProcessExecutionResult(stdout = """{"id":"video","title":"Title"}""", timedOut = false, exitCode = 0)
        }
        val prepared = adapter.prepare(request)
        adapter.prepare(legacy)
        val file = directory.resolve("audio.mp3").apply { writeText("audio") }
        coEvery { runner.run(any()) } answers {
            commands += firstArg<Command>()
            ProcessExecutionResult(stdout = "KRADNIK_FILEPATH:\"$file\"", timedOut = false, exitCode = 0)
        }
        adapter.download(request, prepared, directory)
        adapter.downloadPlaylistItem(PlaylistAudioEntry(1, "video", url, "Title", 120), directory, request.source.copy(extractor = null))

        assertEquals(listOf("ba/bestaudio", "ba/bestaudio", "ba/bestaudio", "ba/bestaudio/best"), commands.map { it.args[it.args.indexOf("-f") + 1] })
        assertTrue(commands.all { "youtube:player_client=default" in it.args && "youtubepot-bgutilhttp:base_url=http://provider:4416" in it.args })
        assertTrue(commands.none { "youtube:player_client=mweb" in it.args })
    }

    @Test
    fun youtubeAudioFailureReportsDefaultClientWithoutProvider() = runTest {
        val adapter = YouTubeSourceAdapter(service)
        val request = requireNotNull(adapter.resolve("https://youtu.be/video").audio)
        coEvery { runner.run(any()) } answers {
            commands += firstArg<Command>()
            ProcessExecutionResult(stderr = "ERROR: Requested format is not available.", timedOut = false, exitCode = 1)
        }

        val withoutExtractFlag = request.copy(source = request.source.copy(extractor = request.source.requireExtractor().copy(extraArgs = emptyList())))
        val failure = assertFailsWith<YtDlpException> { adapter.prepare(withoutExtractFlag) }
        assertTrue(failure.message.orEmpty().contains("client=default"))
        assertTrue(commands.single().args.none { it.startsWith("youtubepot-bgutilhttp:") })
    }

    @Test
    fun emptyYoutubeProviderAddsNoExtractorArguments() = runTest {
        val adapter = YouTubeSourceAdapter(service)
        coEvery { runner.run(any()) } answers {
            commands += firstArg<Command>()
            ProcessExecutionResult(stdout = """{"title":"Title"}""", timedOut = false, exitCode = 0)
        }
        adapter.prepare(adapter.resolve("https://youtu.be/video").primary)
        assertFalse("--extractor-args" in commands.single().args)
    }

    @Test
    fun threadsOwnsPluginSettingsAndSelectsOneAlbumPosition(@TempDir directory: Path) = runTest {
        val adapter = ThreadsSourceAdapter(service, "custom-plugins")
        val request = adapter.resolve("https://threads.net/t/POST").primary
        coEvery { runner.run(any()) } answers {
            commands += firstArg<Command>()
            ProcessExecutionResult(stdout = """{"webpage_url":"https://threads.com/t/POST","entries":[{"id":"first"},{"id":"second"}]}""", timedOut = false, exitCode = 0)
        }
        val catalog = adapter.inspect(request.source)
        assertFalse("-f" in commands.single().args)
        val prepared = adapter.prepare(request)
        assertEquals(2, commands.size)
        assertEquals(request.source.requireExtractor().formatSelector, commands.last().args[commands.last().args.indexOf("-f") + 1])
        assertEquals(catalog.post, prepared.post)
        val file = directory.resolve("video.mp4").apply { writeText("video") }
        coEvery { runner.run(any()) } answers {
            commands += firstArg<Command>()
            ProcessExecutionResult(stdout = "KRADNIK_FILEPATH:\"$file\"", timedOut = false, exitCode = 0)
        }
        adapter.downloadPostItem(request.source, prepared, 1, directory)
        assertTrue(commands.all { it.args[it.args.indexOf("--plugin-dirs") + 1] == Path.of("custom-plugins").toAbsolutePath().toString() })
        assertTrue(commands.all { it.args[it.args.indexOf("--concat-playlist") + 1] == "never" })
        assertEquals("2", commands.last().args[commands.last().args.indexOf("--playlist-items") + 1])
        assertTrue(commands.none { it.args.any { arg -> arg.startsWith("youtube:") } })
    }
}
