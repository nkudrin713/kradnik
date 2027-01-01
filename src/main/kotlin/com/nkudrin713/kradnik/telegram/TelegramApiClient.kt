package com.nkudrin713.kradnik.telegram

import com.pengrad.telegrambot.Callback
import com.pengrad.telegrambot.TelegramBot
import com.pengrad.telegrambot.request.BaseRequest
import com.pengrad.telegrambot.response.BaseResponse
import kotlinx.coroutines.suspendCancellableCoroutine
import org.springframework.stereotype.Component
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Executes Telegram SDK requests and checks API responses.
 * Unsuccessful responses become [TelegramSendException]. Media requests are cancelled with their worker.
 */
@Component
class TelegramApiClient(
    private val bot: TelegramBot,
    private val jobs: com.nkudrin713.kradnik.queue.JobStore? = null,
    private val throttle: TelegramThrottle? = null,
) {
    fun <T, R> execute(
        request: BaseRequest<T, R>,
        errorContext: String? = null,
    ): R where T : BaseRequest<T, R>, R : BaseResponse {
        throttle?.await()
        val response = bot.execute(request)
        if (throttle != null && !response.isOk && response.errorCode() == 429) {
            throttle.pause(response.parameters()?.retryAfter() ?: 1)
            throttle.await()
            return checked(bot.execute(request), errorContext)
        }
        return checked(response, errorContext)
    }

    private fun <R : BaseResponse> checked(response: R, errorContext: String?): R {
        if (!response.isOk) {
            if (response.errorCode() == 429) throttle?.pause(response.parameters()?.retryAfter() ?: 1)
            val description = listOfNotNull(response.description(), errorContext)
                .joinToString(separator = " ")
            throw TelegramSendException(
                errorCode = response.errorCode(),
                description = description,
            )
        }

        return response
    }

    suspend fun <T, R> executeIo(
        request: T,
        errorContext: String? = null,
        beforeAttempt: (() -> Unit)? = null,
    ): R where T : BaseRequest<T, R>, R : BaseResponse {
        val context = kotlin.coroutines.coroutineContext
        val claim = context[com.nkudrin713.kradnik.queue.JobClaim]?.takeIf { context[StorageRequest.Key] == null }
        throttle?.awaitAsync()
        claim?.let {
            if (!requireNotNull(jobs).delivery(claim, true)) throw kotlinx.coroutines.CancellationException("Lost ownership")
        }
        beforeAttempt?.invoke()
        val response = requestOnce(request, claim != null)
        if (throttle != null && !response.isOk && response.errorCode() == 429) {
            throttle.pause(response.parameters()?.retryAfter() ?: 1)
            throttle.awaitAsync()
            if (claim != null && !requireNotNull(jobs).delivery(claim, true)) throw kotlinx.coroutines.CancellationException("Lost ownership")
            beforeAttempt?.invoke()
            return checked(requestOnce(request, claim != null), errorContext)
        }
        return checked(response, errorContext)
    }

    private suspend fun <T, R> requestOnce(request: T, delivery: Boolean): R where T : BaseRequest<T, R>, R : BaseResponse {
        return suspendCancellableCoroutine { continuation ->
            val call = bot.execute(
                request,
                object : Callback<T, R> {
                    override fun onResponse(request: T, response: R) {
                        if (delivery && !response.isOk && (response.errorCode() == 408 || response.errorCode() in 500..599)) {
                            continuation.resumeWithException(UnconfirmedDelivery(IOException("Telegram HTTP ${response.errorCode()}")))
                        } else {
                            continuation.resume(response)
                        }
                    }

                    override fun onFailure(request: T, error: IOException) {
                        continuation.resumeWithException(if (delivery) UnconfirmedDelivery(error) else error)
                    }
                },
            )
            continuation.invokeOnCancellation { call.cancel() }
        }
    }
}

/**
 * Carries a failed [TelegramApiClient] response classified for stale cached-file recovery, unchanged messages,
 * or terminal handling. [DownloadJobProcessor][com.nkudrin713.kradnik.queue.worker.DownloadJobProcessor] uses
 * the classification without parsing Telegram error text again.
 */
class TelegramSendException(
    errorCode: Int?,
    description: String?,
    val kind: TelegramSendFailureKind = TelegramSendFailureKind.from(errorCode, description),
) : RuntimeException("Telegram send failed: code=$errorCode, description=$description") {
    constructor(description: String?) : this(null, description)

    fun isInvalidCachedFile(): Boolean = kind == TelegramSendFailureKind.INVALID_CACHED_FILE
}

enum class TelegramSendFailureKind {
    INVALID_CACHED_FILE,
    PARTIAL_DELIVERY,
    MESSAGE_NOT_MODIFIED,
    EXPIRED_CALLBACK,
    OTHER,
    ;

    companion object {
        fun from(errorCode: Int?, description: String?): TelegramSendFailureKind {
            val normalized = description?.lowercase().orEmpty()
            return when {
                errorCode == 400 && "query is too old" in normalized -> EXPIRED_CALLBACK
                errorCode == 400 && normalized.contains("message is not modified") -> MESSAGE_NOT_MODIFIED
                errorCode == 400 && isInvalidFileId(normalized) -> INVALID_CACHED_FILE
                else -> OTHER
            }
        }

        private fun isInvalidFileId(description: String): Boolean {
            return description.contains("wrong file identifier") ||
                (description.contains("file_id") && description.contains("invalid"))
        }
    }
}

/** A stale ID can trigger a fresh download only before any previous part was accepted. */
internal inline fun <T> sendPart(alreadySent: Boolean, send: () -> T): T = try {
    send()
} catch (error: TelegramSendException) {
    if (!alreadySent) throw error
    throw TelegramSendException(null, "An earlier part was already sent", TelegramSendFailureKind.PARTIAL_DELIVERY).apply { initCause(error) }
}

internal class UnconfirmedDelivery(cause: IOException) : IOException("Delivery unconfirmed", cause)

internal object StorageRequest : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    object Key : kotlin.coroutines.CoroutineContext.Key<StorageRequest>
}
