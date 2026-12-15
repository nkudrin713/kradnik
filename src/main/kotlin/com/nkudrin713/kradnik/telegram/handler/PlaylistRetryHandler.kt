package com.nkudrin713.kradnik.telegram.handler

import com.nkudrin713.kradnik.download.delivery.MessageAddress
import com.nkudrin713.kradnik.download.domain.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.domain.PlaylistPlan
import com.nkudrin713.kradnik.download.platform.PlatformDisabledException
import com.nkudrin713.kradnik.download.service.DownloadJobService
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.localization.Messages
import com.nkudrin713.kradnik.telegram.CallbackContext
import com.nkudrin713.kradnik.telegram.TelegramDownloadStarter
import com.nkudrin713.kradnik.telegram.TelegramSender
import com.nkudrin713.kradnik.telegram.localization.TelegramUserPreferenceService
import org.springframework.stereotype.Component

@Component
class PlaylistRetryHandler(
    private val jobs: DownloadJobService,
    private val starter: TelegramDownloadStarter,
    private val sender: TelegramSender,
    private val preferences: TelegramUserPreferenceService,
    private val messages: Messages,
) {
    fun handle(context: CallbackContext, jobId: Long, mode: PlaylistDeliveryMode) {
        val userId = context.userId
        val language = preferences.resolveLanguage(userId)
        val chatId = (context.address as? MessageAddress.Chat)?.chatId
        val source = chatId?.let { jobs.retrySource(jobId, userId, it) }
        if (source == null || (mode == PlaylistDeliveryMode.ZIP && (source.spec as? PlaylistPlan)?.deliveryMode != PlaylistDeliveryMode.ZIP)) {
            sender.answerCallback(context.id, messages.text(language, MessageKey.RETRY_UNAVAILABLE), true)
            return
        }
        val created = try {
            starter.retryPlaylist(source, userId, context.updateId, mode)
        } catch (error: PlatformDisabledException) {
            sender.answerCallback(context.id, messages.text(language, MessageKey.ERROR_PLATFORM_DISABLED, error.platform.displayName), true)
            return
        }
        sender.answerCallback(
            context.id,
            if (created == null) messages.text(language, MessageKey.RETRY_ALREADY_STARTED) else null,
        )
    }
}
