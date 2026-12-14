package com.nkudrin713.kradnik.download.service

import com.nkudrin713.kradnik.download.delivery.MessageAddress
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.JobRecipient
import com.nkudrin713.kradnik.download.domain.OutputType
import com.nkudrin713.kradnik.download.domain.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.domain.PlaylistPlan
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.domain.testSpec
import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import com.nkudrin713.kradnik.download.source.DownloadSettings
import com.nkudrin713.kradnik.download.source.SourceRef
import com.nkudrin713.kradnik.download.source.SourceRequest
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DownloadJobServiceTest {
    private val repository: JobStore = mockk()
    private val service = DownloadJobService(repository)

    @Test
    fun createsJobAtomicallyForTelegramUpdate() {
        val savedJob = slot<CreateDownloadJobCommand>()
        every { repository.lockTelegramUpdate(3) } returns 1
        every { repository.findByTelegramUpdateId(3) } returns null
        every { repository.insert(capture(savedJob)) } answers { firstArg<CreateDownloadJobCommand>().stored() }

        val created = service.createJob(command())
        val actual = savedJob.captured

        assertNotNull(created)
        assertEquals(42L, created.id)
        assertEquals(1, actual.recipient.userId)
        assertEquals(2, actual.recipient.chatId)
        assertEquals(3, actual.telegramUpdateId)
        assertEquals(4, actual.recipient.requestMessageId)
        assertEquals("https://example.com/raw", actual.spec.source.ref.originalUrl)
        assertEquals("https://example.com/normalized", actual.spec.source.ref.normalizedUrl)
        assertEquals("cache-key", actual.spec.cacheKey)
        assertEquals(OutputType.AUDIO, actual.spec.outputType)
        assertEquals(DownloadPlatform.YOUTUBE, actual.spec.source.ref.platform)
        assertEquals("preset", actual.spec.source.settings.presetName)
        assertEquals("format", actual.spec.source.settings.formatSelector)
        assertEquals(listOf("-x", "--audio-format", "mp3"), actual.spec.source.settings.extraArgs)
        assertEquals("Post text", created.singlePlan().postText)
        assertEquals(MessageAddress.Chat(2, 10), actual.statusAddress)
        verify { repository.lockTelegramUpdate(3) }
    }

    @Test
    fun returnsExistingJobForRepeatedTelegramUpdate() {
        val existing = DownloadJob(recipient = JobRecipient(0, 2), id = 1, spec = testSpec(), telegramUpdateId = 3)
        every { repository.lockTelegramUpdate(3) } returns 1
        every { repository.findByTelegramUpdateId(3) } returns existing

        val created = service.createJob(command())

        assertNull(created)
        verify(exactly = 0) { repository.insert(any()) }
    }

    @Test
    fun finalizesCacheIdentityOnlyWhenCreatingANewJob() {
        every { repository.lockTelegramUpdate(any()) } returns 1
        every { repository.findByTelegramUpdateId(any()) } returns null
        every { repository.insert(any()) } answers { firstArg<CreateDownloadJobCommand>().stored() }
        for ((type, key) in listOf(
            OutputType.VIDEO to "cache-key:telegram-video-h264-v1",
            OutputType.POST to "cache-key:post:v2:telegram-video-h264-v1",
            OutputType.AUDIO to "cache-key",
        )) {
            val command = command().let { it.copy(spec = (it.spec as SinglePlan).copy(outputType = type)) }
            val created = requireNotNull(service.createJob(command))
            assertEquals(key, created.spec.cacheKey)
            assertEquals("cache-key", command.spec.cacheKey)
            assertEquals(command.spec.source.settings.formatSelector, created.spec.source.settings.formatSelector)
            assertEquals(command.spec.source.settings.extraArgs, created.spec.source.settings.extraArgs)
        }
    }

    @Test
    fun failsWithBoundedDiagnostic() {
        every { repository.fail(1, any()) } returns 1
        service.markFailed(job(), "x".repeat(2000))
        verify { repository.fail(1, "x".repeat(1000)) }
    }

    @Test
    fun doesNotOverwriteTerminalJob() {
        every { repository.complete(1, "file") } returns 0
        assertFalse(service.markCompleted(job(), "file"))
    }

    @Test
    fun archivesRetainTheirSelectionWithoutSingleMediaSettings() {
        val base = command()
        val playlist = PlaylistPlan(base.spec.source, "archive", emptyList(), "My playlist", PlaylistDeliveryMode.ZIP)
        every { repository.insert(any()) } answers { firstArg<CreateDownloadJobCommand>().stored() }
        val created = assertNotNull(service.createJob(base.copy(telegramUpdateId = null, spec = playlist)))
        assertEquals(playlist, created.playlistPlan())
    }

    private fun CreateDownloadJobCommand.stored() = DownloadJob(id = 42, spec = spec, recipient = recipient)

    private fun command(): CreateDownloadJobCommand {
        return CreateDownloadJobCommand(
            recipient = JobRecipient(1, 2, 4),
            statusAddress = MessageAddress.Chat(2, 10),
            telegramUpdateId = 3,
            spec = SinglePlan(
                source = SourceRequest(
                    SourceRef(DownloadPlatform.YOUTUBE, "https://example.com/raw", "https://example.com/normalized"),
                    DownloadSettings("preset", "format", listOf("-x", "--audio-format", "mp3")),
                ),
                cacheKey = "cache-key",
                outputType = OutputType.AUDIO,
                postText = "Post text",
            ),
        )
    }

    private fun job(): DownloadJob {
        return DownloadJob(recipient = JobRecipient(0, 2), id = 1, spec = testSpec())
    }
}
