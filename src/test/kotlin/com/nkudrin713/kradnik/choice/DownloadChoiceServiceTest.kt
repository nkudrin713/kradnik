package com.nkudrin713.kradnik.choice

import com.nkudrin713.kradnik.download.OutputType
import com.nkudrin713.kradnik.download.PlaylistPlan
import com.nkudrin713.kradnik.download.SinglePlan
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.queue.DownloadJobService
import com.nkudrin713.kradnik.queue.JobRecipient
import com.nkudrin713.kradnik.source.DownloadPlatform
import com.nkudrin713.kradnik.source.ExtractorSettings
import com.nkudrin713.kradnik.source.PlatformAvailability
import com.nkudrin713.kradnik.source.SourceRef
import com.nkudrin713.kradnik.source.SourceRequest
import com.nkudrin713.kradnik.telegram.MessageAddress
import com.nkudrin713.kradnik.telegram.telegramMessages
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DownloadChoiceServiceTest {
    private val now = Instant.parse("2026-09-10T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val repository: DownloadChoiceSessionRepository = mockk()
    private val jobs = mockk<DownloadJobService>()
    private val admission = mockk<PlatformAvailability>(relaxed = true)
    private val service = DownloadChoiceService(
        repository = repository,
        messages = telegramMessages(),
        clock = clock,
        jobs = jobs,
        admission = admission,
        consumedSessionTtl = Duration.ofMinutes(30),
        unselectedSessionMaxAge = Duration.ofDays(30),
    )

    init {
        every { repository.save(any<DownloadChoiceSessionEntity>()) } answers { firstArg() }
    }

    @Test
    fun createsSessionWithPlanSnapshot() {
        val plan = DownloadChoicePlan(DownloadChoiceMediaInfo(title = "Title", durationSeconds = 120), listOf(option()))
        val actual = service.create(createCommand(), plan)

        assertEquals(300, actual.telegramUserId)
        assertEquals(BotLanguage.EN, actual.language)
        assertEquals(listOf("video_720"), actual.options.map { it.key })
        assertEquals(now.plus(Duration.ofMinutes(30)), actual.cleanupAfter)
    }

    @Test
    fun repeatsSavedDownloadWithSubtitlesUsingCallbackUpdateId() {
        val spec = (option().spec as SinglePlan).copy(subtitles = true, cacheKey = "subtitled")
        val saved = service.createDownloadRetry(createCommand(), spec)
        val converter = DownloadChoiceOptionsJsonConverter()
        val session = saved.copy(
            options = converter.convertToEntityAttribute(converter.convertToDatabaseColumn(saved.options)),
            createdAt = now,
        )
        val entity = DownloadChoiceSessionEntity(session)
        every { repository.findForUpdate(session.token) } returns entity
        every { jobs.createJob(any()) } returns mockk()

        val command = selectCommand(session.token).copy(optionKey = REPEAT_LAST_OPTION_KEY)
        val ready = assertIs<DownloadChoiceSelection.Ready>(service.select(command))
        assertNotNull(service.enqueue(ready, MessageAddress.Chat(100, 777)))
        verify(exactly = 1) { jobs.createJob(match { it.spec == spec && it.telegramUpdateId == command.callbackUpdateId }) }
    }

    @Test
    fun storesUrlWhenFormatLookupFails() {
        val result = service.createRetry(createCommand(BotLanguage.RU), "https://youtu.be/id")
        assertEquals("https://youtu.be/id", result.retryUrl)
        assertTrue(result.options.isEmpty())
        assertEquals(300, result.telegramUserId)
        assertEquals(500, result.telegramMenuMessageId)
        assertEquals(BotLanguage.RU, result.language)
    }

    @Test
    fun consumesRetryOnceAndValidatesOwnerMessageAndAge() {
        val retry = session().copy(retryUrl = "https://youtu.be/id", options = emptyList())
        every { repository.findForUpdate(retry.token) } returns DownloadChoiceSessionEntity(retry)
        val command = selectCommand(retry.token).copy(optionKey = REPEAT_LAST_OPTION_KEY)
        assertEquals(DownloadChoiceSelection.NotOwner, service.select(command.copy(telegramUserId = 301)))
        assertEquals(DownloadChoiceSelection.Invalid, service.select(command.copy(address = MessageAddress.Chat(100, 501))))
        every { repository.findForUpdate(retry.token) } returns DownloadChoiceSessionEntity(retry.copy(createdAt = now.minus(Duration.ofDays(31))))
        assertEquals(DownloadChoiceSelection.Invalid, service.select(command))
        val entity = DownloadChoiceSessionEntity(retry)
        every { repository.findForUpdate(retry.token) } returns entity
        val result = assertIs<DownloadChoiceSelection.Retry>(service.select(command))
        assertEquals("https://youtu.be/id", result.url)
        assertNull(retry.selectedAt)
        assertEquals(now, result.session.selectedAt)
        assertEquals(result.session, entity.snapshot())
        assertEquals(DownloadChoiceSelection.AlreadySelected, service.select(command))
    }

    @Test
    fun inlineRetryRequiresOriginalInlineMessage() {
        val retry = session().copy(retryUrl = "https://youtu.be/id", telegramInlineMessageId = "original")
        every { repository.findForUpdate(retry.token) } returns DownloadChoiceSessionEntity(retry)
        val command = selectCommand(retry.token).copy(optionKey = REPEAT_LAST_OPTION_KEY, address = MessageAddress.Inline("other"))
        assertEquals(DownloadChoiceSelection.Invalid, service.select(command))
        assertIs<DownloadChoiceSelection.Retry>(service.select(command.copy(address = MessageAddress.Inline("original"))))
    }

    @Test
    fun togglingSubtitlesDoesNotConsumeMenuAndOnlyEligibleVideosGetSeparateCacheKeys() {
        val session = session(option().copy(supportsSubtitles = true))
        every { repository.findByToken(session.token) } returns DownloadChoiceSessionEntity(session)
        val command = selectCommand(session.token)
        assertEquals(DownloadChoiceSelection.Toggle(session, true), service.select(command.copy(optionKey = SUBTITLES_ON)))
        assertEquals(DownloadChoiceSelection.Toggle(session, false), service.select(command.copy(optionKey = SUBTITLES_OFF)))
        val checked = command.copy(optionKey = "sub_video_720")
        val plan = assertIs<DownloadChoiceSelection.Ready>(service.select(checked)).option.spec
        assertEquals(true, assertIs<SinglePlan>(plan).subtitles)
        assertEquals("cache:subs:v2", plan.cacheKey)
        assertEquals("cache", assertIs<DownloadChoiceSelection.Ready>(service.select(command)).option.spec.cacheKey)
        every { repository.findByToken(session.token) } returns DownloadChoiceSessionEntity(session.copy(options = listOf(option())))
        assertEquals(DownloadChoiceSelection.Invalid, service.select(checked))
        assertEquals(DownloadChoiceSelection.Invalid, service.select(command.copy(optionKey = SUBTITLES_ON)))
    }

    @Test
    fun previewDoesNotLockOrConsumeAnAvailableOption() {
        val session = session()
        every { repository.findByToken(session.token) } returns DownloadChoiceSessionEntity(session)

        val actual = service.select(selectCommand(session.token))

        assertIs<DownloadChoiceSelection.Ready>(actual)
        assertNull(session.selectedAt)
        verify(exactly = 0) { repository.findForUpdate(any()) }
    }

    @Test
    fun cancelsUnselectedMenu() {
        val session = session()
        val entity = DownloadChoiceSessionEntity(session)
        every { repository.findForUpdate(session.token) } returns entity

        val actual = service.select(selectCommand(session.token).copy(optionKey = CANCEL_OPTION_KEY))

        assertIs<DownloadChoiceSelection.Cancelled>(actual)
        val consumed = session.copy(selectedAt = now, cleanupAfter = now.plus(Duration.ofMinutes(30)))
        assertEquals(consumed, entity.snapshot())
        assertNull(session.selectedAt)
    }

    @ParameterizedTest
    @EnumSource(SessionAccessCase::class)
    fun selectionAndCancellationRejectTheSameInvalidSessions(case: SessionAccessCase) {
        var session = session()
        var command = selectCommand(session.token)
        when (case) {
            SessionAccessCase.MISSING -> Unit

            SessionAccessCase.FOREIGN -> session = session.copy(telegramUserId = 301)

            SessionAccessCase.WRONG_CHAT -> command = command.copy(address = MessageAddress.Chat(101, 500))

            SessionAccessCase.WRONG_MESSAGE -> command = command.copy(address = MessageAddress.Chat(100, 501))

            SessionAccessCase.WRONG_INLINE -> {
                session = session.copy(telegramInlineMessageId = "original")
                command = command.copy(address = MessageAddress.Inline("other"))
            }

            SessionAccessCase.INLINE_AS_CHAT -> session = session.copy(telegramInlineMessageId = "original")

            SessionAccessCase.SELECTED -> session = session.copy(selectedAt = now)

            SessionAccessCase.EXPIRED -> session = session.copy(createdAt = now.minus(Duration.ofDays(30)))

            SessionAccessCase.MISSING_CREATION_DATE -> session = session.copy(createdAt = null)

            SessionAccessCase.FOREIGN_AND_SELECTED -> {
                session = session.copy(telegramUserId = 301, selectedAt = now)
            }

            SessionAccessCase.WRONG_MESSAGE_AND_SELECTED -> {
                command = command.copy(address = MessageAddress.Chat(100, 501))
                session = session.copy(selectedAt = now)
            }

            SessionAccessCase.SELECTED_AND_EXPIRED -> {
                session = session.copy(selectedAt = now, createdAt = now.minus(Duration.ofDays(30)))
            }
        }
        val entity = DownloadChoiceSessionEntity(session).takeUnless { case == SessionAccessCase.MISSING }
        every { repository.findForUpdate(session.token) } returns entity
        every { repository.findByToken(session.token) } returns entity
        val selection = service.select(command)
        val cancellation = service.select(command.copy(optionKey = CANCEL_OPTION_KEY))
        if (entity != null) assertEquals(session, entity.snapshot())
        when (case) {
            SessionAccessCase.FOREIGN, SessionAccessCase.FOREIGN_AND_SELECTED -> {
                assertEquals(DownloadChoiceSelection.NotOwner, selection)
                assertEquals(DownloadChoiceSelection.NotOwner, cancellation)
            }

            SessionAccessCase.SELECTED, SessionAccessCase.SELECTED_AND_EXPIRED -> {
                assertEquals(DownloadChoiceSelection.AlreadySelected, selection)
                assertEquals(DownloadChoiceSelection.AlreadySelected, cancellation)
            }

            else -> {
                assertEquals(DownloadChoiceSelection.Invalid, selection)
                assertEquals(DownloadChoiceSelection.Invalid, cancellation)
            }
        }
        verify(exactly = 0) { repository.save(any<DownloadChoiceSessionEntity>()) }
    }

    @Test
    fun cancelsInlineSessionAtItsOriginalMessageAndConsumesItOnce() {
        val session = session().copy(telegramInlineMessageId = "original")
        val entity = DownloadChoiceSessionEntity(session)
        every { repository.findForUpdate(session.token) } returns entity
        val command = SelectDownloadChoiceCommand(session.token, CANCEL_OPTION_KEY, 300, MessageAddress.Inline("original"), 1000)

        assertIs<DownloadChoiceSelection.Cancelled>(service.select(command))
        val consumed = session.copy(selectedAt = now, cleanupAfter = now.plus(Duration.ofMinutes(30)))
        assertEquals(consumed, entity.snapshot())
        assertNull(session.selectedAt)
        assertEquals(DownloadChoiceSelection.AlreadySelected, service.select(command))
    }

    enum class SessionAccessCase {
        MISSING,
        FOREIGN,
        WRONG_CHAT,
        WRONG_MESSAGE,
        WRONG_INLINE,
        INLINE_AS_CHAT,
        SELECTED,
        EXPIRED,
        MISSING_CREATION_DATE,
        FOREIGN_AND_SELECTED,
        WRONG_MESSAGE_AND_SELECTED,
        SELECTED_AND_EXPIRED,
    }

    @Test
    fun directOnlyPlansDoNotConsumeInlineMenusEvenWithLegacyButtonKeys() {
        val video = option().spec as SinglePlan
        val plans = listOf(
            video.copy(outputType = OutputType.IMAGES) to MessageKey.ERROR_IMAGES_DIRECT_CHAT_ONLY,
            video.copy(outputType = OutputType.POST) to MessageKey.ERROR_POST_DIRECT_CHAT_ONLY,
            video.copy(postText = "Caption") to MessageKey.ERROR_POST_DIRECT_CHAT_ONLY,
            PlaylistPlan(video.source, "playlist", emptyList()) to MessageKey.ERROR_PLAYLIST_DIRECT_CHAT_ONLY,
        )
        for ((plan, message) in plans) {
            val session = session(option().copy(spec = plan)).copy(telegramMenuMessageId = null, telegramInlineMessageId = "inline-message")
            every { repository.findByToken(session.token) } returns DownloadChoiceSessionEntity(session)
            val command = selectCommand(session.token).copy(address = MessageAddress.Inline("inline-message"))
            val result = service.select(command)
            assertEquals(DownloadChoiceSelection.Unavailable(telegramMessages().text(session.language, message)), result)
            assertNull(session.selectedAt)
        }
        verify(exactly = 0) { repository.save(any<DownloadChoiceSessionEntity>()) }
    }

    @Test
    fun selectsInlineSessionByInlineMessageId() {
        val session = session().copy(telegramMenuMessageId = null, telegramInlineMessageId = "inline-message")
        every { repository.findByToken(session.token) } returns DownloadChoiceSessionEntity(session)

        val actual = service.select(
            selectCommand(session.token).copy(
                address = MessageAddress.Inline("inline-message"),
            ),
        )

        assertIs<DownloadChoiceSelection.Ready>(actual)
    }

    @Test
    fun rejectsForeignUnavailableAndRepeatedSelections() {
        val missingToken = UUID.randomUUID()
        every { repository.findByToken(missingToken) } returns null
        assertEquals(DownloadChoiceSelection.Invalid, service.select(selectCommand(missingToken)))

        val foreign = session()
        every { repository.findByToken(foreign.token) } returns DownloadChoiceSessionEntity(foreign)
        assertEquals(
            DownloadChoiceSelection.NotOwner,
            service.select(selectCommand(foreign.token).copy(telegramUserId = 301)),
        )

        val unavailable = session(option = option(available = false))
        every { repository.findByToken(unavailable.token) } returns DownloadChoiceSessionEntity(unavailable)
        assertIs<DownloadChoiceSelection.Unavailable>(service.select(selectCommand(unavailable.token)))

        val selected = session().copy(selectedAt = now)
        every { repository.findByToken(selected.token) } returns DownloadChoiceSessionEntity(selected)
        assertEquals(DownloadChoiceSelection.AlreadySelected, service.select(selectCommand(selected.token)))
    }

    @Test
    fun selectsAvailableOptionAfterRetentionDeadline() {
        val session = session().copy(cleanupAfter = now.minusSeconds(1))
        every { repository.findByToken(session.token) } returns DownloadChoiceSessionEntity(session)

        val actual = service.select(selectCommand(session.token))

        assertIs<DownloadChoiceSelection.Ready>(actual)
        assertNull(session.selectedAt)
        val entity = DownloadChoiceSessionEntity(session)
        every { repository.findForUpdate(session.token) } returns entity
        every { jobs.createJob(any()) } returns mockk()
        assertNotNull(service.enqueue(actual, MessageAddress.Chat(100, 777)))
        assertEquals(session.copy(selectedAt = now, cleanupAfter = now.plus(Duration.ofMinutes(30))), entity.snapshot())
        assertNull(actual.session.selectedAt)
    }

    @Test
    fun rejectsUnselectedSessionAtAbsoluteMaxAge() {
        val session = session().copy(createdAt = now.minus(Duration.ofDays(30)))
        every { repository.findByToken(session.token) } returns DownloadChoiceSessionEntity(session)

        val actual = service.select(selectCommand(session.token))

        assertEquals(DownloadChoiceSelection.Invalid, actual)
        assertNull(session.selectedAt)
    }

    @Test
    fun rechecksSnapshotAndAccessUnderLockBeforeInserting() {
        val preview = session()
        every { repository.findByToken(preview.token) } returns DownloadChoiceSessionEntity(preview)
        val ready = assertIs<DownloadChoiceSelection.Ready>(service.select(selectCommand(preview.token)))
        val changed = listOf(
            preview.copy(telegramUserId = preview.telegramUserId + 1),
            session().copy(telegramMenuMessageId = 700),
            session().copy(createdAt = now.minus(Duration.ofDays(30))),
            session().copy(selectedAt = now),
            preview.copy(telegramUpdateId = preview.telegramUpdateId + 1),
            session(option(available = false)),
            session(option().copy(label = "changed")),
            session().copy(options = emptyList()),
        )
        for (locked in changed) {
            val entity = DownloadChoiceSessionEntity(locked.copy(token = preview.token))
            every { repository.findForUpdate(preview.token) } returns entity
            assertNull(service.enqueue(ready, MessageAddress.Chat(100, 777)))
            assertEquals(locked.copy(token = preview.token), entity.snapshot())
        }
        verify(exactly = 0) { jobs.createJob(any()) }
        verify(exactly = 0) { repository.save(any<DownloadChoiceSessionEntity>()) }
    }

    @Test
    fun platformDisabledWhileSendingStatusLeavesTheMenuOpen() {
        val session = session()
        every { repository.findByToken(session.token) } returns DownloadChoiceSessionEntity(session)
        val entity = DownloadChoiceSessionEntity(session)
        every { repository.findForUpdate(session.token) } returns entity
        val ready = assertIs<DownloadChoiceSelection.Ready>(service.select(selectCommand(session.token)))
        every { admission.requireEnabled(DownloadPlatform.YOUTUBE) } throws IllegalStateException("disabled")

        assertFailsWith<IllegalStateException> { service.enqueue(ready, MessageAddress.Chat(100, 777)) }
        assertEquals(session, entity.snapshot())

        verify(exactly = 0) { repository.save(any<DownloadChoiceSessionEntity>()) }
        verify(exactly = 0) { jobs.createJob(any()) }
    }

    @Test
    fun onlyReleasesTheMatchingRetryClaim() {
        val session = session().copy(selectedAt = now, retryUrl = URL)
        val entity = DownloadChoiceSessionEntity(session)
        every { repository.findForUpdate(session.token) } returns entity

        val previous = session().copy(token = session.token, selectedAt = now.minusSeconds(1))
        service.releaseRetry(DownloadChoiceSelection.Retry(previous, URL))
        service.releaseRetry(DownloadChoiceSelection.Retry(session, "other"))
        assertEquals(session, entity.snapshot())
        verify(exactly = 0) { repository.save(any<DownloadChoiceSessionEntity>()) }

        service.releaseRetry(DownloadChoiceSelection.Retry(session, URL))
        assertEquals(session.copy(selectedAt = null), entity.snapshot())
        assertEquals(now, session.selectedAt)
    }

    @Test
    fun deletesExpiredConsumedAndUnselectedSessions() {
        every { repository.deleteConsumed(now) } returns 2
        every { repository.deleteExpiredUnselected(now.minus(Duration.ofDays(30))) } returns 3

        service.deleteExpiredSessions()

        verify(exactly = 1) { repository.deleteConsumed(now) }
        verify(exactly = 1) { repository.deleteExpiredUnselected(now.minus(Duration.ofDays(30))) }
    }

    @Test
    fun rejectsNonPositiveUnselectedSessionMaxAge() {
        assertFailsWith<IllegalArgumentException> {
            DownloadChoiceService(
                repository = repository,
                messages = telegramMessages(),
                clock = clock,
                jobs = jobs,
                admission = admission,
                consumedSessionTtl = Duration.ofMinutes(30),
                unselectedSessionMaxAge = Duration.ZERO,
            )
        }
    }

    private fun createCommand(language: BotLanguage = BotLanguage.EN) = CreateDownloadChoiceSessionCommand(
        JobRecipient(300, 100, 200, language),
        400,
        MessageAddress.Chat(100, 500),
    )

    private fun selectCommand(token: UUID) = SelectDownloadChoiceCommand(token, "video_720", 300, MessageAddress.Chat(100, 500), 1000)

    private fun session(option: DownloadChoiceOptionSnapshot = option()): DownloadChoiceSession {
        return DownloadChoiceSession(
            token = UUID.randomUUID(),
            telegramUserId = 300,
            telegramChatId = 100,
            telegramUpdateId = 400,
            telegramRequestMessageId = 200,
            telegramMenuMessageId = 500,
            options = listOf(option),
            cleanupAfter = now.plusSeconds(60),
            createdAt = now.minus(Duration.ofDays(1)),
        )
    }

    private fun option(available: Boolean = true): DownloadChoiceOptionSnapshot {
        return DownloadChoiceOptionSnapshot(
            key = "video_720",
            label = "720p",
            sizeBytes = 100_000_000,
            approximateSize = false,
            available = available,
            unavailableReason = if (available) null else "too large",
            spec = SinglePlan(
                source = SourceRequest(SourceRef(DownloadPlatform.YOUTUBE, URL, URL), "youtube_video_720", ExtractorSettings("22")),
                cacheKey = "cache",
                outputType = OutputType.VIDEO,
            ),
        )
    }

    private companion object {
        private const val URL = "https://example.com/video"
    }
}
