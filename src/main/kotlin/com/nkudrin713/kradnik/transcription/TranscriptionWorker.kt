package com.nkudrin713.kradnik.transcription

import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.localization.Messages
import com.nkudrin713.kradnik.process.ProcessRunner
import com.nkudrin713.kradnik.speech.SpeechRecognizer
import com.nkudrin713.kradnik.telegram.TelegramApiClient
import com.nkudrin713.kradnik.telegram.config.TelegramBotProperties
import com.pengrad.telegrambot.model.ChatMember
import com.pengrad.telegrambot.model.LinkPreviewOptions
import com.pengrad.telegrambot.model.MessageEntity
import com.pengrad.telegrambot.model.request.ReplyParameters
import com.pengrad.telegrambot.request.GetChatMember
import com.pengrad.telegrambot.request.SendMessage
import jakarta.annotation.PreDestroy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import java.nio.file.Files
import kotlin.time.TimeSource

@Component
@ConditionalOnExpression("'\${kradnik.role:ALL}' != 'BOT' && \${telegram.bot.transcription:false}")
class TranscriptionWorker(
    private val store: TranscriptionStore,
    private val downloader: TelegramFileDownloader,
    private val api: TelegramApiClient,
    private val config: TelegramBotProperties,
    private val messages: Messages,
    runner: ProcessRunner,
) {
    private val speech = SpeechRecognizer(runner)
    private val log = LoggerFactory.getLogger(javaClass)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val ready = Channel<Unit>(Channel.CONFLATED)
    private val loop = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
        var cleanup = 0L
        while (isActive) {
            try {
                if (System.currentTimeMillis() >= cleanup) {
                    store.expire()
                    store.purge()
                    cleanup = System.currentTimeMillis() + 60000
                }
                val job = store.claim()
                if (job == null) withTimeoutOrNull(4000) { ready.receive() } else process(job)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("Transcription poll failed: {}", e.javaClass.simpleName)
                delay(2000)
            }
        }
    }

    fun signal() {
        ready.trySend(Unit)
    }

    @EventListener(ApplicationReadyEvent::class)
    fun start() {
        loop.start()
    }

    @PreDestroy
    fun stop() {
        runBlocking { loop.cancelAndJoin() }
        scope.cancel()
    }

    internal suspend fun process(job: Transcription) {
        val start = TimeSource.Monotonic.markNow()
        var result = "failed"
        try {
            coroutineScope {
                val heartbeat = launch {
                    while (isActive) {
                        delay(5000)
                        if (!store.renew(job)) this@coroutineScope.cancel()
                    }
                }
                try {
                    val r = job.recording
                    val member = withTimeout(10000) {
                        api.executeIo(GetChatMember(r.chat, config.token.substringBefore(':').toLong())).chatMember()
                    }
                    if (member.status() != ChatMember.Status.administrator || !store.renew(job)) return@coroutineScope
                    val text = recognize(job)
                    if (text.isBlank()) {
                        result = "silent"
                        return@coroutineScope
                    }
                    val label = messages.text(r.language, MessageKey.GROUP_LABEL)
                    withTimeout(60000) {
                        for ((index, request) in replies(r, label, text).withIndex()) {
                            if (index != 0) delay(4000)
                            api.executeIo(request, beforeAttempt = {
                                if (!store.renew(job, sending = true)) throw CancellationException()
                                result = "unknown"
                            })
                            result = "partial"
                            store.sent(r.chat)
                        }
                    }
                    result = "delivered"
                } finally {
                    heartbeat.cancel()
                }
            }
        } catch (e: CancellationException) {
            if (result == "failed") {
                result = when {
                    !currentCoroutineContext().isActive -> "queued"
                    e is TimeoutCancellationException -> "timeout"
                    else -> "cancelled"
                }
            }
            if (!currentCoroutineContext().isActive) throw e
        } catch (e: Exception) {
            log.warn("Transcription id={} failed: {}", job.id, e.javaClass.simpleName)
        } finally {
            if (result == "queued") store.release(job) else store.finish(job, result)
            log.info("Transcription id={} type={} result={} elapsedMs={}", job.id, job.recording.kind, result, start.elapsedNow().inWholeMilliseconds)
        }
    }

    private suspend fun recognize(job: Transcription): String {
        val directory = Files.createTempDirectory("kradnik-voice-")
        try {
            val media = directory.resolve("input")
            withTimeout(30000) { downloader.fetch(job.recording, media) }
            if (!store.renew(job)) throw CancellationException()
            speech.recognize(media, directory, videoNote = job.recording.kind == "video_notes")
            val output = directory.resolve("speech.txt")
            check(Files.size(output) <= 32768L)
            return Files.readString(output).trim()
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}

internal fun replies(r: Recording, label: String, transcript: String): List<SendMessage> {
    val parts = mutableListOf<String>()
    val limit = 4096 - label.length - 16
    var rest = transcript
    while (rest.length > limit) {
        val split = rest.lastIndexOfAny(charArrayOf(' ', '\n'), limit)
        val end = when {
            split > limit / 2 -> split
            rest[limit - 1].isHighSurrogate() -> limit - 1
            else -> limit
        }
        parts += rest.substring(0, end)
        rest = rest.substring(end).trimStart()
    }
    if (rest.isNotEmpty()) parts += rest
    return parts.mapIndexed { index, body ->
        val header = if (parts.size == 1) "$label\n\n" else "$label · ${index + 1}/${parts.size}\n\n"
        SendMessage(r.chat, header + body)
            .replyParameters(ReplyParameters(r.message).allowSendingWithoutReply(false))
            .disableNotification(true)
            .protectContent(r.protected)
            .linkPreviewOptions(LinkPreviewOptions().isDisabled(true))
            .apply {
                r.thread?.let { messageThreadId(it) }
                if (body.length >= 600) entities(MessageEntity(MessageEntity.Type.expandable_blockquote, header.length, body.length))
            }
    }
}
