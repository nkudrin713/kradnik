package com.nkudrin713.kradnik.telegram.sender

import com.nkudrin713.kradnik.download.SinglePlan
import com.nkudrin713.kradnik.localization.MessageKey
import com.nkudrin713.kradnik.localization.Messages
import com.nkudrin713.kradnik.queue.DownloadJob
import com.nkudrin713.kradnik.telegram.MessageAddress
import com.nkudrin713.kradnik.telegram.view.otherFormatButton
import com.pengrad.telegrambot.model.request.InlineKeyboardMarkup

/** Destination and legacy caption data. New posts carry text in their artifact or cached result. */
sealed interface DeliveryContext {
    data class Chat(
        val chatId: Long,
        val replyToMessageId: Int? = null,
        val postText: String? = null,
        val keyboard: InlineKeyboardMarkup? = null,
        val albumNotice: String? = null,
    ) : DeliveryContext
    data class Inline(val inlineMessageId: String) : DeliveryContext

    companion object {
        fun fromJob(job: DownloadJob, messages: Messages? = null): DeliveryContext {
            val address = job.statusAddress
            if (address is MessageAddress.Inline) return Inline(address.inlineMessageId)
            val keyboard = if (job.recipient.automatic) {
                InlineKeyboardMarkup(otherFormatButton(requireNotNull(messages), job.recipient.language, job.id))
            } else {
                null
            }
            val notice = keyboard?.let { messages?.text(job.recipient.language, MessageKey.SETTINGS_DONE) }
            return Chat(job.recipient.chatId, job.recipient.requestMessageId, (job.spec as? SinglePlan)?.postText, keyboard, notice)
        }
    }
}
