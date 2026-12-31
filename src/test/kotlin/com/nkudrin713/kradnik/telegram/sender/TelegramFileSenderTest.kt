package com.nkudrin713.kradnik.telegram.sender

import com.nkudrin713.kradnik.download.AudioMetadata
import com.nkudrin713.kradnik.download.DownloadedFile
import com.nkudrin713.kradnik.download.MediaArtifact
import com.nkudrin713.kradnik.download.OutputType
import com.nkudrin713.kradnik.download.PostMedia
import com.nkudrin713.kradnik.download.PostMediaKind
import com.nkudrin713.kradnik.download.testSpec
import com.nkudrin713.kradnik.queue.DownloadJob
import com.nkudrin713.kradnik.queue.JobRecipient
import com.nkudrin713.kradnik.telegram.MessageAddress
import com.nkudrin713.kradnik.telegram.TelegramSendException
import com.nkudrin713.kradnik.telegram.TelegramSendFailureKind
import com.nkudrin713.kradnik.telegram.config.TelegramBotProperties
import com.nkudrin713.kradnik.telegram.telegramMessages
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class TelegramFileSenderTest {
    @Test
    fun sendsAndCachesTheProducedPostTextInsteadOfTheMenuText(@TempDir directory: Path) = runTest {
        val context = DeliveryContext.Chat(100, postText = "Menu text")
        val items = listOf(PostMedia(PostMediaKind.PHOTO, directory.resolve("photo.jpg")))
        val cached = listOf(CachedPostItem(PostMediaKind.PHOTO, "file"))
        coEvery { postSender.send(context, items, "Produced text") } returns cached
        assertEquals(TelegramReceiptCodec.post(cached, "Produced text"), sender.send(context, MediaArtifact.Post(items, "Produced text")))
        coEvery { postSender.sendCached(context, cached, "Cached text") } returns cached
        val receipt = TelegramReceiptCodec.post(cached, "Cached text")
        assertEquals(receipt, sender.sendCached(context, OutputType.POST, receipt))
        coEvery { postSender.sendCached(context, cached, null) } returns cached
        val withoutText = TelegramReceiptCodec.post(cached, null)
        assertEquals(withoutText, sender.sendCached(context, OutputType.POST, withoutText))
    }
    private val telegramMediaSender: TelegramMediaSender = mockk()
    private val postSender: TelegramPostSender = mockk()
    private val sender = TelegramFileSender(
        telegramMediaSender = telegramMediaSender,
        postSender = postSender,
        properties = TelegramBotProperties(token = "token", fileStorageChatId = 900),
    )

    @Test
    fun rejectsInlinePostsBeforeSending(@TempDir directory: Path) = runTest {
        val inline = DeliveryContext.Inline("inline")
        val post = MediaArtifact.Post(listOf(PostMedia(PostMediaKind.PHOTO, directory.resolve("photo.jpg"))), "Caption")
        val receipt = TelegramReceiptCodec.post(listOf(CachedPostItem(PostMediaKind.PHOTO, "id")), "Caption")
        assertFailsWith<IllegalArgumentException> { sender.send(inline, post) }
        assertFailsWith<IllegalArgumentException> { sender.sendCached(inline, OutputType.POST, receipt) }
        coVerify(exactly = 0) { postSender.send(any(), any(), any()) }
        coVerify(exactly = 0) { postSender.sendCached(any(), any(), any()) }
    }

    @Test
    fun automaticVideoIncludesTheSameFormatButtonOnFreshAndCachedDelivery(@TempDir tempDir: Path) = runTest {
        val job = DownloadJob(testSpec(), 123, JobRecipient(100, 100, 200, automatic = true))
        val chat = DeliveryContext.fromJob(job, telegramMessages()) as DeliveryContext.Chat
        val keyboard = requireNotNull(chat.keyboard)
        assertEquals("job:other:123", keyboard.inlineKeyboard().single().single().callbackData)
        val file = tempDir.resolve("video.mp4")
        coEvery { telegramMediaSender.sendVideo(100, any(), 200, null, keyboard) } returns "file-id"
        assertEquals("file-id", sender.send(chat, MediaArtifact.Video(file)))
        assertEquals("file-id", sender.sendCached(chat, OutputType.VIDEO, "file-id"))
        coVerify { telegramMediaSender.sendVideo(100, TelegramInput.Local(file), 200, null, keyboard) }
        coVerify { telegramMediaSender.sendVideo(100, TelegramInput.Stored("file-id"), 200, null, keyboard) }
    }

    @Test
    fun sendsVideoFile(@TempDir tempDir: Path) = runTest {
        val file = DownloadedFile(tempDir.resolve("video.mp4"), sizeBytes = 123)
        coEvery {
            telegramMediaSender.sendVideo(
                chatId = 100,
                file = TelegramInput.Local(file.file),
                replyToMessageId = 200,
            )
        } returns "video-id"

        val actual = sender.send(DeliveryContext.Chat(100, 200), MediaArtifact.Video(file.file))

        assertEquals("video-id", actual)
        coVerify {
            telegramMediaSender.sendVideo(
                chatId = 100,
                file = TelegramInput.Local(file.file),
                replyToMessageId = 200,
            )
        }
    }

    @Test
    fun sendsAudioFile(@TempDir tempDir: Path) = runTest {
        val file = DownloadedFile(tempDir.resolve("audio.mp3"), sizeBytes = 123)
        coEvery {
            telegramMediaSender.sendAudio(
                chatId = 100,
                file = TelegramInput.Local(file.file),
                title = "audio title",
                performer = "artist",
                durationSeconds = 120,
                replyToMessageId = 200,
            )
        } returns "audio-id"

        val actual = sender.send(DeliveryContext.Chat(100, 200), MediaArtifact.Audio(file.file, AudioMetadata("audio title", "artist", 120)))

        assertEquals("audio-id", actual)
        coVerify {
            telegramMediaSender.sendAudio(
                chatId = 100,
                file = TelegramInput.Local(file.file),
                title = "audio title",
                performer = "artist",
                durationSeconds = 120,
                replyToMessageId = 200,
            )
        }
    }

    @Test
    fun sendsCoverFileAsDocument(@TempDir tempDir: Path) = runTest {
        val file = DownloadedFile(tempDir.resolve("cover.jpg"), sizeBytes = 123)
        coEvery {
            telegramMediaSender.sendDocument(100, TelegramInput.Local(file.file), replyToMessageId = 200)
        } returns "cover-id"

        val actual = sender.send(DeliveryContext.Chat(100, 200), MediaArtifact.Document(file.file))

        assertEquals("cover-id", actual)
        coVerify { telegramMediaSender.sendDocument(100, TelegramInput.Local(file.file), replyToMessageId = 200) }
    }

    @Test
    fun sendsImageGroupAndEncodesEveryFileId(@TempDir tempDir: Path) = runTest {
        val first = tempDir.resolve("01.jpg")
        val second = tempDir.resolve("02.jpg")
        val file = DownloadedFile(first, sizeBytes = 123, additionalFiles = listOf(second))
        coEvery {
            telegramMediaSender.sendPhotos(100, listOf(first, second).map(TelegramInput::Local), replyToMessageId = 200)
        } returns listOf("photo-1", "photo-2")

        val actual = sender.send(DeliveryContext.Chat(100, 200), MediaArtifact.Photos(file.files))

        assertEquals("photo-group:[\"photo-1\",\"photo-2\"]", actual)
    }

    @Test
    fun sendsCachedVideo() = runTest {
        coEvery {
            telegramMediaSender.sendVideo(
                chatId = 100,
                file = TelegramInput.Stored("cached-id"),
                replyToMessageId = 200,
            )
        } returns "video-id"

        val actual = sender.sendCached(DeliveryContext.Chat(100, 200), OutputType.VIDEO, "cached-id")

        assertEquals("video-id", actual)
        coVerify {
            telegramMediaSender.sendVideo(
                chatId = 100,
                file = TelegramInput.Stored("cached-id"),
                replyToMessageId = 200,
            )
        }
    }

    @Test
    fun attachesTextToLegacyCachedVideoPost() = runTest {
        val context = DeliveryContext.Chat(100, 200, postText = "Post <text>")
        val items = listOf(CachedPostItem(PostMediaKind.VIDEO, "cached-id"))
        coEvery { postSender.sendCached(context, items) } returns items
        val actual = sender.sendCached(context, OutputType.VIDEO, "cached-id")
        assertEquals(TelegramReceiptCodec.post(items), actual)
        coVerify(exactly = 0) { telegramMediaSender.sendMonospaceText(any(), any(), any()) }
        coVerify(exactly = 0) { telegramMediaSender.sendVideo(any(), any(), any()) }
    }

    @Test
    fun sendsCachedAudio() = runTest {
        coEvery {
            telegramMediaSender.sendAudio(
                chatId = 100,
                file = TelegramInput.Stored("cached-id"),
                replyToMessageId = 200,
            )
        } returns "audio-id"

        val actual = sender.sendCached(DeliveryContext.Chat(100, 200), OutputType.AUDIO, "cached-id")

        assertEquals("audio-id", actual)
        coVerify {
            telegramMediaSender.sendAudio(
                chatId = 100,
                file = TelegramInput.Stored("cached-id"),
                replyToMessageId = 200,
            )
        }
    }

    @Test
    fun onlyAnInvalidCachedReferenceRequestsAFreshDownload() = runTest {
        val context = DeliveryContext.Chat(100, 200)
        coEvery { telegramMediaSender.sendAudio(100, TelegramInput.Stored("stale"), replyToMessageId = 200) } throws TelegramSendException(400, "wrong file identifier")
        assertNull(sender.sendCached(context, OutputType.AUDIO, "stale"))

        val timeout = java.net.SocketTimeoutException("unknown delivery outcome")
        coEvery { telegramMediaSender.sendAudio(100, TelegramInput.Stored("cached"), replyToMessageId = 200) } throws timeout
        assertEquals(timeout, assertFailsWith<java.net.SocketTimeoutException> { sender.sendCached(context, OutputType.AUDIO, "cached") })

        for (error in listOf(TelegramSendException(500, "server unavailable"), TelegramSendException(400, "chat not found"))) {
            coEvery { telegramMediaSender.sendAudio(100, TelegramInput.Stored("cached"), replyToMessageId = 200) } throws error
            assertEquals(error, assertFailsWith<TelegramSendException> { sender.sendCached(context, OutputType.AUDIO, "cached") })
        }
    }

    @Test
    fun sendsCachedCoverDocument() = runTest {
        coEvery {
            telegramMediaSender.sendDocument(100, TelegramInput.Stored("cached-id"), replyToMessageId = 200)
        } returns "cover-id"

        val actual = sender.sendCached(DeliveryContext.Chat(100, 200), OutputType.COVER, "cached-id")

        assertEquals("cover-id", actual)
        coVerify { telegramMediaSender.sendDocument(100, TelegramInput.Stored("cached-id"), replyToMessageId = 200) }
    }

    @Test
    fun sendsCachedImageGroup() = runTest {
        coEvery {
            telegramMediaSender.sendPhotos(
                chatId = 100,
                files = listOf("cached-1", "cached-2").map(TelegramInput::Stored),
                replyToMessageId = 200,
            )
        } returns listOf("photo-1", "photo-2")

        val actual = sender.sendCached(
            DeliveryContext.Chat(100, 200),
            OutputType.IMAGES,
            TelegramReceiptCodec.photos(listOf("cached-1", "cached-2")),
        )

        assertEquals("photo-group:[\"photo-1\",\"photo-2\"]", actual)
    }

    @Test
    fun rejectsImageGroupInInlineMode(@TempDir tempDir: Path) = runTest {
        val job = job(OutputType.IMAGES, MessageAddress.Inline("inline-message"))

        assertFailsWith<TelegramSendException> {
            sender.send(DeliveryContext.fromJob(job), MediaArtifact.Photos(listOf(tempDir.resolve("01.jpg"))))
        }
    }

    @Test
    fun uploadsFreshInlineVideoToStorageAndEditsGuestMessage(@TempDir tempDir: Path) = runTest {
        val file = DownloadedFile(tempDir.resolve("video.mp4"), sizeBytes = 123)
        val job = job(OutputType.VIDEO, MessageAddress.Inline("inline-message"))
        coEvery { telegramMediaSender.sendVideo(chatId = 900, file = TelegramInput.Local(file.file)) } returns "stored-id"
        coEvery { telegramMediaSender.editInlineVideo("inline-message", "stored-id") } returns "stored-id"

        val actual = sender.send(DeliveryContext.fromJob(job), MediaArtifact.Video(file.file))

        assertEquals("stored-id", actual)
        coVerify { telegramMediaSender.sendVideo(chatId = 900, file = TelegramInput.Local(file.file)) }
        coVerify { telegramMediaSender.editInlineVideo("inline-message", "stored-id") }
    }

    @Test
    fun editsGuestMessageWithCachedAudio() = runTest {
        val job = job(OutputType.AUDIO, MessageAddress.Inline("inline-message"))
        coEvery {
            telegramMediaSender.editInlineAudio(
                inlineMessageId = "inline-message",
                fileId = "cached-id",
                title = null,
                performer = null,
                durationSeconds = null,
            )
        } returns "cached-id"

        val withoutStorage = TelegramFileSender(telegramMediaSender, TelegramBotProperties(token = "token"), postSender)
        val actual = withoutStorage.sendCached(DeliveryContext.fromJob(job), job.spec.outputType, "cached-id")

        assertEquals("cached-id", actual)
    }

    @Test
    fun rejectsFreshInlineFileWithoutStorageChat(@TempDir tempDir: Path) = runTest {
        val unconfiguredSender = TelegramFileSender(
            telegramMediaSender = telegramMediaSender,
            postSender = postSender,
            properties = TelegramBotProperties(token = "token"),
        )
        val job = job(OutputType.COVER, MessageAddress.Inline("inline-message"))

        val error = assertFailsWith<TelegramSendException> {
            unconfiguredSender.send(DeliveryContext.fromJob(job), MediaArtifact.Document(tempDir.resolve("cover.jpg")))
        }

        assertEquals(TelegramSendFailureKind.OTHER, error.kind)
    }

    @Test
    fun uploadsFreshInlineAudioWithMetadataBeforeEditing(@TempDir tempDir: Path) = runTest {
        val artifact = MediaArtifact.Audio(tempDir.resolve("audio.mp3"), AudioMetadata("Title", "Artist", 120))
        coEvery { telegramMediaSender.sendAudio(900, TelegramInput.Local(artifact.file), "Title", "Artist", 120) } returns "stored-audio"
        coEvery { telegramMediaSender.editInlineAudio("inline", "stored-audio", "Title", "Artist", 120) } returns "stored-audio"

        val receipt = sender.send(DeliveryContext.Inline("inline"), artifact)

        assertEquals("stored-audio", receipt)
        coVerifyOrder {
            telegramMediaSender.sendAudio(900, TelegramInput.Local(artifact.file), "Title", "Artist", 120)
            telegramMediaSender.editInlineAudio("inline", "stored-audio", "Title", "Artist", 120)
        }
    }

    @Test
    fun uploadsFreshInlineDocumentWithoutSendingPostText(@TempDir tempDir: Path) = runTest {
        val artifact = MediaArtifact.Document(tempDir.resolve("cover.jpg"))
        coEvery { telegramMediaSender.sendDocument(900, TelegramInput.Local(artifact.file)) } returns "stored-document"
        coEvery { telegramMediaSender.editInlineDocument("inline", "stored-document") } returns "stored-document"

        sender.send(DeliveryContext.Inline("inline"), artifact)

        coVerifyOrder {
            telegramMediaSender.sendDocument(900, TelegramInput.Local(artifact.file))
            telegramMediaSender.editInlineDocument("inline", "stored-document")
        }
        coVerify(exactly = 0) { telegramMediaSender.sendMonospaceText(any(), any(), any()) }
    }

    @Test
    fun sendsLegacyPhotosAndCaptionTogether(@TempDir tempDir: Path) = runTest {
        val files = listOf(tempDir.resolve("01.jpg"), tempDir.resolve("02.jpg"))
        val context = DeliveryContext.Chat(100, 200, postText = "Saved <text>")
        val items = files.map { PostMedia(PostMediaKind.PHOTO, it) }
        val cached = listOf(CachedPostItem(PostMediaKind.PHOTO, "one"), CachedPostItem(PostMediaKind.PHOTO, "two"))
        coEvery { postSender.send(context, items) } returns cached
        assertEquals(TelegramReceiptCodec.post(cached), sender.send(context, MediaArtifact.Photos(files)))
        coVerify(exactly = 0) { telegramMediaSender.sendPhotos(any(), any(), any()) }
        coVerify(exactly = 0) { telegramMediaSender.sendMonospaceText(any(), any(), any()) }
    }

    @Test
    fun propagatesPostFailureWithoutSendingSeparateMedia(@TempDir tempDir: Path) = runTest {
        val file = tempDir.resolve("video.mp4")
        coEvery { postSender.send(any(), any(), any()) } throws TelegramSendException("Post failed")
        assertFailsWith<TelegramSendException> {
            sender.send(DeliveryContext.Chat(100, 200, postText = "Saved text"), MediaArtifact.Video(file))
        }
        coVerify(exactly = 1) { postSender.send(any(), any(), any()) }
        coVerify(exactly = 0) { telegramMediaSender.sendVideo(any(), any(), any()) }
    }

    private fun job(outputType: OutputType, address: MessageAddress? = null): DownloadJob {
        return DownloadJob(
            recipient = JobRecipient(0, 100, 200),
            id = 1,
            statusAddress = address,
            spec = testSpec().copy(outputType = outputType),
        )
    }
}
