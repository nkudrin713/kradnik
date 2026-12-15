package com.nkudrin713.kradnik.download.delivery

import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.SinglePlan

/** Destination and legacy caption data. New posts carry text in their artifact or cached result. */
sealed interface DeliveryContext {
    data class Chat(val chatId: Long, val replyToMessageId: Int? = null, val postText: String? = null) : DeliveryContext
    data class Inline(val inlineMessageId: String) : DeliveryContext

    companion object {
        fun fromJob(job: DownloadJob): DeliveryContext {
            val address = job.statusAddress
            if (address is MessageAddress.Inline) return Inline(address.inlineMessageId)
            return Chat(job.recipient.chatId, job.recipient.requestMessageId, (job.spec as? SinglePlan)?.postText)
        }
    }
}
