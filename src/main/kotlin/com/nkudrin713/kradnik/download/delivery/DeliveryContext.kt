package com.nkudrin713.kradnik.download.delivery

import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.SinglePlan

/** Destination and legacy caption data. New posts carry text in their artifact or cached result. */
data class DeliveryContext(
    val chatId: Long,
    val replyToMessageId: Int? = null,
    val inlineMessageId: String? = null,
    val postText: String? = null,
) {
    companion object {
        fun fromJob(job: DownloadJob): DeliveryContext = DeliveryContext(
            chatId = job.recipient.chatId,
            replyToMessageId = job.recipient.requestMessageId,
            inlineMessageId = (job.statusAddress as? MessageAddress.Inline)?.inlineMessageId,
            postText = (job.spec as? SinglePlan)?.postText,
        )
    }
}
