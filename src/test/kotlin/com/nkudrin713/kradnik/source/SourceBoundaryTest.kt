package com.nkudrin713.kradnik.source

import com.nkudrin713.kradnik.choice.DownloadChoiceOptionSnapshot
import com.nkudrin713.kradnik.choice.MediaChoiceBuilder
import com.nkudrin713.kradnik.choice.PlaylistChoicePlanner
import com.nkudrin713.kradnik.download.AudioDownloader
import com.nkudrin713.kradnik.download.AudioUploadPlanner
import com.nkudrin713.kradnik.download.DownloadFailure
import com.nkudrin713.kradnik.download.DownloadFailureReason
import com.nkudrin713.kradnik.download.DownloadPreflightService
import com.nkudrin713.kradnik.download.DownloadRejectedException
import com.nkudrin713.kradnik.download.DownloadedFile
import com.nkudrin713.kradnik.download.JobProgress
import com.nkudrin713.kradnik.download.MediaArtifact
import com.nkudrin713.kradnik.download.OutputType
import com.nkudrin713.kradnik.download.PlaylistAudioEntry
import com.nkudrin713.kradnik.download.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.PlaylistItemFailure
import com.nkudrin713.kradnik.download.PlaylistPlan
import com.nkudrin713.kradnik.download.PlaylistWorkspaceBudget
import com.nkudrin713.kradnik.download.PostHandler
import com.nkudrin713.kradnik.download.PostMediaKind
import com.nkudrin713.kradnik.download.SingleMediaDownloader
import com.nkudrin713.kradnik.download.SinglePlan
import com.nkudrin713.kradnik.download.TelegramUploadLimits
import com.nkudrin713.kradnik.download.playlist.AudioMessagesPlaylistWorkflow
import com.nkudrin713.kradnik.download.playlist.PlaylistEmptyException
import com.nkudrin713.kradnik.download.playlist.PlaylistZipBuilder
import com.nkudrin713.kradnik.download.playlist.ZipPlaylistWorkflow
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.queue.CreateDownloadJobCommand
import com.nkudrin713.kradnik.queue.DownloadJob
import com.nkudrin713.kradnik.queue.DownloadJobService
import com.nkudrin713.kradnik.queue.DownloadJobStatus
import com.nkudrin713.kradnik.queue.JobClaim
import com.nkudrin713.kradnik.queue.JobRecipient
import com.nkudrin713.kradnik.queue.JobStore
import com.nkudrin713.kradnik.queue.worker.DownloadJobProcessor
import com.nkudrin713.kradnik.queue.worker.JobExecutor
import com.nkudrin713.kradnik.queue.worker.JobLifecycle
import com.nkudrin713.kradnik.queue.worker.PlaylistJobProcessor
import com.nkudrin713.kradnik.telegram.PlaylistTrack
import com.nkudrin713.kradnik.telegram.sender.DeliveryContext
import com.nkudrin713.kradnik.telegram.sender.TelegramFileSender
import com.nkudrin713.kradnik.telegram.sender.TelegramJobProgress
import com.nkudrin713.kradnik.telegram.sender.TelegramPlaylistSender
import com.nkudrin713.kradnik.telegram.telegramMessages
import com.nkudrin713.kradnik.workspace.WorkDirCleaner
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SourceBoundaryTest {
    @Test
    fun customPostRunsThroughTheJobScenarioWithAnOpaqueDeliveryReceipt(@TempDir directory: Path) = runTest {
        val source = FixturePostSource()
        val engine = SourceRegistry(listOf(source))
        val limits = TelegramUploadLimits(100)
        val media = SingleMediaDownloader(engine, mockk(), mockk(), mockk(), mockk(), PostHandler(engine, DownloadPreflightService(AudioUploadPlanner(limits), limits), mockk()))
        val store = mockk<JobStore>()
        every { store.insert(any()) } answers { firstArg<CreateDownloadJobCommand>().let { DownloadJob(id = 41, spec = it.spec, recipient = it.recipient) } }
        every { store.complete(JobClaim(41, null), "custom-post-receipt") } returns true
        val jobs = DownloadJobService(store)
        val selected = source.select(source.spec, MediaSelection.Post("Text"))
        val job = requireNotNull(jobs.createJob(CreateDownloadJobCommand(recipient = JobRecipient(1, 2), spec = selected)))
        val notifications = mockk<TelegramJobProgress>(relaxed = true)
        every { notifications.forJob(job) } returns JobProgress {}
        val cache = mockk<JobStore> { every { find(any()) } returns null }
        var content = emptyList<String>()
        val delivery = mockk<TelegramFileSender>()
        coEvery { delivery.send(any(), any()) } coAnswers {
            val artifact = secondArg<MediaArtifact.Post>()
            assertEquals("Text", artifact.text)
            content = artifact.items.map { Files.readString(it.file) }
            "custom-post-receipt"
        }

        every { store.statusOf(41) } returns DownloadJobStatus.PROCESSING
        val single = DownloadJobProcessor(media, cache, delivery, engine, telegramMessages())
        JobExecutor(single, mockk(), JobLifecycle(store, notifications, engine), WorkDirCleaner(directory.toString())).process(job)

        assertEquals(listOf("first", "second", "first"), content)
        verify(exactly = 1) { store.complete(JobClaim(41, null), "custom-post-receipt") }
        verify(exactly = 1) { notifications.completed(job) }
        assertTrue(!Files.exists(directory.resolve("41")))
    }

    @ParameterizedTest
    @EnumSource(PlaylistDeliveryMode::class)
    fun customPlaylistRunsBothDeliveryModesWithoutTelegramOrJpa(mode: PlaylistDeliveryMode, @TempDir directory: Path) = runBlocking {
        val source = FixtureSource()
        val engine = SourceRegistry(listOf(source))
        val initial = source.playlist("https://fixture.test/list", "320K")
        val selected = initial.copy(deliveryMode = mode, entries = initial.entries + initial.entries.single().copy(position = 2))
        val store = mockk<JobStore>()
        every { store.insert(any()) } answers {
            firstArg<CreateDownloadJobCommand>().let {
                DownloadJob(id = 42, spec = it.spec, recipient = it.recipient, status = DownloadJobStatus.PROCESSING)
            }
        }
        val jobs = DownloadJobService(store)
        val job = requireNotNull(jobs.createJob(CreateDownloadJobCommand(recipient = JobRecipient(1, 2), spec = selected)))
        every { store.statusOf(42) } returns DownloadJobStatus.PROCESSING
        every { store.savePlaylistResult(JobClaim(42, null), any()) } returns true
        every { store.savePlaylistFailures(JobClaim(42, null), any()) } returns true
        every { store.confirmPlaylistBatch(JobClaim(42, null), setOf(1, 2)) } returns true
        every { store.complete(JobClaim(42, null), "custom-playlist-receipt") } returns true
        val notifications = mockk<TelegramJobProgress>(relaxed = true)
        every { notifications.forJob(job) } returns JobProgress {}
        val delivery = mockk<TelegramPlaylistSender>()
        coEvery { delivery.checkStorage() } returns Unit
        coEvery { delivery.stagePlaylistAudio(any(), any()) } answers { "staged-${secondArg<PlaylistAudioEntry>().position}" }
        coEvery { delivery.sendAudioBatch(any(), any()) } answers {
            assertEquals(listOf(1, 2), secondArg<List<PlaylistTrack>>().map { it.position })
            listOf("first", "second")
        }
        every { delivery.playlistReceipt(2) } returns "custom-playlist-receipt"
        coEvery { delivery.sendArchive(any(), any()) } answers {
            assertTrue(Files.isRegularFile(secondArg<Path>()))
            "custom-playlist-receipt"
        }
        every { store.findAudio(any(), any()) } returns emptyMap()
        val limits = TelegramUploadLimits(10_000)
        val cleaner = WorkDirCleaner(directory.toString())
        val downloader = AudioDownloader(engine, limits)
        val processor = PlaylistJobProcessor(
            AudioMessagesPlaylistWorkflow(store, downloader, delivery, cleaner),
            ZipPlaylistWorkflow(store, downloader, PlaylistZipBuilder(), delivery, limits, cleaner, PlaylistWorkspaceBudget(limits)),
        )

        JobExecutor(mockk(), processor, JobLifecycle(store, notifications, engine), cleaner).process(job)

        assertTrue(source.downloaded)
        verify(exactly = 1) { store.complete(JobClaim(42, null), "custom-playlist-receipt") }
        coVerify(exactly = if (mode == PlaylistDeliveryMode.AUDIO_MESSAGES) 1 else 0) { delivery.sendAudioBatch(any(), any()) }
        coVerify(exactly = if (mode == PlaylistDeliveryMode.ZIP) 1 else 0) { delivery.sendArchive(any(), any()) }
        assertTrue(!Files.exists(directory.resolve("42")))
    }

    @Test
    fun customSourceSuppliesTypedItemFailureWithoutEnglishDiagnostics(@TempDir directory: Path) = runBlocking {
        val source = FixtureSource().apply {
            failure = DownloadFailure(DownloadFailureReason.SOURCE_UNAVAILABLE, "Произвольная диагностика", playlistFailure = PlaylistItemFailure.PRIVATE)
        }
        val store = mockk<JobStore>()
        every { store.insert(any()) } answers {
            firstArg<CreateDownloadJobCommand>().let {
                DownloadJob(id = 43, spec = it.spec, recipient = it.recipient, status = DownloadJobStatus.PROCESSING)
            }
        }
        val jobs = DownloadJobService(store)
        val job = requireNotNull(jobs.createJob(CreateDownloadJobCommand(recipient = JobRecipient(1, 2), spec = source.playlist("https://fixture.test/list", "320K"))))
        every { store.statusOf(43) } returns DownloadJobStatus.PROCESSING
        every { store.savePlaylistResult(JobClaim(43, null), any()) } returns true
        val delivery = mockk<TelegramPlaylistSender> { coEvery { checkStorage() } returns Unit }
        every { store.findAudio(any(), any()) } returns emptyMap()
        val limits = TelegramUploadLimits(10_000)
        val cleaner = WorkDirCleaner(directory.toString())
        val root = cleaner.create(43)
        val workflow = AudioMessagesPlaylistWorkflow(store, AudioDownloader(SourceRegistry(listOf(source)), limits), delivery, cleaner)

        val failure = assertFailsWith<PlaylistEmptyException> {
            workflow.run(JobClaim(43, null), job.playlistPlan(), job.playlistResults, DeliveryContext.Chat(job.recipient.chatId, job.recipient.requestMessageId), root) {}
        }

        assertEquals(PlaylistItemFailure.PRIVATE, failure.failures.single().failure)
        assertEquals("Произвольная диагностика", failure.failures.single().error)
        assertTrue(!Files.exists(root.resolve("1")))
        coVerify(exactly = 0) { delivery.stagePlaylistAudio(any(), any()) }
    }

    @Test
    fun adaptersOwnSettingsForOriginalPostsAndCollections() {
        val source = FixturePostSource()
        val messages = telegramMessages()
        val limits = TelegramUploadLimits(100)
        val choices = MediaChoiceBuilder(AudioUploadPlanner(limits), limits, messages, SourceRegistry(listOf(source)))

        fun option(actions: PostOptions): DownloadChoiceOptionSnapshot {
            val prepared = object : PreparedPostSource by source.prepared {
                override val options = actions
            }
            return choices.options(source.resolve("unused"), prepared, BotLanguage.EN).single()
        }
        val original = option(PostOptions.VIDEO_ONLY)
        val post = option(PostOptions.POST_ONLY)
        val collection = option(PostOptions.VIDEO_COLLECTION)

        assertEquals(listOf(MediaSelection.OriginalVideo, MediaSelection.Post("Text"), MediaSelection.VideoCollection), source.selections)
        assertEquals(listOf("native-original", "native-post", "native-collection"), listOf(original, post, collection).map { it.spec.source.presetName })
        assertEquals("fixture:choice:post:native-post", post.spec.cacheKey)
        assertEquals("Text", (post.spec as SinglePlan).postText)
    }

    @Test
    fun httpPostUsesCommonPreparationOrderingAndFileLimits(@TempDir directory: Path) = runTest {
        val source = FixturePostSource()
        val engine = SourceRegistry(listOf(source))
        val limits = TelegramUploadLimits(100)
        val handler = PostHandler(engine, DownloadPreflightService(AudioUploadPlanner(limits), limits), mockk())
        val spec = source.select(source.spec, MediaSelection.Post("Text"))

        val artifact = handler.produce(spec, directory, 1) {} as MediaArtifact.Post

        assertEquals("Text", artifact.text)
        assertEquals(listOf("first", "second", "first"), artifact.items.map { Files.readString(it.file) })
        assertEquals(listOf("first", "second", "first"), source.downloadedReferences)

        source.downloadedReferences.clear()
        val smallLimits = TelegramUploadLimits(10)
        val limitedHandler = PostHandler(engine, DownloadPreflightService(AudioUploadPlanner(smallLimits), smallLimits), mockk())
        assertFailsWith<DownloadRejectedException> {
            limitedHandler.produce(spec, directory.resolve("limited"), 2) {}
        }
        assertEquals(listOf("first", "second"), source.downloadedReferences)
    }

    @Test
    fun anotherSourceUsesCommonPlaylistPlanningAndFileLimits(@TempDir directory: Path) = runTest {
        val source = FixtureSource()
        val sources = SourceRegistry(listOf(source))
        val plan = assertNotNull(PlaylistChoicePlanner(telegramMessages()).planOrNull(source, "https://fixture.test/list", BotLanguage.EN))
        assertEquals(listOf("playlist_all", "playlist_all_zip"), plan.options.map { it.key })
        assertEquals("fixture-list:playlist_all", plan.options.first().spec.cacheKey)
        assertEquals(DownloadPlatform.VK, plan.options.first().spec.source.ref.platform)
        assertEquals("320K", source.quality)
        val entry = (plan.options.first().spec as PlaylistPlan).entries.single()
        val downloader = AudioDownloader(sources, TelegramUploadLimits(10))
        assertEquals("fixture:item", downloader.cacheKey(entry, plan.options.first().spec.source))
        assertEquals(3, downloader.download(entry, directory, plan.options.first().spec.source).sizeBytes)
        assertTrue(source.downloaded)
    }

    @Test
    fun standaloneVideoDoesNotRequirePostOrPlaylistSupport(@TempDir directory: Path) = runTest {
        val platform = DownloadPlatform.VK
        val source = mockk<SourceAdapter>()
        every { source.platform } returns platform
        val request = SourceRequest(SourceRef(platform, "https://fixture.test/video", "https://fixture.test/video"), "native")
        val prepared = mockk<PreparedSource>()
        val file = DownloadedFile(directory.resolve("video.mp4"), 10)
        val plan = SinglePlan(request, OutputType.VIDEO, "key")
        coEvery { source.prepare(plan) } returns prepared
        coEvery { source.download(plan, prepared, directory) } returns file

        val sources = SourceRegistry(listOf(source))
        assertEquals(file, sources.download(plan, sources.prepare(plan), directory))
        coVerify(exactly = 1) { source.prepare(plan) }
    }

    @Test
    fun postOnlySourceRejectsStandaloneDownloads(@TempDir directory: Path) = runTest {
        val source = FixturePostSource()
        val sources = SourceRegistry(listOf(source))
        val failure = assertFailsWith<DownloadFailure> {
            sources.download(source.spec, source.prepared, directory)
        }
        assertEquals(DownloadFailureReason.METADATA_UNAVAILABLE, failure.reason)
        assertTrue(source.downloadedReferences.isEmpty())
    }

    @Test
    fun playlistOnlySourceRejectsMediaResolutionBeforePreparation() {
        val source = FixtureSource()
        val sources = SourceRegistry(listOf(source))
        assertFailsWith<UnsupportedPlatformException> { sources.resolve("https://fixture.test/list") }
        assertTrue(!source.downloaded)
    }

    @Test
    fun duplicateRegistrationFailsInsteadOfReplacingAnAdapter() {
        val source = FixtureSource()
        assertFailsWith<IllegalArgumentException> { SourceRegistry(listOf(source, source)) }
    }

    private class FixturePostSource : PostSourceAdapter {
        override val platform = DownloadPlatform.VK
        val spec = SinglePlan(
            source = SourceRequest(
                SourceRef(platform, "https://fixture.test/post", "https://fixture.test/post"),
                "native",
            ),
            cacheKey = "fixture",
            outputType = OutputType.VIDEO,
        )
        val selections = mutableListOf<MediaSelection>()
        val downloadedReferences = mutableListOf<String>()
        val prepared = object : PreparedPostSource {
            override val metadata = MediaMetadata(contentType = MediaContentType.CAROUSEL)
            override val post = SourcePost(listOf("first", "second", "first").map { SourcePostItem(PostMediaKind.PHOTO, it) }, "Text")
        }
        override fun supports(url: String): Boolean = url.startsWith("https://fixture.test/")
        override fun resolve(url: String): PlatformDownloadSpecs = PlatformDownloadSpecs(spec)
        override fun select(spec: SinglePlan, selection: MediaSelection): SinglePlan {
            selections += selection
            return when (selection) {
                MediaSelection.OriginalVideo -> spec.copy(source = spec.source.copy(presetName = "native-original"))

                is MediaSelection.Post -> spec.copy(
                    source = spec.source.copy(presetName = "native-post"),
                    outputType = OutputType.POST,
                    postText = selection.text,
                )

                MediaSelection.VideoCollection -> spec.copy(source = spec.source.copy(presetName = "native-collection"), outputType = OutputType.POST)

                else -> error("Unsupported fixture selection")
            }
        }
        override suspend fun inspect(request: SourceRequest): PreparedSource = prepared
        override suspend fun download(plan: SinglePlan, prepared: PreparedSource, directory: Path): DownloadedFile = throw DownloadFailure(DownloadFailureReason.METADATA_UNAVAILABLE, "Post requires item downloads")

        override suspend fun downloadPostItem(request: SourceRequest, prepared: PreparedPostSource, index: Int, directory: Path): DownloadedFile {
            val reference = prepared.post.items[index].reference
            downloadedReferences += reference
            return withContext(Dispatchers.IO) {
                val file = Files.writeString(directory.resolve("photo.jpg"), reference)
                DownloadedFile(file, Files.size(file))
            }
        }
    }

    private class FixtureSource : PlaylistSourceAdapter {
        override val platform = DownloadPlatform.VK
        var quality: String? = null
        var downloaded = false
        var failure: DownloadFailure? = null
        override fun supports(url: String): Boolean = url.startsWith("https://fixture.test/")
        override fun resolve(url: String): PlatformDownloadSpecs = throw UnsupportedPlatformException("Playlist only")
        override suspend fun inspect(request: SourceRequest): PreparedSource = error("Playlist only")
        override suspend fun download(plan: SinglePlan, prepared: PreparedSource, directory: Path): DownloadedFile = error("Playlist only")
        override suspend fun playlist(url: String, audioQuality: String): PlaylistPlan {
            quality = audioQuality
            return PlaylistPlan(
                source = SourceRequest(SourceRef(platform, url, url), "fixture"),
                cacheKey = "fixture-list",
                entries = listOf(PlaylistAudioEntry(1, "item", "https://fixture.test/item", "Title", 60, platform)),
            )
        }
        override fun playlistItemUrl(entry: PlaylistAudioEntry): String = entry.url
        override fun playlistItemCacheKey(entry: PlaylistAudioEntry, source: SourceRequest): String = "fixture:${entry.sourceId}"
        override suspend fun downloadPlaylistItem(entry: PlaylistAudioEntry, directory: Path, source: SourceRequest): DownloadedFile {
            assertEquals("fixture", source.presetName)
            assertEquals(null, source.extractor)
            failure?.let { throw it }
            downloaded = true
            return withContext(Dispatchers.IO) {
                val file = Files.write(directory.resolve("audio.bin"), byteArrayOf(1, 2, 3))
                DownloadedFile(file, Files.size(file))
            }
        }
    }
}
