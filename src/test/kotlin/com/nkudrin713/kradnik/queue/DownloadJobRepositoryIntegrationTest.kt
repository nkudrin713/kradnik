package com.nkudrin713.kradnik.queue

import com.nkudrin713.kradnik.admin.AdminQueries
import com.nkudrin713.kradnik.admin.AdminStatistics
import com.nkudrin713.kradnik.admin.AdminStatisticsStore
import com.nkudrin713.kradnik.admin.ErrorMinute
import com.nkudrin713.kradnik.admin.HistoryPoint
import com.nkudrin713.kradnik.admin.MemoryPoint
import com.nkudrin713.kradnik.choice.CreateDownloadChoiceSessionCommand
import com.nkudrin713.kradnik.choice.DownloadChoiceOptionSnapshot
import com.nkudrin713.kradnik.choice.DownloadChoiceSelection
import com.nkudrin713.kradnik.choice.DownloadChoiceService
import com.nkudrin713.kradnik.choice.DownloadChoiceSession
import com.nkudrin713.kradnik.choice.DownloadChoiceSessionEntity
import com.nkudrin713.kradnik.choice.DownloadChoiceSessionRepository
import com.nkudrin713.kradnik.choice.DownloadMode
import com.nkudrin713.kradnik.choice.SelectDownloadChoiceCommand
import com.nkudrin713.kradnik.download.DownloadPlan
import com.nkudrin713.kradnik.download.DownloadWorkloadType
import com.nkudrin713.kradnik.download.OutputType
import com.nkudrin713.kradnik.download.PlaylistAudioEntry
import com.nkudrin713.kradnik.download.PlaylistAudioResult
import com.nkudrin713.kradnik.download.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.PlaylistItemFailure
import com.nkudrin713.kradnik.download.PlaylistPlan
import com.nkudrin713.kradnik.download.SinglePlan
import com.nkudrin713.kradnik.download.testSpec
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.observability.RuntimeError
import com.nkudrin713.kradnik.source.DownloadPlatform
import com.nkudrin713.kradnik.source.ExtractorSettings
import com.nkudrin713.kradnik.source.MediaHttpException
import com.nkudrin713.kradnik.source.MediaSelection
import com.nkudrin713.kradnik.source.PlatformAvailability
import com.nkudrin713.kradnik.source.SourceRef
import com.nkudrin713.kradnik.source.SourceRequest
import com.nkudrin713.kradnik.source.SourceThrottle
import com.nkudrin713.kradnik.source.testSourceRegistry
import com.nkudrin713.kradnik.telegram.MessageAddress
import com.nkudrin713.kradnik.telegram.TelegramUserPreference
import com.nkudrin713.kradnik.telegram.TelegramUserPreferenceRepository
import com.nkudrin713.kradnik.telegram.telegramMessages
import jakarta.persistence.EntityManagerFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.hibernate.SessionFactory
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.postgresql.PGConnection
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.persistence.autoconfigure.EntityScan
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.data.jpa.repository.NativeQuery
import org.springframework.data.jpa.repository.config.EnableJpaRepositories
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.TestPropertySource
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.sql.Connection
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Testcontainers(disabledWithoutDocker = true)
@SpringJUnitConfig(DownloadJobRepositoryTestApplication::class)
@TestPropertySource(properties = ["spring.jpa.hibernate.ddl-auto=validate", "spring.jpa.properties.hibernate.generate_statistics=true"])
class DownloadJobRepositoryIntegrationTest @Autowired constructor(
    private val repository: DownloadJobRepository,
    private val entityManagerFactory: EntityManagerFactory,
    private val choiceSessionRepository: DownloadChoiceSessionRepository,
    private val jdbcTemplate: JdbcTemplate,
    private val downloadJobService: DownloadJobService,
    private val sessions: DownloadChoiceService,
    private val jobStore: JobStore,
    private val preferenceRepository: TelegramUserPreferenceRepository,
    transactionManager: PlatformTransactionManager,
) {
    private val transactionTemplate = TransactionTemplate(transactionManager)

    @BeforeEach
    fun cleanDatabase() {
        choiceSessionRepository.deleteAll()
        repository.deleteAll()
        preferenceRepository.deleteAll()
        jdbcTemplate.execute("TRUNCATE source_limits, source_permits, admin_error_minutes, admin_queue_minutes, admin_memory_minutes")
    }

    @Test
    fun persistsThreadsVideoAlbumWithTheMigratedPlatformConstraint() {
        val saved = persistJob(
            job("threads-album") {
                copy(
                    source = source.copy(
                        ref = source.ref.copy(
                            platform = DownloadPlatform.THREADS,
                            originalUrl = "https://www.threads.com/t/POST/",
                            normalizedUrl = "https://www.threads.com/t/POST/",
                        ),
                        presetName = "threads_videos",
                    ),
                    outputType = OutputType.POST,
                )
            },
        )
        assertEquals(DownloadPlatform.THREADS, repository.findById(saved.id).orElseThrow().platform)
        assertEquals("threads", jdbcTemplate.queryForObject("SELECT platform FROM download_jobs WHERE id = ?", String::class.java, saved.id))
    }

    @Test
    fun rolledBackCompletionLeavesTheJobAvailableForAnotherAttempt() {
        persistJob(job("rollback"))
        val claim = claimNextJob().claim
        val jobId = claim.id
        transactionTemplate.executeWithoutResult { transaction ->
            assertTrue(jobStore.complete(claim, "first"))
            assertEquals(DownloadJobStatus.COMPLETED, jobStore.statusOf(jobId))
            transaction.setRollbackOnly()
        }

        assertEquals(DownloadJobStatus.PROCESSING, jobStore.statusOf(jobId))
        assertTrue(jobStore.complete(claim, "second"))
        assertEquals("second", repository.findById(jobId).orElseThrow().telegramFileId)
    }

    @Test
    fun databaseRetryStartsAFreshTransactionAfterRollback() = runTest {
        persistJob(job("retry-transaction"))
        val claim = claimNextJob().claim
        val jobId = claim.id
        val attempts = mutableListOf<Long>()

        retryJobDatabaseOperation {
            transactionTemplate.executeWithoutResult {
                attempts += requireNotNull(jdbcTemplate.queryForObject("SELECT txid_current()", Long::class.java))
                assertEquals(DownloadJobStatus.PROCESSING, jobStore.statusOf(jobId))
                assertTrue(jobStore.complete(claim, "receipt"))
                if (attempts.size == 1) throw java.sql.SQLTransientConnectionException("simulated rollback")
            }
        }

        assertEquals(2, attempts.size)
        assertNotEquals(attempts.first(), attempts.last())
        assertEquals("receipt", repository.findById(jobId).orElseThrow().telegramFileId)
    }

    @Test
    fun storesDiagnosticWithNulAndTruncatedEmoji() {
        persistJob(job("unsafe-diagnostic"))
        val claimed = claimNextJob()
        val prefix = "x".repeat(998)
        assertTrue(jobStore.fail(claimed.claim, prefix + "\u0000😀"))
        val failed = repository.findById(claimed.id).orElseThrow()
        assertEquals(DownloadJobStatus.FAILED, failed.status)
        assertEquals(prefix + "\uFFFD", failed.errorMessage)
    }

    @Test
    fun boundsFailureDiagnosticsAndRejectsTerminalUpdates() {
        persistJob(job("diagnostic"))
        val claimed = claimNextJob()
        assertTrue(jobStore.fail(claimed.claim, "x".repeat(2000)))
        assertTrue(!jobStore.complete(claimed.claim, "file"))
        val failed = repository.findById(claimed.id).orElseThrow()
        assertEquals(DownloadJobStatus.FAILED, failed.status)
        assertEquals("x".repeat(1000), failed.errorMessage)
    }

    @Test
    fun statusChecksIgnorePlaylistPayloadsAndHandleMissingJobs() {
        val saved = persistJob(job("status"))
        jdbcTemplate.update("UPDATE download_jobs SET playlist_results_json = ? WHERE id = ?", "invalid-json", saved.id)
        try {
            assertEquals(DownloadJobStatus.QUEUED, jobStore.statusOf(saved.id))
        } finally {
            jdbcTemplate.update("UPDATE download_jobs SET playlist_results_json = ? WHERE id = ?", "[]", saved.id)
        }
        assertNull(jobStore.statusOf(-1))
        assertNull(jobStore.findById(-1))
    }

    @Test
    fun persistsRetryLinkAndReadsOnlyQueuedJobsInStableOrder() {
        val token = persistSession(
            DownloadChoiceSession(telegramUserId = 10, telegramChatId = 20, telegramMenuMessageId = 30, retryUrl = "https://youtu.be/original"),
        ).token
        assertEquals("https://youtu.be/original", choiceSessionRepository.findById(token).orElseThrow().retryUrl)
        val first = persistJob(job("first-queued"))
        val second = persistJob(job("second-queued"))
        persistJob(job("finished").apply { status = DownloadJobStatus.FAILED })
        assertEquals(listOf(first.id, second.id), jobStore.queuedJobs().map { it.id })
    }

    @Test
    fun sessionSelectionAndReleasePersistAcrossTransactionsWithoutManagedEntities() {
        val saved = persistSession(
            DownloadChoiceSession(telegramUserId = 10, telegramChatId = 20, telegramMenuMessageId = 30, retryUrl = "https://youtu.be/original"),
        )
        val command = SelectDownloadChoiceCommand(saved.token, "repeat", 10, MessageAddress.Chat(20, 30), 1000)
        val retry = sessions.select(command) as DownloadChoiceSelection.Retry
        assertNotNull(choiceSessionRepository.findById(saved.token).orElseThrow().selectedAt)
        assertEquals(DownloadChoiceSelection.AlreadySelected, sessions.select(command))
        sessions.releaseRetry(retry)
        assertNotNull(retry.session.selectedAt)
        assertNull(choiceSessionRepository.findById(saved.token).orElseThrow().selectedAt)
        assertTrue(sessions.select(command) is DownloadChoiceSelection.Retry)
    }

    private fun previewChoice(): DownloadChoiceSelection.Ready {
        val option = DownloadChoiceOptionSnapshot("video", "Video", null, false, true, null, job("selection").apply { id = 1 }.toJob().spec)
        val saved = persistSession(
            DownloadChoiceSession(
                telegramUserId = 10,
                telegramChatId = 20,
                telegramUpdateId = 40,
                telegramRequestMessageId = 50,
                telegramMenuMessageId = 30,
                language = BotLanguage.RU,
                options = listOf(option),
                cleanupAfter = Instant.now().plusSeconds(60),
            ),
        )
        return sessions.select(SelectDownloadChoiceCommand(saved.token, option.key, 10, MessageAddress.Chat(20, 30), 1000)) as DownloadChoiceSelection.Ready
    }

    @Test
    fun competingChoicesCommitOneJobAndOnlyConsumeTheWinningMenu() {
        val ready = previewChoice()
        val other = previewChoice()
        val executor = Executors.newFixedThreadPool(2)
        val results = try {
            executor.invokeAll((1..2).map { id -> Callable { sessions.enqueue(ready, MessageAddress.Chat(20, id)) } }).map { it.get() }
        } finally {
            executor.shutdownNow()
        }
        val created = results.filterNotNull().single()
        assertEquals(JobRecipient(10, 20, 50, BotLanguage.RU), created.recipient)
        assertEquals(40, created.telegramUpdateId)
        assertEquals(DownloadChoiceSelection.AlreadySelected, sessions.select(ready.command))
        assertNull(sessions.enqueue(other, MessageAddress.Chat(20, 3)))
        assertNull(choiceSessionRepository.findById(other.session.token).orElseThrow().selectedAt)
        assertEquals(1L, repository.count())
    }

    @Test
    fun rollbackRestoresBothMenuAndUpdateForAnotherAttempt() {
        val ready = previewChoice()
        transactionTemplate.executeWithoutResult {
            assertNotNull(sessions.enqueue(ready, MessageAddress.Chat(20, 1)))
            assertEquals(DownloadChoiceSelection.AlreadySelected, sessions.select(ready.command))
            it.setRollbackOnly()
        }
        assertEquals(0L, repository.count())
        assertNull(choiceSessionRepository.findById(ready.session.token).orElseThrow().selectedAt)
        assertNotNull(sessions.enqueue(ready, MessageAddress.Chat(20, 2)))
    }

    @Test
    fun restoresRecipientAndStatusAddressAfterReload() {
        val recipient = JobRecipient(1, 2, 3, BotLanguage.RU)
        listOf(MessageAddress.Chat(2, 4), MessageAddress.Inline("inline"), null).forEachIndexed { index, address ->
            val command = CreateDownloadJobCommand(spec = testSpec(), recipient = recipient, statusAddress = address, telegramUpdateId = 100 + index)
            val saved = requireNotNull(downloadJobService.createJob(command))
            assertTrue(saved.id > 0)
            assertEquals(DownloadJobStatus.QUEUED, saved.status)
            val loaded = requireNotNull(jobStore.findById(saved.id))
            assertEquals(recipient, loaded.recipient)
            assertEquals(address, loaded.statusAddress)
            assertEquals(100 + index, loaded.telegramUpdateId)
        }
    }

    @Test
    fun storedTransitionsDoNotMutateAnEarlierJobSnapshot() {
        val saved = persistJob(job("snapshot"))
        transactionTemplate.executeWithoutResult {
            val snapshot = requireNotNull(jobStore.findById(saved.id))
            assertEquals(saved.spec, snapshot.spec)
            assertTrue(jobStore.cancelByUser(saved.id, saved.recipient.userId))
            assertEquals(DownloadJobStatus.QUEUED, snapshot.status)
        }
        val stored = repository.findById(saved.id).orElseThrow()
        assertEquals(saved.spec.source.requireExtractor().formatSelector, stored.selectedFormat)
        assertEquals(DownloadJobStatus.CANCELLED_BY_USER, stored.status)
    }

    @Test
    fun normalizesLegacyPlaylistReasonsOnReadWithoutRewritingTheSavedData() {
        val source = persistJob(
            job("legacy-reasons") {
                PlaylistPlan(
                    source = source,
                    entries = (1..3).map { PlaylistAudioEntry(it, "id-$it", "https://youtu.be/id-$it", "Track $it", 60) },
                    cacheKey = cacheKey,
                )
            }.apply {
                status = DownloadJobStatus.COMPLETED
            },
        )
        val original = """
            [
              {"position":1,"error":"Private video. Sign in","failure":"SOURCE"},
              {"position":2,"error":"Connection reset by peer","failure":"SOURCE"},
              {"position":3,"error":"Not available in your country","failure":"UNAVAILABLE"}
            ]
        """.trimIndent()
        jdbcTemplate.update("UPDATE download_jobs SET playlist_results_json = ? WHERE id = ?", original, source.id)
        val restored = requireNotNull(jobStore.findById(source.id))
        assertEquals(listOf(PlaylistItemFailure.PRIVATE, PlaylistItemFailure.NETWORK, PlaylistItemFailure.GEO_BLOCKED), restored.playlistResults.map { it.failure })
        assertEquals(original, jdbcTemplate.queryForObject("SELECT playlist_results_json FROM download_jobs WHERE id = ?", String::class.java, source.id))

        val retry = requireNotNull(downloadJobService.createRetryJob(source.id, source.recipient.userId, source.recipient.chatId, 903, 50, PlaylistDeliveryMode.AUDIO_MESSAGES))
        assertEquals(listOf(2), retry.playlistPlan().entries.map { it.position })
    }

    @Test
    fun retryAfterRestartKeepsOnlyStagedTracksAndTemporaryFailures() {
        val positions = listOf(2, 5, 8, 11, 14)
        val source = persistJob(
            job("partial") { PlaylistPlan(source, cacheKey, positions.map { PlaylistAudioEntry(it, "same", "url", "Track", null) }) }.apply {
                status = DownloadJobStatus.PROCESSING
                playlistResults = listOf(
                    PlaylistAudioResult(2, "first"),
                    PlaylistAudioResult(5, "pending"),
                    PlaylistAudioResult(8, "last"),
                    PlaylistAudioResult(11, failure = PlaylistItemFailure.NETWORK),
                    PlaylistAudioResult(14, failure = PlaylistItemFailure.PRIVATE),
                )
            },
        )
        assertTrue(jobStore.confirmPlaylistBatch(source.claim, setOf(2, 8)))
        assertTrue(jobStore.confirmPlaylistBatch(source.claim, setOf(2, 8)))
        assertTrue(jobStore.fail(source.claim, "send failed"))
        assertTrue(!jobStore.confirmPlaylistBatch(source.claim, setOf(5)))
        val retry = requireNotNull(downloadJobService.createRetryJob(source.id, source.recipient.userId, source.recipient.chatId, 905, 51, PlaylistDeliveryMode.AUDIO_MESSAGES))
        val restored = requireNotNull(jobStore.findById(retry.id))
        assertEquals(listOf(5, 11), restored.playlistPlan().entries.map { it.position })
        assertEquals(listOf(PlaylistAudioResult(5, "pending")), restored.playlistResults)
    }

    @Test
    fun playlistCacheMatchesSavedEncodingAndOnlySuccessfulCompletedItems() {
        val entries = listOf(PlaylistAudioEntry(1, "video", "url", "Title", 60))
        val saved = persistJob(
            job("playlist-cache") {
                PlaylistPlan(
                    source = source.copy(
                        presetName = "youtube_playlist_audio_320",
                        extractor = ExtractorSettings(
                            formatSelector = "ba/bestaudio",
                            extraArgs = listOf("--audio-quality", "320K"),
                        ),
                    ),
                    entries = entries,
                    cacheKey = cacheKey,
                )
            }.apply {
                playlistResults = listOf(PlaylistAudioResult(1, "file-320"))
                status = DownloadJobStatus.COMPLETED
                completedAt = Instant.now()
            },
        )
        val cache = JobStore(repository)
        val source = saved.spec.source
        val keys = mapOf("video" to "key", "other-video" to "other-key")
        assertEquals(mapOf("video" to "file-320"), cache.findAudio(keys, source))
        val otherQuality = source.copy(extractor = ExtractorSettings("ba/bestaudio", listOf("--audio-quality", "96K")))
        assertEquals(emptyMap(), cache.findAudio(keys, otherQuality))
        assertEquals(emptyMap(), cache.findAudio(keys, source.copy(ref = source.ref.copy(platform = DownloadPlatform.VK))))
        repository.saveAndFlush(repository.findById(saved.id).orElseThrow().apply { status = DownloadJobStatus.FAILED })
        assertEquals(emptyMap(), cache.findAudio(keys, source))
    }

    @Test
    fun playlistFilesFollowCompletionAndPreserveOrderingAcrossRepeatedTracks() {
        val entries = listOf(2, 10).map { PlaylistAudioEntry(it, "clip", "url", "Title", 60) }
        fun playlist(key: String) = job(key) { PlaylistPlan(source, cacheKey, entries) }.apply {
            playlistResults = entries.map { PlaylistAudioResult(it.position, "$key-${it.position}") }
        }
        val older = persistJob(
            playlist("older").apply {
                status = DownloadJobStatus.COMPLETED
                completedAt = Instant.EPOCH
            },
        )
        val current = persistJob(playlist("current").apply { status = DownloadJobStatus.PROCESSING })
        fun cached() = jobStore.findAudio(mapOf("clip" to null), current.spec.source)["clip"]

        // The original JSON query sorted positions as text.
        assertEquals("older-10", cached())
        assertTrue(jobStore.complete(current.claim, "receipt"))
        assertEquals("current-10", cached())
        jdbcTemplate.update("UPDATE download_jobs SET completed_at = ? WHERE id = ?", Timestamp.from(Instant.EPOCH), current.id)
        assertEquals("current-10", cached())
        jdbcTemplate.update("UPDATE download_jobs SET playlist_delivery_mode = 'ZIP' WHERE id = ?", current.id)
        assertEquals("older-10", cached())
        repository.deleteById(older.id)
        assertNull(cached())
        assertEquals(0, jdbcTemplate.queryForObject("SELECT count(*) FROM playlist_audio_files", Int::class.java))
    }

    @Test
    fun audioCacheSharesTaggedTracksInBothDirectionsOnlyAtTheSelectedQuality() {
        val sources = testSourceRegistry()
        val base = requireNotNull(sources.resolve("https://youtu.be/clip").audio)
        val adapter = sources.media(base.platform)
        val playlist = sources.playlistSource(base.platform)
        val entry = PlaylistAudioEntry(1, "clip", "url", "Title", 60)
        val cache = JobStore(repository)
        fun match(quality: String) = requireNotNull(
            adapter.playlistAudioMatch(adapter.select(base, MediaSelection.Audio(quality)).copy(cacheKey = "${base.cacheKey}:audio:$quality")),
        )
        val track = match("128K")
        val key = requireNotNull(playlist.playlistItemCacheKey(entry, track.source))
        assertEquals("${base.cacheKey}:audio:128K", key)
        persistJob(
            job("list") { PlaylistPlan(track.source, cacheKey, listOf(entry)) }.apply {
                playlistResults = listOf(PlaylistAudioResult(1, "from-list"))
                status = DownloadJobStatus.COMPLETED
                completedAt = Instant.now()
            },
        )
        assertEquals("from-list", cache.findAudio(mapOf(track.sourceId to key), track.source)["clip"])
        persistJob(
            job(key) { adapter.select(base, MediaSelection.Audio("128K")).copy(cacheKey = key) }.apply {
                status = DownloadJobStatus.COMPLETED
                completedAt = Instant.now()
                telegramFileId = "from-single"
            },
        )
        assertEquals("from-single", cache.findAudio(mapOf(entry.sourceId to key), track.source)["clip"])
        val lower = match("96K")
        assertEquals(emptyMap(), cache.findAudio(mapOf("clip" to playlist.playlistItemCacheKey(entry, lower.source)), lower.source))
    }

    @Test
    fun completionPublishesOnlyTheActualAudioQuality() {
        val saved = persistJob(job("track:audio:128K") { copy(outputType = OutputType.AUDIO) }.apply { status = DownloadJobStatus.PROCESSING })
        assertTrue(jobStore.complete(saved.claim, "audio", "track:audio:64K"))
        assertNull(repository.findCachedReceipt("track:audio:128K", "youtube", "audio", "format"))
        assertEquals("audio", repository.findCachedReceipt("track:audio:64K", "youtube", "audio", "format"))
        assertTrue(!jobStore.complete(saved.claim, "late", "track:audio:128K"))
        assertNull(repository.findCachedReceipt("track:audio:128K", "youtube", "audio", "format"))
    }

    @Test
    fun audioCacheUsesTwoStatementsForOneHundredTracksAndPrefersSingles() {
        val entries = (1..100).map { PlaylistAudioEntry(it, "id-$it", "url", "Title", 60) }
        val saved = persistJob(
            job("list") { PlaylistPlan(source, cacheKey, entries) }.apply {
                playlistResults = entries.reversed().map { PlaylistAudioResult(it.position, "file-${it.position}") }
                status = DownloadJobStatus.COMPLETED
                completedAt = Instant.now()
            },
        )
        persistJob(
            job("key-id-1") { copy(outputType = OutputType.AUDIO) }.apply {
                status = DownloadJobStatus.COMPLETED
                completedAt = Instant.now().minusSeconds(10)
                telegramFileId = "single"
            },
        )
        val keys = entries.associate { it.sourceId to "key-${it.sourceId}" }
        val statistics = entityManagerFactory.unwrap(SessionFactory::class.java).statistics
        val before = statistics.prepareStatementCount
        val files = JobStore(repository).findAudio(keys, saved.spec.source)
        assertEquals(2L, statistics.prepareStatementCount - before)
        assertEquals(entries.associate { it.sourceId to if (it.position == 1) "single" else "file-${it.position}" }, files)
    }

    @Test
    fun automaticJobPersistsTheSelectionAndDeduplicatesUpdates() {
        preferenceRepository.saveAndFlush(TelegramUserPreference(10, BotLanguage.RU, DownloadMode.VIDEO_1080, true))
        val preference = preferenceRepository.findById(10).orElseThrow()
        assertEquals(DownloadMode.VIDEO_1080, preference.downloadMode)
        assertEquals(true, preference.subtitlesEnabled)
        val command = CreateDownloadChoiceSessionCommand(JobRecipient(10, 10, 50, preference.language), 40, MessageAddress.Chat(10, 30))
        val video = job("automatic").apply { id = 1 }.toJob().spec
        val option = DownloadChoiceOptionSnapshot("video_720", "720p", null, false, true, null, video, true, 720)
        val saved = requireNotNull(sessions.enqueueAutomatic(command, option, preference.subtitlesEnabled))
        val restored = requireNotNull(jobStore.findById(saved.id))
        assertEquals(true, restored.recipient.automatic)
        assertEquals(true, (restored.spec as SinglePlan).subtitles)
        assertEquals(command.address, restored.statusAddress)
        assertEquals(null, sessions.enqueueAutomatic(command, option, true))
    }

    @Test
    fun persistsAllLanguagesInPreferencesSessionsAndJobs() {
        BotLanguage.entries.forEachIndexed { index, language ->
            val userId = index.toLong() + 1
            preferenceRepository.saveAndFlush(TelegramUserPreference(telegramUserId = userId, language = language))
            val session = persistSession(
                DownloadChoiceSession(telegramUserId = userId, telegramMenuMessageId = index + 1, language = language),
            )
            val savedJob = persistJob(job("language-${language.code}", language = language))

            assertEquals(language, preferenceRepository.findById(userId).orElseThrow().language)
            assertEquals(language, choiceSessionRepository.findById(session.token).orElseThrow().language)
            assertEquals(language, repository.findById(savedJob.id).orElseThrow().language)
        }
    }

    @Test
    fun memoryHistoryRestoresNullsAndIgnoresOlderRetriesAndPrunesExpiredRows() {
        val store = AdminStatisticsStore(jdbcTemplate)
        val now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MINUTES).plusSeconds(10)
        val point = MemoryPoint(now, 100, 200, 300, 40, 20, 10, null, null, null, null)
        store.saveMemoryHistory(listOf(point, point.copy(at = now.minusSeconds(8 * 86400))))
        val updated = point.copy(at = now.plusSeconds(1), heapUsed = 150, containerUsed = 500, containerLimit = 1000, gcCount = 2, gcTimeMillis = 4, gcWindowSeconds = 60)
        store.saveMemoryHistory(listOf(updated))
        store.saveMemoryHistory(listOf(point))
        assertEquals(listOf(updated), AdminStatisticsStore(jdbcTemplate).memoryHistory())
        store.saveMemoryHistory(listOf(point.copy(at = now.plusSeconds(2))))
        assertEquals(listOf(point.copy(at = now.plusSeconds(2))), store.memoryHistory())
        store.prune()
        assertEquals(1L, jdbcTemplate.queryForObject("SELECT count(*) FROM admin_memory_minutes", Long::class.java))
    }

    @Test
    fun adminStatisticsSurviveRestartAndPersistenceRetriesAreIdempotent() {
        val store = AdminStatisticsStore(jdbcTemplate)
        val first = AdminStatistics(true, store = store)
        first.restore()
        first.error(RuntimeError.METADATA)
        first.error(RuntimeError.PLAYLIST_ITEM)
        first.stop()
        val second = AdminStatistics(true, store = store)
        second.restore()
        second.error(RuntimeError.METADATA)
        second.flush()
        second.flush()
        assertEquals(2L, second.snapshot().first().counts["METADATA"])
        val third = AdminStatistics(true, store = store)
        third.restore()
        assertEquals(2L, third.snapshot().first().counts["METADATA"])
        assertEquals(1L, third.snapshot().first().counts["PLAYLIST_ITEM"])
        val row = ErrorMinute(Instant.now().epochSecond / 60, RuntimeError.WORKER, 3)
        store.saveErrors("retry-fixture", listOf(row))
        store.saveErrors("retry-fixture", listOf(row))
        store.saveErrors("retry-fixture", listOf(row.copy(count = 1)))
        assertEquals(3L, store.errorsExcept("unused").single { it.kind == RuntimeError.WORKER }.count)
        val point = HistoryPoint(Instant.now(), 7, 3)
        store.saveHistory(listOf(point, point))
        store.saveHistory(listOf(point.copy(at = point.at.minusMillis(1), queued = 100)))
        assertEquals(7L, store.history().single().queued)
        store.saveHistory(listOf(point.copy(at = point.at.plusMillis(1), queued = 8)))
        assertEquals(8L, store.history().single().queued)
        store.saveErrors("expired", listOf(row.copy(minute = row.minute - 8 * 1440)))
        store.saveHistory(listOf(point.copy(at = point.at.minusSeconds(8 * 86400))))
        store.prune()
        assertEquals(0L, jdbcTemplate.queryForObject("SELECT count(*) FROM admin_error_minutes WHERE instance_id = 'expired'", Long::class.java))
        assertEquals(1L, jdbcTemplate.queryForObject("SELECT count(*) FROM admin_queue_minutes", Long::class.java))
    }

    @Test
    fun adminAggregatesUseCompletionTimeAndKeepCancellationsAndWorkloadsSeparate() {
        fun insert(status: String, minutes: Int, workload: String = "single") {
            jdbcTemplate.update(
                """
                INSERT INTO download_jobs (telegram_user_id, telegram_chat_id, original_url, normalized_url,
                    cache_key, download_preset, selected_format, platform, status, workload_type, created_at, completed_at)
                VALUES (1, 1, 'https://example.com', 'https://example.com', 'admin-test', '', '', 'youtube', ?, ?,
                    now() - interval '3 days', CASE WHEN ? IN ('queued', 'processing') THEN NULL
                    ELSE now() - ? * interval '1 minute' END)
                """.trimIndent(),
                status,
                workload,
                status,
                minutes,
            )
        }
        insert("queued", 0)
        insert("processing", 0, "playlist_audio")
        insert("failed", 5)
        insert("failed", 30, "playlist_audio")
        insert("completed", 120)
        insert("cancelled_by_user", 5)
        insert("failed", 1500)
        val queries = AdminQueries(jdbcTemplate)
        val queues = queries.queues()
        assertEquals(1L, queues.single { it.category == "single" }.count)
        assertEquals("processing", queues.single { it.category == "playlist_audio" }.status)
        assertTrue(queues.all { it.oldest.isBefore(Instant.now().minusSeconds(2 * 86400)) })
        val outcomes = queries.outcomes()
        assertTrue(outcomes.all { it.count > 0 })
        assertEquals(setOf(60, 1440), outcomes.filter { it.category == "playlist_audio" }.map { it.minutes }.toSet())
        assertEquals(listOf(1440), outcomes.filter { it.status == "completed" }.map { it.minutes })
        assertEquals(1L, outcomes.single { it.minutes == 15 && it.status == "failed" }.count)
        assertEquals(2L, outcomes.filter { it.minutes == 60 && it.status == "failed" }.sumOf { it.count })
        assertEquals(1L, outcomes.single { it.minutes == 1440 && it.status == "completed" }.count)
        assertEquals(1L, outcomes.single { it.minutes == 15 && it.status == "cancelled_by_user" }.count)
        assertEquals(2L, outcomes.filter { it.minutes == 1440 && it.status == "failed" }.sumOf { it.count })
        val allTime = queries.allTimeOutcomes().associate { it.status to it.count }
        assertEquals(1L, allTime["completed"])
        assertEquals(3L, allTime["failed"])
        assertEquals(1L, allTime["cancelled_by_user"])
        val trend = queries.jobTrend()
        assertEquals(14, trend.size)
        assertEquals(1L, trend.sumOf { it.completed })
        assertEquals(3L, trend.sumOf { it.failed })
        assertEquals(1L, trend.sumOf { it.cancelled })
    }

    private fun seedQueueWithHistory() {
        jdbcTemplate.execute(
            """
            INSERT INTO download_jobs (telegram_user_id, telegram_chat_id, original_url, normalized_url,
                cache_key, download_preset, selected_format, platform, status, completed_at)
            SELECT 1, 1, 'https://example.com', 'https://example.com', 'history-' || n, '', '', 'youtube',
                CASE WHEN n <= 10 THEN 'queued' ELSE 'completed' END,
                CASE WHEN n <= 10 THEN NULL WHEN n <= 100 THEN now() ELSE now() - interval '7 days' END
            FROM generate_series(1, 30000) n
            """.trimIndent(),
        )
        jdbcTemplate.execute("ANALYZE download_jobs")
    }

    @Test
    fun claimAndRefillHintAvoidScanningHistoricalJobs() {
        seedQueueWithHistory()
        val sql = DownloadJobRepository::class.java.methods.single { it.name == "claimNext" }.getAnnotation(NativeQuery::class.java).value
        val params = mapOf("worker" to UUID.randomUUID(), "token" to UUID.randomUUID(), "workload" to "single", "capacity" to 0, "sourceGroup" to "default")
        val plan = NamedParameterJdbcTemplate(jdbcTemplate).queryForList(
            "EXPLAIN (ANALYZE, BUFFERS) $sql",
            params,
            String::class.java,
        ).joinToString("\n")
        println("Claim plan:\n$plan")
        assertTrue("Seq Scan on download_jobs" !in plan, plan)
        assertEquals(1, jdbcTemplate.queryForObject("SELECT count(*) FROM download_jobs WHERE status = 'processing'", Int::class.java))
    }

    @Test
    fun adminPlansUsePartialIndexesWithHistoricalPayloads() {
        seedQueueWithHistory()
        listOf(AdminQueries.QUEUES_SQL, AdminQueries.OUTCOMES_SQL).forEach { sql ->
            val plan = jdbcTemplate.queryForList("EXPLAIN (ANALYZE, BUFFERS) $sql", String::class.java).joinToString("\n")
            println("Admin aggregate plan:\n$plan")
            assertTrue(plan.contains("idx_download_jobs_admin_"), plan)
            assertTrue(!plan.contains("Seq Scan on download_jobs"), plan)
        }
    }

    @Test
    fun migrationRestoresOwnershipWithoutTransientMetadata() {
        val count = jdbcTemplate.queryForObject(
            """
            SELECT count(*) FROM information_schema.columns WHERE table_name = 'download_jobs'
            AND column_name IN (
                'source_audio_title', 'source_audio_performer', 'source_duration_seconds')
        """,
            Int::class.java,
        )
        assertEquals(0, count)
        assertEquals(
            6,
            jdbcTemplate.queryForObject(
                """SELECT count(*) FROM information_schema.columns WHERE table_name = 'download_jobs'
                   AND column_name IN ('lease_token','lease_expires_at','attempts','next_attempt_at','worker_id','delivery_pending')""",
                Int::class.java,
            ),
        )
    }

    @Test
    fun exhaustedAttemptsNeverReturnToQueue() {
        persistJob(job("exhausted"))
        val owner = claimNextJob()
        jdbcTemplate.update("UPDATE download_jobs SET attempts = 3, lease_expires_at = now() WHERE id = ?", owner.id)
        assertEquals(1, jobStore.recoverExpired())
        assertEquals(DownloadJobStatus.FAILED, jobStore.statusOf(owner.id))
        assertNull(jobStore.claimNext(DownloadWorkloadType.SINGLE))
    }

    @Test
    fun pendingDeliveryIsNeverReplayedOnRecovery() {
        persistJob(job("ambiguous"))
        val owner = claimNextJob()
        assertTrue(jobStore.delivery(owner.claim, true))
        jdbcTemplate.update("UPDATE download_jobs SET lease_expires_at = now() WHERE id = ?", owner.id)
        assertEquals(1, jobStore.recoverExpired())
        assertEquals(DownloadJobStatus.FAILED, jobStore.statusOf(owner.id))
        assertNull(jobStore.claimNext(DownloadWorkloadType.SINGLE))
    }

    @Test
    fun persistsDownloadChoiceSessionAndDerivedOutputTypes() {
        val option = DownloadChoiceOptionSnapshot(
            key = "cover",
            label = "Скачать обложку",
            sizeBytes = null,
            approximateSize = false,
            available = true,
            unavailableReason = null,
            spec = SinglePlan(
                source = SourceRequest(
                    SourceRef(DownloadPlatform.YOUTUBE, "https://example.com/video", "https://example.com/video"),
                    "youtube_cover",
                    ExtractorSettings("best"),
                ),
                cacheKey = "cover-cache",
                outputType = OutputType.COVER,
            ),
        )
        val session = persistSession(
            DownloadChoiceSession(
                telegramUserId = 1,
                telegramChatId = 2,
                telegramUpdateId = 3,
                telegramRequestMessageId = 4,
                telegramMenuMessageId = 5,
                language = BotLanguage.RU,
                options = listOf(option),
                cleanupAfter = Instant.now().plusSeconds(60),
            ),
        )
        val coverJob = persistJob(
            job("cover", language = BotLanguage.RU) {
                copy(source = source.copy(ref = source.ref.copy(platform = DownloadPlatform.YOUTUBE)), outputType = OutputType.COVER)
            },
        )
        val imageJob = persistJob(
            job("images", language = BotLanguage.RU) {
                copy(
                    source = source.copy(ref = source.ref.copy(platform = DownloadPlatform.INSTAGRAM)),
                    outputType = OutputType.IMAGES,
                    postText = "Post text",
                )
            },
        )
        val postJob = persistJob(job("post") { copy(outputType = OutputType.POST) })
        assertEquals(OutputType.POST, repository.findById(postJob.id).orElseThrow().outputType)
        val preference = preferenceRepository.saveAndFlush(
            TelegramUserPreference(
                telegramUserId = 1,
                language = BotLanguage.RU,
            ),
        )

        val persistedOption = choiceSessionRepository.findById(session.token).orElseThrow().options.single()
        val persistedJob = repository.findById(coverJob.id).orElseThrow()
        val persistedImageJob = repository.findById(imageJob.id).orElseThrow()
        assertEquals(OutputType.COVER, persistedOption.spec.outputType)
        assertEquals(DownloadPlatform.YOUTUBE, persistedOption.spec.source.ref.platform)
        assertEquals(OutputType.COVER, persistedJob.outputType)
        assertEquals(DownloadPlatform.YOUTUBE, persistedJob.platform)
        assertEquals(OutputType.IMAGES, persistedImageJob.outputType)
        assertEquals(DownloadPlatform.INSTAGRAM, persistedImageJob.platform)
        assertEquals("Post text", persistedImageJob.sourcePostText)
        assertEquals(BotLanguage.RU, choiceSessionRepository.findById(session.token).orElseThrow().language)
        assertEquals(BotLanguage.RU, persistedJob.language)
        assertEquals(BotLanguage.RU, preferenceRepository.findById(preference.telegramUserId).orElseThrow().language)
    }

    @Test
    fun deletesExpiredChoiceSessionsBySelectionState() {
        val now = Instant.now()
        val expiredDeadline = now.minusSeconds(1)
        val availableSession = persistSession(
            DownloadChoiceSession(
                telegramUpdateId = 10,
                telegramMenuMessageId = 20,
                cleanupAfter = expiredDeadline,
            ),
        )
        val expiredUnselectedSession = persistSession(
            DownloadChoiceSession(
                telegramUpdateId = 11,
                telegramMenuMessageId = 21,
                cleanupAfter = now.plusSeconds(3600),
            ),
        )
        val consumedSession = persistSession(
            DownloadChoiceSession(
                telegramUpdateId = 12,
                telegramMenuMessageId = 22,
                cleanupAfter = expiredDeadline,
                selectedAt = expiredDeadline,
            ),
        )
        val activeConsumedSession = persistSession(
            DownloadChoiceSession(
                telegramUpdateId = 13,
                telegramMenuMessageId = 23,
                cleanupAfter = now.plusSeconds(3600),
                selectedAt = now,
            ),
        )
        jdbcTemplate.update(
            "UPDATE download_choice_sessions SET created_at = ? WHERE token = ?",
            Timestamp.from(now.minus(Duration.ofDays(31))),
            expiredUnselectedSession.token,
        )

        val deleted = transactionTemplate.execute {
            val consumed = choiceSessionRepository.deleteConsumed(now)
            val unselected = choiceSessionRepository.deleteExpiredUnselected(now.minus(Duration.ofDays(30)))
            consumed to unselected
        }

        assertEquals(1 to 1, deleted)
        assertEquals(true, choiceSessionRepository.existsById(availableSession.token))
        assertEquals(false, choiceSessionRepository.existsById(expiredUnselectedSession.token))
        assertEquals(false, choiceSessionRepository.existsById(consumedSession.token))
        assertEquals(true, choiceSessionRepository.existsById(activeConsumedSession.token))
    }

    @Test
    fun createsOnlyOneJobForConcurrentTelegramUpdate() {
        val command = CreateDownloadJobCommand(
            recipient = JobRecipient(1, 2),
            telegramUpdateId = 123,
            spec = SinglePlan(
                source = SourceRequest(
                    SourceRef(DownloadPlatform.YOUTUBE, "https://example.com/raw", "https://example.com/normalized"),
                    "preset",
                    ExtractorSettings("format"),
                ),
                cacheKey = "same-update",
                outputType = OutputType.VIDEO,
            ),
        )
        val executor = Executors.newFixedThreadPool(2)

        val results = try {
            executor.invokeAll(
                listOf(
                    Callable { downloadJobService.createJob(command) },
                    Callable { downloadJobService.createJob(command) },
                ),
            ).map { it.get() }
        } finally {
            executor.shutdownNow()
        }

        assertEquals(1, results.count { it != null })
        assertEquals(1, results.count { it == null })
        assertEquals(1, repository.count())
    }

    @Test
    fun missingUpdateIdDoesNotDeduplicateIndependentJobs() {
        val command = CreateDownloadJobCommand(recipient = JobRecipient(1, 2), spec = testSpec())
        val first = requireNotNull(downloadJobService.createJob(command))
        val second = requireNotNull(downloadJobService.createJob(command))
        assertNotEquals(first.id, second.id)
    }

    @Test
    fun skipsLockedQueueHeadAndClaimsItAfterRelease() {
        val first = persistJob(job("locked"))
        val second = persistJob(job("available", 2))
        val executor = Executors.newSingleThreadExecutor()
        try {
            transactionTemplate.executeWithoutResult {
                requireNotNull(repository.findForUpdate(first.id))
                val claim = executor.submit(Callable { jobStore.claimNext(DownloadWorkloadType.SINGLE) })
                val result = assertNotNull(claim.get(10, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(second.id, result.job.id)
                assertTrue(result.hasMore)
            }
            val last = assertNotNull(jobStore.claimNext(DownloadWorkloadType.SINGLE))
            assertEquals(first.id, last.job.id)
            assertEquals(false, last.hasMore)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun skipsMixedConflictsAndKeepsTheRefillHintForBlockedJobs() {
        persistJob(job("same", 1) { copy(subtitles = true) })
        val owner = claimNextJob()
        val queued = persistJobs(
            listOf(
                job("busy-user", 1),
                job("subtitle", 2) { copy(subtitles = true) },
                job("same", 3),
                job("same", 4).apply { selectedFormat = "other" },
            ),
        )
        val result = assertNotNull(jobStore.claimNext(DownloadWorkloadType.SINGLE))
        assertEquals(queued.last().id, result.job.id)
        assertTrue(result.hasMore)
        assertNull(jobStore.claimNext(DownloadWorkloadType.SINGLE))
        assertTrue(jobStore.complete(owner.claim, "receipt"))
        assertEquals(queued.first().id, claimNextJob().id)
    }

    @Test
    fun subtitleJobsLeaveWorkersAvailableForRegularDownloads() {
        val jobs = persistJobs(
            listOf(
                job("first", 1) { copy(subtitles = true) },
                job("second", 2) { copy(subtitles = true) },
                job("regular", 3),
            ),
        )
        val first = claimNextJob()
        assertEquals(jobs[0].id, first.id)
        assertEquals(true, (first.spec as SinglePlan).subtitles)
        assertEquals(jobs[2].id, claimNextJob().id)
        assertEquals(null, jobStore.claimNext(DownloadWorkloadType.SINGLE))
        jobStore.complete(first.claim, "file", null)
        assertEquals(jobs[1].id, claimNextJob().id)
    }

    @Test
    fun claimsDifferentJobsConcurrently() {
        persistJobs(listOf(job("first"), job("second", 2)))
        val executor = Executors.newFixedThreadPool(2)

        val claimed = try {
            executor.invokeAll(
                listOf(
                    Callable { claimNextJob() },
                    Callable { claimNextJob() },
                ),
            ).map { it.get() }
        } finally {
            executor.shutdownNow()
        }

        assertNotNull(claimed[0])
        assertNotNull(claimed[1])
        assertNotEquals(claimed[0].id, claimed[1].id)
        assertEquals(setOf(DownloadJobStatus.PROCESSING), claimed.map { it.status }.toSet())
    }

    @Test
    fun workerTypesClaimOnlyTheirOwnJobs() {
        val single = persistJob(job("single"))
        val playlist = persistJob(
            job("playlist", 2) {
                PlaylistPlan(
                    source = source,
                    deliveryMode = PlaylistDeliveryMode.ZIP,
                    title = "Playlist archive",
                    entries = listOf(
                        PlaylistAudioEntry(1, "video-1", "https://youtu.be/video-1", "Episode", 60),
                    ),
                    cacheKey = cacheKey,
                )
            },
        )

        assertEquals(single.id, jobStore.claimNext(DownloadWorkloadType.SINGLE)?.job?.id)
        val claimedPlaylist = jobStore.claimNext(DownloadWorkloadType.PLAYLIST_AUDIO)?.job
        assertEquals(playlist.id, claimedPlaylist?.id)
        assertEquals(DownloadWorkloadType.PLAYLIST_AUDIO, claimedPlaylist?.spec?.workloadType)
        assertEquals(PlaylistDeliveryMode.ZIP, claimedPlaylist?.playlistPlan()?.deliveryMode)
        assertEquals("Playlist archive", claimedPlaylist?.playlistPlan()?.title)
        assertEquals(PlaylistDeliveryMode.AUDIO_MESSAGES, repository.findById(single.id).orElseThrow().playlistDeliveryMode)
    }

    @Test
    fun cancellationIsTerminalAndKeepsJob() {
        val queued = persistJob(job("cancel"))

        assertEquals(true, jobStore.cancelByUser(queued.id, queued.recipient.userId))

        val persisted = repository.findById(queued.id).orElseThrow()
        assertEquals(DownloadJobStatus.CANCELLED_BY_USER, persisted.status)
        assertNotNull(persisted.completedAt)
        assertNull(jobStore.claimNext(DownloadWorkloadType.SINGLE))
    }

    @Test
    fun cancellationDuringProcessingWinsOverLateWritesAndRecovery() {
        val queued = persistJob(job("cancel-active"))
        val active = claimNextJob()
        assertEquals(queued.id, active.id)
        assertEquals(DownloadJobStatus.PROCESSING, jobStore.statusOf(active.id))
        assertTrue(jobStore.cancelByUser(active.id, active.recipient.userId))
        assertTrue(!jobStore.complete(active.claim, "late"))
        assertTrue(!jobStore.fail(active.claim, "late"))
        assertEquals(0, jobStore.recoverExpired())
        val cancelled = repository.findById(active.id).orElseThrow()
        assertEquals(DownloadJobStatus.CANCELLED_BY_USER, cancelled.status)
        assertNull(cancelled.telegramFileId)
        assertNull(cancelled.errorMessage)
        assertNotNull(cancelled.completedAt)
    }

    @Test
    fun parallelPlaylistCheckpointsKeepTheFirstResultPerPositionWithoutLoadingJobs() {
        persistJob(job("playlist-result") { PlaylistPlan(source, cacheKey, emptyList()) })
        val claim = assertNotNull(jobStore.claimNext(DownloadWorkloadType.PLAYLIST_AUDIO)).job.claim
        val statistics = entityManagerFactory.unwrap(SessionFactory::class.java).statistics
        val loads = statistics.entityLoadCount
        val statements = statistics.prepareStatementCount
        val results = (1..20).map { PlaylistAudioResult(it, "file-$it") }
        Executors.newFixedThreadPool(4).use { pool ->
            pool.invokeAll(results.map { result -> Callable { jobStore.savePlaylistResult(claim, result) } }).forEach { assertTrue(it.get()) }
        }
        assertTrue(jobStore.savePlaylistResult(claim, PlaylistAudioResult(1, "duplicate")))
        assertEquals(21L, statistics.prepareStatementCount - statements)
        assertEquals(loads, statistics.entityLoadCount)
        assertEquals(results, repository.findById(claim.id).orElseThrow().playlistResults.sortedBy { it.position })
        assertTrue(jobStore.delivery(claim, true))
        val missing = assertFailsWith<org.springframework.dao.InvalidDataAccessApiUsageException> { jobStore.confirmPlaylistBatch(claim, setOf(21)) }
        assertEquals("Missing staged playlist track", missing.cause?.message)
        fun pending() = jdbcTemplate.queryForObject("SELECT delivery_pending FROM download_jobs WHERE id = ?", Boolean::class.java, claim.id)
        assertEquals(true, pending())
        assertTrue(jobStore.confirmPlaylistBatch(claim, setOf(1, 2)))
        assertEquals(false, pending())
    }

    @Test
    fun returnsLatestCachedReceiptWithoutLoadingJobEntities() {
        persistJob(
            job("shared-cache").apply {
                status = DownloadJobStatus.COMPLETED
                telegramFileId = "older-file"
                completedAt = Instant.parse("2026-01-01T00:00:00Z")
            },
        )
        persistJob(
            job("shared-cache").apply {
                status = DownloadJobStatus.COMPLETED
                telegramFileId = "newer-file"
                completedAt = Instant.parse("2026-01-02T00:00:00Z")
            },
        )

        val statistics = entityManagerFactory.unwrap(SessionFactory::class.java).statistics
        val loadedBefore = statistics.entityLoadCount
        val cached = repository.findCachedReceipt("shared-cache", "youtube", "video", "format")
        assertNull(repository.findCachedReceipt("shared-cache", "youtube", "video", "other-stream"))
        assertNull(repository.findCachedReceipt("shared-cache", "youtube", "audio", "format"))
        assertNull(repository.findCachedReceipt("shared-cache", "vk", "video", "format"))

        assertEquals("newer-file", cached)
        assertEquals(loadedBefore, statistics.entityLoadCount)
    }

    private fun Connection.register(id: UUID) {
        createStatement().use {
            it.execute("SET application_name = 'kradnik-listener-$id'")
            it.execute("LISTEN \"jobs_$id\"")
            it.execute("LISTEN jobs_ready")
        }
    }

    private fun Connection.events(): List<String> {
        createStatement().use { it.execute("SELECT 1") }
        return unwrap(PGConnection::class.java).notifications.orEmpty().map { it.parameter }
    }

    @Test
    fun uncappedClaimsUseOneStatementAndCappedClaimsLockBeforeSelection() {
        val statistics = entityManagerFactory.unwrap(SessionFactory::class.java).statistics
        fun claim(store: JobStore, statements: Long): ClaimedJob? {
            val before = statistics.prepareStatementCount
            val result = store.claimNext(DownloadWorkloadType.SINGLE)
            assertEquals(statements, statistics.prepareStatementCount - before)
            return result
        }

        val capped = JobStore(repository, singleCapacity = 2)
        assertNull(claim(jobStore, 1))
        assertNull(claim(capped, 1))
        val (first, second, delayed) = persistJobs(listOf(job("first"), job("second", 2), job("later", 3)))
        jdbcTemplate.update("UPDATE download_jobs SET next_attempt_at = now() + interval '1 hour' WHERE id = ?", delayed.id)
        val one = assertNotNull(claim(jobStore, 1))
        assertEquals(first.id, one.job.id)
        assertTrue(one.hasMore)
        val two = assertNotNull(claim(capped, 2))
        assertEquals(second.id, two.job.id)
        assertEquals(false, two.hasMore)
        assertNull(claim(jobStore, 1))
    }

    @Test
    fun onlyDueCappedPoolsTakeIndependentClaimLocks() {
        fun held() = jdbcTemplate.queryForList(
            """
            SELECT objid::int FROM pg_locks WHERE pid = pg_backend_pid() AND locktype = 'advisory'
              AND classid = 726282 AND objsubid = 2 AND granted ORDER BY objid
            """,
            Int::class.java,
        )

        persistJob(job("queued"))
        transactionTemplate.executeWithoutResult {
            assertNull(repository.lockCappedPool("playlist_audio"))
            assertTrue(held().isEmpty())
            assertEquals(1, repository.lockCappedPool("single"))
            assertEquals(listOf(1), held())
            persistJob(job("playlist", 2) { PlaylistPlan(source = source, entries = emptyList(), cacheKey = cacheKey) })
            assertEquals(1, repository.lockCappedPool("playlist_audio"))
            assertEquals(listOf(1, 2), held())
        }
    }

    @Test
    fun batchInsertNotifiesEachReplicaOncePerDuePool() {
        postgres.createConnection("").use { first ->
            first.register(UUID.randomUUID())
            postgres.createConnection("").use { second ->
                second.register(UUID.randomUUID())
                fun insert(delayPlaylists: Boolean) {
                    jdbcTemplate.update(
                        """
                        INSERT INTO download_jobs (telegram_user_id, telegram_chat_id, original_url, normalized_url,
                            cache_key, download_preset, selected_format, platform, status, workload_type, next_attempt_at)
                        SELECT i, i, 'https://example.org', 'https://example.org', 'batch-' || i, 'preset', 'format',
                            'youtube', 'queued', CASE WHEN i % 2 = 0 THEN 'single' ELSE 'playlist_audio' END,
                            CASE WHEN ? AND i % 2 = 1 THEN now() + interval '1 hour' END
                        FROM generate_series(1, 40) i
                        """,
                        delayPlaylists,
                    )
                }
                insert(true)
                assertEquals(listOf("single"), first.events())
                assertEquals(listOf("single"), second.events())
                insert(false)
                assertEquals(listOf("playlist_audio", "single"), first.events().sorted())
                assertEquals(listOf("playlist_audio", "single"), second.events().sorted())
            }
        }
    }

    @Test
    fun sharedWakeupDoesNotBroadcastClaimsOrCancellations() {
        postgres.createConnection("").use { first ->
            first.register(jobStore.instanceId)
            postgres.createConnection("").use { second ->
                second.register(UUID.randomUUID())
                val job = persistJob(job("one"))
                assertEquals(listOf("single"), first.events())
                assertEquals(listOf("single"), second.events())
                assertEquals(job.id, claimNextJob().id)
                assertTrue((first.events() + second.events()).isEmpty())
                assertTrue(jobStore.cancelByUser(job.id, 1))
                assertEquals(listOf("cancel:${job.id}"), first.events())
                assertTrue(second.events().isEmpty())
            }
            persistJob(job("three", 3))
            assertEquals(listOf("single"), first.events())
        }
    }

    @Test
    fun finishingSingleNotifiesBlockedPlaylistPool() {
        postgres.createConnection("").use { listener ->
            listener.register(jobStore.instanceId)
            persistJob(job("one"))
            val active = claimNextJob()
            val queued = persistJob(job("two"))
            jdbcTemplate.update("UPDATE download_jobs SET workload_type = 'playlist_audio' WHERE id = ?", queued.id)
            listener.events()
            assertTrue(jobStore.complete(active.claim, "cached"))
            assertEquals(listOf("playlist_audio"), listener.events())
        }
    }

    @Test
    fun duplicateWaitsForReceiptWhileOtherKeysProceed() {
        val first = persistJob(job("same"))
        val second = persistJob(job("same", 2))
        val other = persistJob(job("other", 3))
        val active = claimNextJob()
        assertEquals(first.id, active.id)
        assertEquals(other.id, claimNextJob().id)
        assertNull(jobStore.claimNext(DownloadWorkloadType.SINGLE))
        assertTrue(jobStore.complete(active.claim, "cached"))
        val next = claimNextJob()
        assertEquals(second.id, next.id)
        assertEquals("cached", jobStore.find(next.spec as SinglePlan))
    }

    @Test
    fun cancellationReleasesTheDuplicate() {
        val first = persistJob(job("same"))
        val second = persistJob(job("same", 2))
        assertEquals(first.id, claimNextJob().id)
        assertTrue(jobStore.cancelByUser(first.id, 1))
        assertEquals(second.id, claimNextJob().id)
    }

    @Test
    fun duplicateCanTakeOverAfterFailedDownload() {
        persistJob(job("same"))
        val next = persistJob(job("same", 2))
        val first = claimNextJob()
        assertNull(jobStore.claimNext(DownloadWorkloadType.SINGLE))
        assertTrue(jobStore.fail(first.claim, "source failed"))
        assertEquals(next.id, claimNextJob().id)
    }

    @Test
    fun repeated429EscalatesAndSuccessfulProbeRestoresNormalLimits() {
        val platform = DownloadPlatform.YOUTUBE
        val throttle = SourceThrottle(jdbcTemplate, transactionTemplate)
        runBlocking {
            for (seconds in listOf(30, 120, 300, 300)) {
                jdbcTemplate.update("UPDATE source_limits SET resume_at = now(), next_start = now()")
                assertFailsWith<MediaHttpException> { throttle.run(platform) { throw MediaHttpException(429) } }
                val remaining = jdbcTemplate.queryForObject("SELECT ceil(extract(epoch FROM resume_at - now())) FROM source_limits", Int::class.java)!!
                assertTrue(remaining in seconds - 5..seconds)
            }
            jdbcTemplate.update("UPDATE source_limits SET resume_at = now(), next_start = now()")
            throttle.run(platform) { true }
        }
        assertEquals(0, jdbcTemplate.queryForObject("SELECT failures FROM source_limits", Int::class.java))
    }

    @Test
    fun successFromBeforeRateLimitCannotReplaceTheProbe() {
        val platform = DownloadPlatform.YOUTUBE
        val throttle = SourceThrottle(jdbcTemplate, transactionTemplate)
        runBlocking {
            throttle.run(platform) {
                jdbcTemplate.update("UPDATE source_limits SET next_start = now()")
                assertFailsWith<MediaHttpException> { throttle.run(platform) { throw MediaHttpException(429) } }
                jdbcTemplate.update("UPDATE source_limits SET resume_at = now(), next_start = now()")
            }
            assertEquals(1, jdbcTemplate.queryForObject("SELECT failures FROM source_limits", Int::class.java))
            throttle.run(platform) { true }
            assertEquals(0, jdbcTemplate.queryForObject("SELECT failures FROM source_limits", Int::class.java))
        }
    }

    @Test
    fun separateInstancesSharePermitsAndCancellationReleasesCapacity() {
        val a = SourceThrottle(jdbcTemplate, transactionTemplate)
        val b = SourceThrottle(jdbcTemplate, transactionTemplate)
        val platform = DownloadPlatform.INSTAGRAM
        runBlocking {
            withTimeout(10000) {
                val ready = CompletableDeferred<Unit>()
                val first = launch {
                    a.run(platform) {
                        ready.complete(Unit)
                        awaitCancellation()
                    }
                }
                ready.await()
                jdbcTemplate.update("UPDATE source_limits SET next_start = now()")
                val both = CompletableDeferred<Unit>()
                val second = launch {
                    b.run(platform) {
                        both.complete(Unit)
                        awaitCancellation()
                    }
                }
                both.await()
                jdbcTemplate.update("UPDATE source_limits SET next_start = now()")
                val third = async { b.run(platform) { "admitted" } }
                assertNull(withTimeoutOrNull(200) { third.await() })
                a.run(DownloadPlatform.VK) { true }
                first.cancelAndJoin()
                assertEquals("admitted", third.await())
                second.cancelAndJoin()
            }
        }
        assertEquals(0, jdbcTemplate.queryForObject("SELECT count(*) FROM source_permits", Int::class.java))
    }

    @Test
    fun cooldownSkipsMismatchedFormatsAndAcceptsMultipleMatchingReceipts() {
        jdbcTemplate.update(
            "INSERT INTO source_limits(source_group, platform, resume_at) VALUES ('default', ?, now() + interval '1 hour')",
            testSpec().platform.dbValue,
        )
        repeat(2) { index ->
            persistJob(
                job("shared").apply {
                    status = DownloadJobStatus.COMPLETED
                    telegramFileId = "receipt-$index"
                },
            )
        }
        val blocked = persistJob(job("shared", 2).apply { selectedFormat = "different" })
        val cached = persistJob(job("shared", 3))
        val claimed = claimNextJob()
        assertEquals(cached.id, claimed.id)
        assertTrue(jobStore.complete(claimed.claim, "reused"))
        assertNull(jobStore.claimNext(DownloadWorkloadType.SINGLE))
        assertEquals(DownloadJobStatus.QUEUED, jobStore.statusOf(blocked.id))
    }

    @Test
    fun only429PausesTheAffectedGroupAndCacheHitsStillRun() {
        val platform = testSpec().platform
        val throttle = SourceThrottle(jdbcTemplate, transactionTemplate)
        runBlocking {
            assertFailsWith<MediaHttpException> { throttle.run(platform) { throw MediaHttpException(403) } }
            assertFailsWith<MediaHttpException> { throttle.run(platform) { throw MediaHttpException(429) } }
            assertFailsWith<com.nkudrin713.kradnik.download.DownloadFailure> { throttle.run(platform) { error("paused") } }
            SourceThrottle(jdbcTemplate, transactionTemplate, "other").run(platform) { true }
        }
        assertEquals(0, jdbcTemplate.queryForObject("SELECT count(*) FROM source_permits", Int::class.java))
        val waiting = persistJob(job("paused"))
        persistJob(
            job("ready", 2).apply {
                status = DownloadJobStatus.COMPLETED
                telegramFileId = "cached"
            },
        )
        val ready = persistJob(job("ready", 3))
        assertEquals(ready.id, claimNextJob().id)
        assertNull(jobStore.claimNext(DownloadWorkloadType.SINGLE))
        jdbcTemplate.update("UPDATE source_limits SET resume_at = now(), next_start = now()")
        assertEquals(waiting.id, claimNextJob().id)
        runBlocking { throttle.run(platform) { true } }
        assertEquals(0, jdbcTemplate.queryForObject("SELECT max(failures) FROM source_limits", Int::class.java))
    }

    @Test
    fun oneJobCanOnlyBeClaimedOnceUnderContention() {
        persistJob(job("one"))
        val barrier = java.util.concurrent.CyclicBarrier(8)
        val pool = Executors.newFixedThreadPool(8)
        try {
            val futures = (1..8).map {
                pool.submit(
                    Callable {
                        barrier.await(10, java.util.concurrent.TimeUnit.SECONDS)
                        jobStore.claimNext(DownloadWorkloadType.SINGLE)
                    },
                )
            }
            assertEquals(1, futures.map { it.get(10, java.util.concurrent.TimeUnit.SECONDS) }.count { it != null })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun completesAndFailsInShortTransactionsAndRecoversOnlyProcessing() {
        persistJobs(listOf(job("complete"), job("fail", 2), job("interrupted", 3)))
        val completed = claimNextJob()
        val failed = claimNextJob()
        val interrupted = claimNextJob()
        assertNotNull(repository.findById(completed.id).orElseThrow().startedAt)
        jobStore.complete(completed.claim, "file")
        jobStore.fail(failed.claim, "source failed")
        assertEquals(0, jobStore.recoverExpired())
        jdbcTemplate.update("UPDATE download_jobs SET lease_expires_at = now() WHERE id = ?", interrupted.id)
        assertEquals(1, jobStore.recoverExpired())
        assertNull(jobStore.claimNext(DownloadWorkloadType.SINGLE))
        jdbcTemplate.update("UPDATE download_jobs SET next_attempt_at = now() WHERE id = ?", interrupted.id)
        assertEquals(DownloadJobStatus.COMPLETED, repository.findById(completed.id).orElseThrow().status)
        assertEquals(DownloadJobStatus.FAILED, repository.findById(failed.id).orElseThrow().status)
        val replacement = claimNextJob()
        assertEquals(interrupted.id, replacement.id)
        assertNotEquals(interrupted.claim, replacement.claim)
        kotlin.test.assertFalse(jobStore.delivery(interrupted.claim, true))
        kotlin.test.assertFalse(jobStore.complete(interrupted.claim, "late"))
        kotlin.test.assertFalse(jobStore.fail(interrupted.claim, "late"))
        kotlin.test.assertFalse(jobStore.savePlaylistResult(interrupted.claim, PlaylistAudioResult(1, "late")))
        assertTrue(jobStore.complete(replacement.claim, "new"))
        assertNull(jobStore.claimNext(DownloadWorkloadType.SINGLE))
    }

    private fun claimNextJob(): DownloadJob = requireNotNull(jobStore.claimNext(DownloadWorkloadType.SINGLE)).job

    @Test
    fun skipsQueuedJobsForAUserAlreadyProcessingAcrossWorkerPools() {
        val active = persistJob(job("active"))
        val blockedPlaylist = persistJob(job("blocked-playlist") { PlaylistPlan(source = source, entries = emptyList(), cacheKey = cacheKey) })
        val otherPlaylist = persistJob(job("other-playlist", 2) { PlaylistPlan(source = source, entries = emptyList(), cacheKey = cacheKey) })

        val owner = claimNextJob()
        assertEquals(active.id, owner.id)
        assertEquals(1L, jobStore.queuePosition(blockedPlaylist.id))
        assertEquals(2L, jobStore.queuePosition(otherPlaylist.id))
        assertEquals(otherPlaylist.id, jobStore.claimNext(DownloadWorkloadType.PLAYLIST_AUDIO)?.job?.id)
        assertNull(jobStore.claimNext(DownloadWorkloadType.PLAYLIST_AUDIO))

        jobStore.complete(owner.claim, "file")
        val limited = JobStore(repository, playlistCapacity = 1)
        assertNull(limited.claimNext(DownloadWorkloadType.PLAYLIST_AUDIO))
        assertEquals(blockedPlaylist.id, jobStore.claimNext(DownloadWorkloadType.PLAYLIST_AUDIO)?.job?.id)
    }

    @Test
    fun retriesUserConflictAfterRollback() = assertClaimRetry(job("first"), job("second"))

    @Test
    fun retriesSubtitleConflictAfterRollback() = assertClaimRetry(
        job("first") { copy(subtitles = true) },
        job("second", 2) { copy(subtitles = true) },
    )

    @Test
    fun retriesDuplicateDownloadAfterRollback() = assertClaimRetry(job("same"), job("same", 2))

    private fun assertClaimRetry(first: DownloadJobEntity, second: DownloadJobEntity) {
        val (owner, blocked, available) = persistJobs(listOf(first, second, job("available", 3)))
        val executor = Executors.newSingleThreadExecutor()
        try {
            val pending = transactionTemplate.execute {
                // Hide the new processing row from the competing statement until it reaches the unique index.
                jdbcTemplate.update("UPDATE download_jobs SET status = 'processing' WHERE id = ?", owner.id)
                val other = executor.submit(Callable { jobStore.claimNext(DownloadWorkloadType.SINGLE) })
                val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
                val waiting = "SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid)))"
                while (jdbcTemplate.queryForObject(waiting, Boolean::class.java) != true) {
                    check(!other.isDone && System.nanoTime() < deadline) { "Competing claim did not wait on the unique index" }
                    Thread.sleep(10)
                }
                other
            }
            assertEquals(available.id, assertNotNull(pending).get(5, java.util.concurrent.TimeUnit.SECONDS)?.job?.id)
            assertEquals(DownloadJobStatus.QUEUED, jobStore.statusOf(blocked.id))
            assertEquals(0, repository.findById(blocked.id).orElseThrow().attempts)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun concurrentClaimsRespectTheConfiguredPoolCapacity() {
        persistJobs((1L..4L).map { job("capped-$it", it) })
        val limited = JobStore(repository, singleCapacity = 2)
        val barrier = java.util.concurrent.CyclicBarrier(4)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val claims = List(4) {
                pool.submit(
                    Callable {
                        barrier.await(5, java.util.concurrent.TimeUnit.SECONDS)
                        limited.claimNext(DownloadWorkloadType.SINGLE)
                    },
                )
            }
            assertEquals(2, claims.count { it.get(10, java.util.concurrent.TimeUnit.SECONDS) != null })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun concurrentPoolsCannotClaimTwoJobsForOneUser() {
        persistJob(job("single"))
        persistJob(job("playlist") { PlaylistPlan(source = source, entries = emptyList(), cacheKey = cacheKey) })
        val barrier = java.util.concurrent.CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val single = pool.submit(
                Callable {
                    barrier.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    jobStore.claimNext(DownloadWorkloadType.SINGLE)
                },
            )
            val playlist = pool.submit(
                Callable {
                    barrier.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    jobStore.claimNext(DownloadWorkloadType.PLAYLIST_AUDIO)
                },
            )
            val claimed = listOf(single.get(10, java.util.concurrent.TimeUnit.SECONDS), playlist.get(10, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(1, claimed.count { it != null })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun createsOneRetryJobForRetryableZipFailuresOnly() {
        val source = persistJob(
            job("zip-retry") {
                PlaylistPlan(
                    source = source,
                    deliveryMode = PlaylistDeliveryMode.ZIP,
                    entries = (1..3).map { PlaylistAudioEntry(it, "video-$it", "https://youtu.be/video-$it", "Track $it", 60) },
                    cacheKey = cacheKey,
                )
            }.apply {
                status = DownloadJobStatus.COMPLETED
                playlistResults = listOf(
                    PlaylistAudioResult(2, error = "Connection reset by peer", failure = PlaylistItemFailure.NETWORK),
                    PlaylistAudioResult(3, error = "The uploader has not made this video available in your country", failure = PlaylistItemFailure.GEO_BLOCKED),
                )
            },
        )

        assertNotNull(downloadJobService.retrySource(source.id, 1, 2))
        val retry = downloadJobService.createRetryJob(source.id, 1, 2, 901, 50, PlaylistDeliveryMode.AUDIO_MESSAGES)

        assertNotNull(retry)
        assertEquals(source.id, repository.findById(retry.id).orElseThrow().retryOfJobId)
        assertEquals(source.spec.cacheKey.removeSuffix(":zip"), retry.spec.cacheKey)
        assertEquals(listOf(2), retry.playlistPlan().entries.map { it.position })
        assertEquals(PlaylistDeliveryMode.AUDIO_MESSAGES, retry.playlistPlan().deliveryMode)
        assertEquals(source.spec.source.presetName, retry.spec.source.presetName)
        assertEquals(source.spec.source.requireExtractor().formatSelector, retry.spec.source.requireExtractor().formatSelector)
        assertNull(downloadJobService.createRetryJob(source.id, 1, 2, 902, 51, PlaylistDeliveryMode.ZIP))
        assertNull(downloadJobService.retrySource(source.id, 99, 2))
        assertNull(downloadJobService.retrySource(source.id, 1, 99))
    }

    @Test
    fun concurrentRetryCallbacksCreateOnlyOneChild() {
        val source = persistJob(
            job("concurrent-retry") {
                PlaylistPlan(
                    source = source,
                    entries = listOf(PlaylistAudioEntry(1, "video", "https://youtu.be/video", "Track", 60)),
                    cacheKey = cacheKey,
                )
            }.apply {
                status = DownloadJobStatus.FAILED
                playlistResults = listOf(PlaylistAudioResult(1, failure = PlaylistItemFailure.TIMEOUT))
            },
        )
        val barrier = java.util.concurrent.CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val results = (1..2).map { index ->
                pool.submit(
                    Callable {
                        barrier.await(10, java.util.concurrent.TimeUnit.SECONDS)
                        downloadJobService.createRetryJob(source.id, 1, 2, 900 + index, 50 + index, PlaylistDeliveryMode.AUDIO_MESSAGES)
                    },
                )
            }.map { it.get(10, java.util.concurrent.TimeUnit.SECONDS) }
            assertEquals(1, results.count { it != null })
        } finally {
            pool.shutdownNow()
        }
    }

    private fun persistJobs(jobs: List<DownloadJobEntity>): List<DownloadJob> = repository.saveAllAndFlush(jobs).map(DownloadJobEntity::toJob)

    private fun persistJob(job: DownloadJobEntity): DownloadJob {
        if (job.status == DownloadJobStatus.PROCESSING) job.leaseToken = java.util.UUID.randomUUID()
        val result = repository.saveAndFlush(job).toJob()
        if (job.leaseToken != null) jdbcTemplate.update("UPDATE download_jobs SET lease_expires_at = now() + interval '1 minute' WHERE id = ?", result.id)
        return result
    }

    private fun persistSession(session: DownloadChoiceSession): DownloadChoiceSession = choiceSessionRepository.saveAndFlush(DownloadChoiceSessionEntity(session)).snapshot()

    private fun job(cacheKey: String, userId: Long = 1, language: BotLanguage = BotLanguage.EN, select: SinglePlan.() -> DownloadPlan = { this }): DownloadJobEntity {
        val command = CreateDownloadJobCommand(
            recipient = JobRecipient(userId, 2, language = language),
            spec = testSpec().copy(
                source = testSpec().source.copy(
                    ref = testSpec().source.ref.copy(originalUrl = "https://example.com/$cacheKey", normalizedUrl = "https://example.com/$cacheKey"),
                    presetName = "preset",
                    extractor = ExtractorSettings(formatSelector = "format"),
                ),
                cacheKey = cacheKey,
            ).let(select),
        )
        return DownloadJobEntity.from(command)
    }

    companion object {
        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:17-alpine")

        @DynamicPropertySource
        @JvmStatic
        fun postgresProperties(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url", postgres::getJdbcUrl)
            registry.add("spring.datasource.username", postgres::getUsername)
            registry.add("spring.datasource.password", postgres::getPassword)
        }
    }
}

@TestConfiguration
@EnableAutoConfiguration
@EntityScan(basePackageClasses = [DownloadJobEntity::class, DownloadChoiceSessionEntity::class, TelegramUserPreference::class])
@EnableJpaRepositories(
    basePackageClasses = [
        DownloadJobRepository::class,
        DownloadChoiceSessionRepository::class,
        TelegramUserPreferenceRepository::class,
    ],
)
@Import(DownloadJobService::class, JobStore::class)
class DownloadJobRepositoryTestApplication {
    @Bean
    fun sessions(repository: DownloadChoiceSessionRepository, jobs: DownloadJobService) = DownloadChoiceService(
        repository,
        telegramMessages(),
        Clock.systemUTC(),
        jobs,
        io.mockk.mockk<PlatformAvailability>(relaxed = true),
    )
}
