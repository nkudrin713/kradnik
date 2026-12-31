package com.nkudrin713.kradnik.choice

import com.nkudrin713.kradnik.download.AudioUploadPlanner
import com.nkudrin713.kradnik.download.DownloadFailure
import com.nkudrin713.kradnik.download.DownloadFailureReason
import com.nkudrin713.kradnik.download.OutputType
import com.nkudrin713.kradnik.download.PostMediaKind
import com.nkudrin713.kradnik.download.SinglePlan
import com.nkudrin713.kradnik.download.TelegramUploadLimits
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.process.ProcessExecutionResult
import com.nkudrin713.kradnik.process.ProcessRunner
import com.nkudrin713.kradnik.source.DownloadPlatform
import com.nkudrin713.kradnik.source.ExtractorSettings
import com.nkudrin713.kradnik.source.MediaContentType
import com.nkudrin713.kradnik.source.MediaFormat
import com.nkudrin713.kradnik.source.MediaMetadata
import com.nkudrin713.kradnik.source.PlatformAvailability
import com.nkudrin713.kradnik.source.PlatformDisabledException
import com.nkudrin713.kradnik.source.PlatformDownloadSpecs
import com.nkudrin713.kradnik.source.PostOptions
import com.nkudrin713.kradnik.source.PreparedPostSource
import com.nkudrin713.kradnik.source.SourceAdapter
import com.nkudrin713.kradnik.source.SourcePost
import com.nkudrin713.kradnik.source.SourcePostItem
import com.nkudrin713.kradnik.source.SourceRef
import com.nkudrin713.kradnik.source.SourceRegistry
import com.nkudrin713.kradnik.source.SourceRequest
import com.nkudrin713.kradnik.source.testSourceRegistry
import com.nkudrin713.kradnik.source.threads.ThreadsPreparedSource
import com.nkudrin713.kradnik.source.vk.VkPreparedSource
import com.nkudrin713.kradnik.source.youtube.YouTubeSourceAdapter
import com.nkudrin713.kradnik.source.ytdlp.YtDlpPreparedSource
import com.nkudrin713.kradnik.source.ytdlp.YtDlpService
import com.nkudrin713.kradnik.telegram.sender.messageKey
import com.nkudrin713.kradnik.telegram.telegramMessages
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DownloadChoicePlannerTest {
    @Test
    fun vkWallUsesTheSharedFullPostMenuWithoutAudioOrVideoChoices() = runTest {
        val url = "https://m.vk.ru/wall-1_2?from=feed"
        val canonical = "https://vk.com/wall-1_2"
        val resolver = testSourceRegistry()
        every { adapter.platform } returns DownloadPlatform.VK
        every { adapter.resolve(url) } returns resolver.resolve(url)
        every { adapter.resolve(canonical) } returns resolver.resolve(canonical)
        coEvery { sources.inspect(any()) } returns VkPreparedSource(
            MediaMetadata(title = "Post"),
            canonical,
            SourcePost(emptyList(), "Text only"),
        )
        val option = planner.plan(url, BotLanguage.RU).options.single()
        assertEquals("Пост целиком", option.label)
        assertEquals(OutputType.POST, option.spec.outputType)
        assertEquals("Text only", (option.spec as SinglePlan).postText)
        assertEquals(canonical, option.spec.source.ref.normalizedUrl)
        assertTrue(option.spec.cacheKey.startsWith("vk:wall:-1_2:"))
    }

    @Test
    fun vkWallWithOneVideoStillOffersOnlyFullPost() = runTest {
        val url = "https://vk.com/wall-1_2"
        val specs = testSourceRegistry().resolve(url)
        every { adapter.resolve(url) } returns specs
        every { adapter.resolve(specs.primary.source.ref.normalizedUrl) } returns specs
        coEvery { sources.inspect(any()) } returns VkPreparedSource(
            metadata(listOf(videoFormat("v720", 720, 200_000_000), audioFormat("a1", 20_000_000))),
            specs.primary.source.ref.normalizedUrl,
            SourcePost(listOf(SourcePostItem(PostMediaKind.VIDEO, "video-1_3")), "Post text"),
        )

        val option = planner.plan(url, BotLanguage.RU).options.single()

        assertEquals("post", option.key)
        assertEquals("Пост целиком", option.label)
        assertNull(option.spec.source.extractor)
        assertEquals(specs.primary.copy(postText = "Post text", cacheKey = "vk:wall:-1_2:post:vk_post:choice:post:vk_post"), option.spec)
    }

    @Test
    fun standaloneVkVideoKeepsQualityAudioAndCoverOptions() = runTest {
        val url = "https://vk.com/video-1_2"
        val specs = testSourceRegistry().resolve(url)
        every { adapter.resolve(url) } returns specs
        coEvery { sources.inspect(any()) } returns prepared(
            metadata(listOf(videoFormat("v720", 720, 200_000_000), videoFormat("v480", 480, 100_000_000), audioFormat("a1", 20_000_000))),
        )

        assertNull(planner.cached(url, BotLanguage.EN))
        val options = planner.plan(url).options
        assertEquals(options, planner.cached(url, BotLanguage.EN)?.options)
        assertNull(planner.cached("$url?list=PL", BotLanguage.EN))
        coVerify(exactly = 1) { sources.inspect(any()) }

        assertEquals(listOf("video_original", "video_480", "audio", "cover"), options.map { it.key })
        assertNull(options.single { it.key == "cover" }.spec.source.extractor)
        assertEquals(listOf(OutputType.VIDEO, OutputType.VIDEO, OutputType.AUDIO, OutputType.COVER), options.map { it.spec.outputType })
        assertTrue(options.all { it.spec.source.ref.platform == DownloadPlatform.VK })
    }

    @Test
    fun threadsUsesCanonicalIdentityAndOnlyOffersVideos() = runTest {
        val resolver = testSourceRegistry()
        val url = "https://threads.net/share/SHORT"
        val initial = resolver.resolve(url)
        val canonical = resolver.resolve("https://www.threads.com/t/POST/")
        every { adapter.platform } returns DownloadPlatform.THREADS
        every { adapter.resolve(url) } returns initial
        every { adapter.resolve(canonical.primary.source.ref.normalizedUrl) } returns canonical
        coEvery { sources.inspect(initial.primary.source) } returns ThreadsPreparedSource(
            MediaMetadata(title = "Title", contentType = MediaContentType.CAROUSEL),
            canonical.primary.source.ref.normalizedUrl,
            SourcePost(List(2) { SourcePostItem(PostMediaKind.VIDEO, it.toString()) }),
        )
        val album = planner.plan(url, BotLanguage.RU).options.single()
        assertEquals("Скачать видео", album.label)
        assertEquals(OutputType.POST, album.spec.outputType)
        assertTrue(album.spec.cacheKey.startsWith(canonical.primary.cacheKey))
        assertEquals(canonical.primary.source.ref.normalizedUrl, album.spec.source.ref.originalUrl)
        assertEquals(null, (album.spec as SinglePlan).postText)

        coEvery { sources.inspect(initial.primary.source) } returns ThreadsPreparedSource(
            MediaMetadata(title = "Title", thumbnail = "https://example.org/cover.jpg"),
            canonical.primary.source.ref.normalizedUrl,
            SourcePost(listOf(SourcePostItem(PostMediaKind.VIDEO, "0"))),
        )
        assertEquals(listOf(OutputType.POST), planner.plan(url).options.map { it.spec.outputType })
        val freshPlanner = DownloadChoicePlanner(sources, choices, playlistPlanner, availability)
        assertEquals(listOf(OutputType.VIDEO), freshPlanner.plan(url).options.map { it.spec.outputType })
    }

    @Test
    fun threadsRejectsUnresolvedPostIdentity() = runTest {
        val url = "https://threads.com/share/SHORT"
        every { adapter.resolve(url) } returns testSourceRegistry().resolve(url)
        coEvery { sources.inspect(any()) } throws DownloadFailure(DownloadFailureReason.METADATA_UNAVAILABLE, "No canonical identity")
        assertFailsWith<DownloadChoicePlanningException> { planner.plan(url) }
    }

    @Test
    fun threadsVideoNeverOffersAudioCoverOrFullPostDespiteAvailableMetadata() = runTest {
        val url = "https://www.threads.com/t/POST"
        val specs = testSourceRegistry().resolve(url)
        every { adapter.resolve(url) } returns specs
        every { adapter.resolve(specs.primary.source.ref.normalizedUrl) } returns specs
        coEvery { sources.inspect(any()) } returns ThreadsPreparedSource(
            metadata(listOf(videoFormat("v720", 720, 200_000_000), videoFormat("v480", 480, 100_000_000), audioFormat("a1", 20_000_000))),
            specs.primary.source.ref.normalizedUrl,
            SourcePost(listOf(SourcePostItem(PostMediaKind.VIDEO, "0"))),
        )

        val options = planner.plan(url).options

        assertEquals(listOf("video_original", "video_480"), options.map { it.key })
        assertTrue(options.all { it.spec.outputType == OutputType.VIDEO && (it.spec as SinglePlan).postText == null })
    }

    private val sources = mockk<SourceRegistry>()
    private val adapter = mockk<SourceAdapter>()
    private val uploadLimits = TelegramUploadLimits(2_000_000_000, localMode = true)
    private val playlistPlanner = mockk<PlaylistChoicePlanner>()
    private val availability = mockk<PlatformAvailability>(relaxed = true)
    private val choices = MediaChoiceBuilder(AudioUploadPlanner(uploadLimits), uploadLimits, telegramMessages(), testSourceRegistry())
    private val planner = DownloadChoicePlanner(
        sources = sources,
        choices = choices,
        playlistPlanner = playlistPlanner,
        availability = availability,
    )

    init {
        every { sources.forUrl(any()) } returns adapter
        every { adapter.platform } returns DownloadPlatform.YOUTUBE
        coEvery { playlistPlanner.planOrNull(any(), any(), any()) } returns null
    }

    @Test
    fun rejectsEveryDisabledPlatformBeforeAnySourceRequest() = runTest {
        DownloadPlatform.entries.forEach { platform ->
            every { adapter.platform } returns platform
            every { availability.requireEnabled(platform) } throws PlatformDisabledException(platform)

            assertFailsWith<PlatformDisabledException> { planner.plan(URL) }
        }
        coVerify(exactly = 0) { playlistPlanner.planOrNull(any(), any(), any()) }
        coVerify(exactly = 0) { sources.inspect(any()) }
        verify(exactly = 0) { adapter.resolve(any()) }
    }

    @Test
    fun disabledYoutubeAlsoBlocksPlaylistLinks() = runTest {
        val url = "https://www.youtube.com/playlist?list=PL123"
        every { adapter.platform } returns testSourceRegistry().forUrl(url).platform
        every { availability.requireEnabled(DownloadPlatform.YOUTUBE) } throws PlatformDisabledException(DownloadPlatform.YOUTUBE)

        assertFailsWith<PlatformDisabledException> { planner.plan(url) }

        coVerify(exactly = 0) { playlistPlanner.planOrNull(any(), any(), any()) }
    }

    @Test
    fun audioStreamDoesNotEnableAudioWithoutAnAudioPlan() = runTest {
        val video = resolved(OutputType.VIDEO)
        every { adapter.resolve(URL) } returns PlatformDownloadSpecs(video)
        coEvery { sources.inspect(video.source) } returns prepared(
            metadata(formats = listOf(videoFormat("v720", 720, 150_000_000), audioFormat("a1", 20_000_000))),
        )

        val options = planner.plan(URL).options
        assertTrue(options.any { it.spec.outputType == OutputType.VIDEO })
        assertTrue(options.none { it.spec.outputType == OutputType.AUDIO })
        coVerify(exactly = 1) { sources.inspect(video.source) }
    }

    @Test
    fun buildsOriginalNamedQualitiesAudioAndCoverFromSingleCatalog() = runTest {
        val video = resolved(OutputType.VIDEO)
        val audio = resolved(OutputType.AUDIO)
        every { adapter.resolve(URL) } returns PlatformDownloadSpecs(video, audio)
        coEvery { sources.inspect(video.source) } returns prepared(
            metadata(
                formats = listOf(
                    videoFormat("v1440", 1440, 600_000_000),
                    videoFormat("v1080", 1080, 400_000_000),
                    videoFormat("v720", 720, 250_000_000),
                    videoFormat("v480", 480, 150_000_000),
                    videoFormat("v360", 360, 100_000_000),
                    audioFormat("a1", 20_000_000),
                ),
            ),
        )

        val actual = planner.plan(URL, BotLanguage.RU)

        assertEquals(
            listOf("video_original", "video_1080", "video_720", "video_480", "video_360", "audio", "cover"),
            actual.options.map { it.key },
        )
        val original = actual.options.first()
        assertTrue(actual.options.all { it.supportsSubtitles == (it.spec.outputType == OutputType.VIDEO) })
        assertEquals("Оригинал · 1440p", original.label)
        assertEquals("v1440+a1", original.spec.source.requireExtractor().formatSelector)
        assertEquals(620_000_000, original.sizeBytes)
        assertFalse(original.approximateSize)
        assertEquals("v720+a1", actual.options.first { it.key == "video_720" }.spec.source.requireExtractor().formatSelector)
        assertTrue(actual.options.first { it.key == "audio" }.approximateSize)
        assertEquals(OutputType.COVER, actual.options.last().spec.outputType)
        assertEquals(DownloadPlatform.YOUTUBE, actual.options.last().spec.source.ref.platform)
        assertEquals(actual.options.size, actual.options.map { it.spec.cacheKey }.distinct().size)
        assertEquals(DownloadChoiceMediaInfo(title = "Title", durationSeconds = 120), actual.mediaInfo)
        verify(exactly = 1) { sources.forUrl(URL) }
        coVerify(exactly = 1) { sources.inspect(video.source) }
    }

    @Test
    fun youtubeVideoOptionsPreferOriginalAudioOverDubAndUseNewCacheKeys() = runTest {
        val video = resolved(OutputType.VIDEO)
        val runner = mockk<ProcessRunner>()
        val youtube = YouTubeSourceAdapter(YtDlpService(runner))
        every { adapter.resolve(URL) } returns PlatformDownloadSpecs(video, resolved(OutputType.AUDIO))
        coEvery { runner.run(any()) } returns ProcessExecutionResult(
            stdout = """
                {"duration":60,"formats":[
                  {"format_id":"399","height":1920,"ext":"mp4","filesize":10000000,"vcodec":"av01","acodec":"none"},
                  {"format_id":"788","height":1080,"ext":"mp4","filesize":5000000,"vcodec":"av01","acodec":"none"},
                  {"format_id":"dubbed-1080","height":1080,"ext":"mp4","filesize":6000000,"vcodec":"avc1","acodec":"mp4a","language_preference":5},
                  {"format_id":"140-0","ext":"m4a","filesize":971533,"vcodec":"none","acodec":"mp4a","abr":129.587,"language_preference":-1},
                  {"format_id":"140-1","ext":"m4a","filesize":969915,"vcodec":"none","acodec":"mp4a","abr":129.572,"language_preference":10},
                  {"format_id":"251-1","ext":"webm","filesize":970000,"vcodec":"none","acodec":"opus","abr":130,"language_preference":10}
                ]}
            """.trimIndent(),
            timedOut = false,
            exitCode = 0,
        )
        val request = video.source
        coEvery { sources.inspect(request) } coAnswers { youtube.inspect(request) }

        val options = planner.plan(URL, BotLanguage.EN).options.filter { it.spec.outputType == OutputType.VIDEO }

        assertEquals(listOf("399+140-1", "788+140-1"), options.map { it.spec.source.requireExtractor().formatSelector })
        assertEquals(5_969_915L, options.last().sizeBytes)
        assertTrue(options.all { ":audio-language:v1:" in it.spec.cacheKey })
    }

    @Test
    fun offersSmallerFormatAtTheSameResolutionWhenThePreferredFormatExceedsTheLimit() = runTest {
        val video = resolved(OutputType.VIDEO)
        every { adapter.resolve(URL) } returns PlatformDownloadSpecs(video, resolved(OutputType.AUDIO))
        coEvery { sources.inspect(video.source) } returns prepared(
            metadata(
                formats = listOf(
                    videoFormat("v1440", 1440, 1_000_000_000),
                    videoFormat("large", 720, 1_990_000_000, bitrate = 8_000),
                    videoFormat("fits", 720, 200_000_000),
                    audioFormat("a1", 20_000_000),
                ),
            ),
        )

        val option = planner.plan(URL).options.single { it.key == "video_720" }

        assertTrue(option.available)
        assertEquals("fits+a1", option.spec.source.requireExtractor().formatSelector)
    }

    @Test
    fun omitsUnavailableResolutionAndMarksOversizedOriginalUnavailable() = runTest {
        val video = resolved(OutputType.VIDEO)
        every { adapter.resolve(URL) } returns PlatformDownloadSpecs(video, resolved(OutputType.AUDIO))
        coEvery { sources.inspect(video.source) } returns prepared(
            metadata(
                formats = listOf(
                    videoFormat("v1440", 1440, 1_990_000_000),
                    videoFormat("v720", 720, 200_000_000),
                    audioFormat("a1", 20_000_000),
                ),
            ),
        )

        val actual = planner.plan(URL, BotLanguage.RU)

        assertEquals(listOf("video_original", "video_720", "audio", "cover"), actual.options.map { it.key })
        val original = actual.options.first()
        assertFalse(original.available)
        assertEquals(telegramMessages().text(BotLanguage.RU, MessageKey.ERROR_TOO_LARGE), original.unavailableReason)
    }

    @Test
    fun omitsNamedQualityWhenItDuplicatesOriginal() = runTest {
        val video = resolved(OutputType.VIDEO)
        every { adapter.resolve(URL) } returns PlatformDownloadSpecs(video, resolved(OutputType.AUDIO))
        coEvery { sources.inspect(video.source) } returns prepared(
            metadata(
                formats = listOf(
                    videoFormat("v720", 720, 250_000_000),
                    videoFormat("v480", 480, 150_000_000),
                    audioFormat("a1", 20_000_000),
                ),
            ),
        )

        val actual = planner.plan(URL, BotLanguage.RU)

        assertEquals(
            listOf("video_original", "video_480", "audio", "cover"),
            actual.options.map { it.key },
        )
        assertEquals("Оригинал · 720p", actual.options.first().label)
        assertEquals("v720+a1", actual.options.first().spec.source.requireExtractor().formatSelector)
    }

    @Test
    fun missingOriginalSizeDoesNotPromoteALowerResolutionOrHideIt() = runTest {
        val video = resolved(OutputType.VIDEO)
        every { adapter.resolve(URL) } returns PlatformDownloadSpecs(video)
        val formats = listOf(
            videoFormat("unknown", 1440, null),
            videoFormat("known", 720, 5_000),
            audioFormat("sound", 100),
        )
        coEvery { sources.inspect(video.source) } returns prepared(metadata(formats).copy(duration = null, thumbnail = null))

        val option = planner.plan(URL).options.single()
        assertEquals("video_720", option.key)
        assertEquals("known+sound", option.spec.source.requireExtractor().formatSelector)
        assertEquals(5_100L, option.sizeBytes)
        assertFalse(option.approximateSize)
        assertFalse(option.supportsSubtitles)
    }

    @Test
    fun usesApproximateBitrateSizeWhenFormatSizeIsMissing() = runTest {
        val video = resolved(OutputType.VIDEO)
        every { adapter.resolve(URL) } returns PlatformDownloadSpecs(video, resolved(OutputType.AUDIO))
        coEvery { sources.inspect(video.source) } returns prepared(
            metadata(
                formats = listOf(
                    videoFormat("v720", 720, size = null, bitrate = 1_000),
                    audioFormat("a1", size = null, bitrate = 100),
                ),
            ),
        )

        val option = planner.plan(URL, BotLanguage.RU).options.first { it.key == "video_original" }

        assertEquals(16_500_000, option.sizeBytes)
        assertTrue(option.approximateSize)
    }

    @Test
    fun loadsInstagramCatalogThroughSourceRegistry() = runTest {
        val video = resolved(OutputType.VIDEO).withInstagramPlatform()
        val audio = resolved(OutputType.AUDIO).withInstagramPlatform()
        val catalog = metadata(
            formats = listOf(
                videoFormat("v720", 720, 200_000_000),
                audioFormat("a1", 20_000_000),
            ),
        )
        every { adapter.resolve(URL) } returns PlatformDownloadSpecs(video, audio)
        coEvery { sources.inspect(video.source) } returns preparedPost(catalog)

        val actual = planner.plan(URL, BotLanguage.RU)

        assertEquals(DownloadPlatform.INSTAGRAM, actual.options.first().spec.source.ref.platform)
        coVerify(exactly = 1) { sources.inspect(video.source) }
    }

    @Test
    fun offersOriginalForInstagramVideoWithoutDirectUrlOrKnownSize() = runTest {
        val video = resolved(OutputType.VIDEO).withInstagramPlatform()
        val audio = resolved(OutputType.AUDIO).withInstagramPlatform()
        val metadata = metadata(formats = emptyList()).copy(
            width = 720,
            height = 1280,
            description = "Post text",
            uploader = "owner",
            channel = null,
        )
        every { adapter.resolve(URL) } returns PlatformDownloadSpecs(video, audio)
        coEvery { sources.inspect(video.source) } returns preparedPost(metadata)

        val actual = planner.plan(URL, BotLanguage.RU)

        assertEquals(listOf("post", "video_original", "audio", "cover"), actual.options.map { it.key })
        val post = actual.options.first()
        val original = actual.options[1]
        assertEquals(listOf(original), actual.options.filter { it.supportsSubtitles })
        assertEquals("Пост целиком", post.label)
        assertEquals(OutputType.POST, post.spec.outputType)
        assertTrue(original.spec.cacheKey != post.spec.cacheKey)
        assertEquals("Post text", (post.spec as SinglePlan).postText)
        assertEquals("owner", actual.mediaInfo.authorUsername)
        assertEquals("Оригинал · 1280p", original.label)
        assertEquals(null, original.sizeBytes)
        assertTrue(original.available)
        assertEquals(OutputType.VIDEO, original.spec.outputType)
    }

    @Test
    fun omitsUnknownSizeFallbackOutsideInstagram() = runTest {
        val video = resolved(OutputType.VIDEO)
        val audio = resolved(OutputType.AUDIO)
        every { adapter.resolve(URL) } returns PlatformDownloadSpecs(video, audio)
        coEvery { sources.inspect(video.source) } returns prepared(metadata(formats = emptyList()))

        val actual = planner.plan(URL, BotLanguage.RU)

        assertEquals(listOf("audio", "cover"), actual.options.map { it.key })
    }

    @Test
    fun offersOnlyFullPostForStaticInstagramPost() = runTest {
        val video = resolved(OutputType.VIDEO).withInstagramPlatform()
        val audio = resolved(OutputType.AUDIO).withInstagramPlatform()
        val metadata = metadata(formats = emptyList()).copy(description = "Post text", channel = "owner")
        every { adapter.resolve(URL) } returns PlatformDownloadSpecs(video, audio)
        coEvery { sources.inspect(video.source) } returns preparedPost(metadata.copy(contentType = MediaContentType.IMAGES))

        val actual = planner.plan(URL, BotLanguage.RU)

        assertEquals(listOf("post"), actual.options.map { it.key })
        assertEquals("Пост целиком", actual.options.single().label)
        assertEquals(OutputType.POST, actual.options.single().spec.outputType)
        assertEquals("instagram_post", actual.options.single().spec.source.presetName)
        assertEquals("Post text", (actual.options.single().spec as SinglePlan).postText)
        assertEquals("owner", actual.mediaInfo.authorUsername)
    }

    @Test
    fun mixedInstagramPostOffersOnlyFullPostDespiteVideoFormats() = runTest {
        val video = resolved(OutputType.VIDEO).withInstagramPlatform()
        val audio = resolved(OutputType.AUDIO).withInstagramPlatform()
        val catalog = metadata(listOf(videoFormat("v720", 720, 200_000_000), audioFormat("a1", 20_000_000)))
            .copy(contentType = MediaContentType.CAROUSEL, description = "Post text")
        val items = listOf(SourcePostItem(PostMediaKind.PHOTO, "0"), SourcePostItem(PostMediaKind.VIDEO, "1"))
        val prepared = object : PreparedPostSource {
            override val metadata = catalog
            override val post = SourcePost(items, catalog.description)
        }
        every { adapter.resolve(URL) } returns PlatformDownloadSpecs(video, audio)
        coEvery { sources.inspect(any()) } returns prepared

        val option = planner.plan(URL, BotLanguage.RU).options.single()

        assertEquals("post", option.key)
        assertEquals(OutputType.POST, option.spec.outputType)
        assertEquals("Post text", (option.spec as SinglePlan).postText)
    }

    @Test
    fun preservesPlanningErrorMessagesAndCauses() = runTest {
        val video = resolved(OutputType.VIDEO).withInstagramPlatform()
        every { adapter.resolve(URL) } returns PlatformDownloadSpecs(video, resolved(OutputType.AUDIO).withInstagramPlatform())
        val categories = mapOf(
            DownloadFailureReason.SOURCE_UNAVAILABLE to MessageKey.ERROR_SOURCE_UNAVAILABLE,
            DownloadFailureReason.SOURCE_RATE_LIMITED to MessageKey.ERROR_INSTAGRAM_RATE_LIMITED,
            DownloadFailureReason.SOURCE_REQUEST_FAILED to MessageKey.ERROR_INSTAGRAM_UNAVAILABLE,
            DownloadFailureReason.METADATA_UNAVAILABLE to MessageKey.ERROR_METADATA_UNAVAILABLE,
            DownloadFailureReason.FORMAT_UNAVAILABLE to MessageKey.STATUS_FORMAT_UNAVAILABLE,
            DownloadFailureReason.AUTHENTICATION_REQUIRED to MessageKey.STATUS_AUTHENTICATION_REQUIRED,
            DownloadFailureReason.SOURCE_TIMEOUT to MessageKey.STATUS_SOURCE_TIMEOUT,
            DownloadFailureReason.SOURCE_FAILED to MessageKey.STATUS_ERROR,
        )
        for ((reason, message) in categories) {
            val failure = DownloadFailure(reason, "Diagnostic details")
            coEvery { sources.inspect(any()) } throws failure
            val error = assertFailsWith<DownloadChoicePlanningException> { planner.plan(URL, BotLanguage.RU) }
            assertEquals(telegramMessages().text(BotLanguage.RU, message), telegramMessages().text(BotLanguage.RU, error.messageKey()))
            assertSame(failure, error.cause)
        }
    }

    @Test
    fun youtubeRequestFailuresDoNotMentionInstagram() = runTest {
        every { adapter.resolve(URL) } returns PlatformDownloadSpecs(resolved(OutputType.VIDEO), resolved(OutputType.AUDIO))
        val cases = mapOf(
            DownloadFailureReason.SOURCE_RATE_LIMITED to MessageKey.STATUS_SOURCE_RATE_LIMITED,
            DownloadFailureReason.SOURCE_REQUEST_FAILED to MessageKey.STATUS_SOURCE_REQUEST_FAILED,
        )
        for ((reason, key) in cases) {
            coEvery { sources.inspect(any()) } throws DownloadFailure(reason, "Private diagnostic")
            val error = assertFailsWith<DownloadChoicePlanningException> { planner.plan(URL, BotLanguage.RU) }
            assertEquals(telegramMessages().text(BotLanguage.RU, key), telegramMessages().text(BotLanguage.RU, error.messageKey()))
        }
    }

    private fun resolved(outputType: OutputType): SinglePlan {
        val preset = if (outputType == OutputType.AUDIO) "youtube_audio" else "youtube_h264_mobile_2gb"
        return SinglePlan(
            source = SourceRequest(
                SourceRef(DownloadPlatform.YOUTUBE, URL, URL),
                presetName = preset,
                extractor = ExtractorSettings(
                    formatSelector = if (outputType == OutputType.AUDIO) "ba" else "best",
                    extraArgs = if (outputType == OutputType.AUDIO) {
                        listOf("-x", "--audio-format", "mp3")
                    } else {
                        listOf("--merge-output-format", "mp4")
                    },
                ),
            ),
            cacheKey = "youtube:video:id:${outputType.dbValue}:$preset",
            outputType = outputType,
        )
    }

    private fun SinglePlan.withInstagramPlatform(): SinglePlan {
        val preset = if (outputType == OutputType.AUDIO) "instagram_audio" else "instagram_mobile_video"
        val instagram = source.copy(
            ref = source.ref.copy(platform = DownloadPlatform.INSTAGRAM),
            presetName = preset,
        )
        return copy(source = instagram)
    }

    private fun preparedPost(value: MediaMetadata): PreparedPostSource = object : PreparedPostSource {
        override val metadata = value
        override val options = if (value.contentType == MediaContentType.VIDEO) PostOptions.POST_AND_MEDIA else PostOptions.POST_ONLY
        override val post = SourcePost(listOf(SourcePostItem(if (value.contentType == MediaContentType.IMAGES) PostMediaKind.PHOTO else PostMediaKind.VIDEO, "0")), value.description, authorUsername = value.channel ?: value.uploader)
    }

    private fun prepared(metadata: MediaMetadata) = YtDlpPreparedSource(metadata)

    private fun videoFormat(
        id: String,
        height: Int,
        size: Long?,
        bitrate: Long = 2_000,
    ): MediaFormat {
        return format(
            id = id,
            height = height,
            size = size,
            vcodec = "avc1.640028",
            acodec = "none",
            tbr = bitrate,
        )
    }

    private fun audioFormat(id: String, size: Long?, bitrate: Long = 128): MediaFormat {
        return format(
            id = id,
            height = null,
            size = size,
            vcodec = "none",
            acodec = "mp4a.40.2",
            tbr = bitrate,
        )
    }

    private fun format(
        id: String,
        height: Int?,
        size: Long?,
        vcodec: String,
        acodec: String,
        tbr: Long,
    ): MediaFormat {
        return MediaFormat(
            formatId = id,
            ext = if (height == null) "m4a" else "mp4",
            height = height,
            fps = if (height == null) null else BigDecimal.valueOf(30),
            filesize = size,
            filesizeApprox = null,
            vcodec = vcodec,
            acodec = acodec,
            tbr = BigDecimal.valueOf(tbr),
            vbr = null,
            abr = if (height == null) BigDecimal.valueOf(tbr) else null,
        )
    }

    private fun metadata(formats: List<MediaFormat>): MediaMetadata {
        return MediaMetadata(
            title = "Title",
            thumbnail = "https://i.ytimg.com/vi/id/maxresdefault.jpg",
            duration = BigDecimal.valueOf(120),
            width = null,
            height = null,
            filesize = null,
            filesizeApprox = null,
            track = null,
            artist = null,
            uploader = "Uploader",
            channel = "Channel",
            requestedFormats = null,
            formats = formats,
        )
    }

    private companion object {
        private const val URL = "https://www.youtube.com/watch?v=id"
    }
}
