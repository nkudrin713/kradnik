package com.nkudrin713.kradnik.download.service

import com.nkudrin713.kradnik.download.delivery.MessageAddress
import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.JobRecipient
import com.nkudrin713.kradnik.download.domain.OutputType
import com.nkudrin713.kradnik.download.domain.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.domain.PlaylistPlan
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import com.nkudrin713.kradnik.download.source.ExtractorSettings
import com.nkudrin713.kradnik.download.source.SourceRef
import com.nkudrin713.kradnik.download.source.SourceRequest
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DownloadJobServiceTest {
    private val repository: JobStore = mockk()
    private val service = DownloadJobService(repository)

    @Test
    fun passesTheSelectedPlanAndRecipientToTheStore() {
        val savedJob = slot<CreateDownloadJobCommand>()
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
        assertEquals("preset", actual.spec.source.presetName)
        assertEquals("format", actual.spec.source.requireExtractor().formatSelector)
        assertEquals(listOf("-x", "--audio-format", "mp3"), actual.spec.source.requireExtractor().extraArgs)
        assertEquals("Post text", assertIs<SinglePlan>(created.spec).postText)
        assertEquals(MessageAddress.Chat(2, 10), actual.statusAddress)
    }

    @Test
    fun returnsNullWhenStoreRejectsADuplicateUpdate() {
        every { repository.insert(any()) } returns null
        assertNull(service.createJob(command()))
    }

    @Test
    fun finalizesCacheIdentityOnlyWhenCreatingANewJob() {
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
            assertEquals(command.spec.source.requireExtractor().formatSelector, created.spec.source.requireExtractor().formatSelector)
            assertEquals(command.spec.source.requireExtractor().extraArgs, created.spec.source.requireExtractor().extraArgs)
        }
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
                    "preset",
                    ExtractorSettings("format", listOf("-x", "--audio-format", "mp3")),
                ),
                cacheKey = "cache-key",
                outputType = OutputType.AUDIO,
                postText = "Post text",
            ),
        )
    }
}
