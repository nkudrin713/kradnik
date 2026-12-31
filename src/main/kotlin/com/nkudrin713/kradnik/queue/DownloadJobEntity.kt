package com.nkudrin713.kradnik.queue

import com.nkudrin713.kradnik.download.DownloadWorkloadType
import com.nkudrin713.kradnik.download.OutputType
import com.nkudrin713.kradnik.download.PlaylistAudioEntry
import com.nkudrin713.kradnik.download.PlaylistAudioResult
import com.nkudrin713.kradnik.download.PlaylistDeliveryMode
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.localization.BotLanguageConverter
import com.nkudrin713.kradnik.source.DownloadPlatform
import com.nkudrin713.kradnik.telegram.MessageAddress
import jakarta.persistence.Column
import jakarta.persistence.ColumnResult
import jakarta.persistence.Convert
import jakarta.persistence.Entity
import jakarta.persistence.EntityResult
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.SqlResultSetMapping
import jakarta.persistence.Table
import org.hibernate.annotations.CreationTimestamp
import org.hibernate.annotations.UpdateTimestamp
import java.time.Instant

/** Persistent request and queue state. Audio metadata is local to one processing call; full-post text survives retries. */
@Entity(name = "DownloadJob")
@Table(name = "download_jobs")
@SqlResultSetMapping(
    name = "DownloadClaim",
    entities = [EntityResult(entityClass = DownloadJobEntity::class)],
    columns = [ColumnResult(name = "has_more", type = Boolean::class)],
)
class DownloadJobEntity(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null,

    @Column(name = "telegram_user_id", nullable = false)
    var telegramUserId: Long = 0,

    @Column(name = "telegram_chat_id", nullable = false)
    var telegramChatId: Long = 0,

    @Column(name = "telegram_update_id")
    var telegramUpdateId: Int? = null,

    @Column(name = "retry_of_job_id")
    var retryOfJobId: Long? = null,

    @Column(name = "telegram_request_message_id")
    var telegramRequestMessageId: Int? = null,

    @Convert(converter = BotLanguageConverter::class)
    @Column(nullable = false)
    var language: BotLanguage = BotLanguage.EN,

    @Column(nullable = false)
    var automatic: Boolean = false,

    @Column(name = "original_url", nullable = false)
    var originalUrl: String = "",

    @Column(name = "normalized_url", nullable = false)
    var normalizedUrl: String = "",

    @Column(name = "cache_key", nullable = false)
    var cacheKey: String = "",

    @Column(nullable = false)
    var subtitles: Boolean = false,

    @Convert(converter = DownloadOutputTypeConverter::class)
    @Column(name = "output_type", nullable = false)
    var outputType: OutputType = OutputType.VIDEO,

    @Convert(converter = DownloadPlatformConverter::class)
    @Column(name = "platform", nullable = false)
    var platform: DownloadPlatform = DownloadPlatform.YOUTUBE,

    @Convert(converter = DownloadJobStatusConverter::class)
    @Column(nullable = false)
    var status: DownloadJobStatus = DownloadJobStatus.QUEUED,

    @Column(name = "source_post_text", columnDefinition = "TEXT")
    var sourcePostText: String? = null,

    @Convert(converter = DownloadWorkloadTypeConverter::class)
    @Column(name = "workload_type", nullable = false)
    var workloadType: DownloadWorkloadType = DownloadWorkloadType.SINGLE,

    @Enumerated(EnumType.STRING)
    @Column(name = "playlist_delivery_mode", nullable = false)
    var playlistDeliveryMode: PlaylistDeliveryMode = PlaylistDeliveryMode.AUDIO_MESSAGES,

    @Column(name = "playlist_title", columnDefinition = "TEXT")
    var playlistTitle: String? = null,

    @Convert(converter = PlaylistAudioEntriesJsonConverter::class)
    @Column(name = "playlist_entries_json", nullable = false, columnDefinition = "TEXT")
    var playlistEntries: List<PlaylistAudioEntry> = emptyList(),

    @Convert(converter = PlaylistAudioResultsJsonConverter::class)
    @Column(name = "playlist_results_json", nullable = false, columnDefinition = "TEXT")
    var playlistResults: List<PlaylistAudioResult> = emptyList(),

    @Column(name = "download_preset", nullable = false)
    var downloadPreset: String = "",

    @Column(name = "selected_format", nullable = false)
    var selectedFormat: String = "",

    @Convert(converter = StringListJsonConverter::class)
    @Column(name = "download_extra_args", nullable = false)
    var downloadExtraArgs: List<String> = emptyList(),

    @Column(name = "telegram_file_id")
    var telegramFileId: String? = null,

    @Column(name = "telegram_status_message_id")
    var telegramStatusMessageId: Int? = null,

    @Column(name = "telegram_inline_message_id")
    var telegramInlineMessageId: String? = null,

    @Column(name = "error_message")
    var errorMessage: String? = null,

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    var createdAt: Instant? = null,

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    var updatedAt: Instant? = null,

    @Column(name = "completed_at")
    var completedAt: Instant? = null,

    @Column(name = "started_at")
    var startedAt: Instant? = null,

    @Column(name = "lease_token")
    var leaseToken: java.util.UUID? = null,

    var attempts: Int = 0,
) {
    fun toJob(): DownloadJob = DownloadJob(
        spec = SavedPlan(
            originalUrl = originalUrl,
            normalizedUrl = normalizedUrl,
            cacheKey = cacheKey,
            outputType = outputType,
            platform = platform,
            workloadType = workloadType,
            playlistDeliveryMode = playlistDeliveryMode,
            playlistTitle = playlistTitle,
            playlistEntries = playlistEntries,
            presetName = downloadPreset,
            formatSelector = selectedFormat,
            extraArgs = downloadExtraArgs,
            postText = sourcePostText,
            subtitles = subtitles,
        ).toPlan(),
        id = requireNotNull(id) { "Cannot load a job before insert" },
        recipient = JobRecipient(telegramUserId, telegramChatId, telegramRequestMessageId, language, automatic),
        statusAddress = MessageAddress.from(telegramChatId, telegramStatusMessageId, telegramInlineMessageId),
        telegramUpdateId = telegramUpdateId,
        status = status,
        leaseToken = leaseToken,
        attempt = attempts,
        playlistResults = playlistResults,
    )

    companion object {
        fun from(value: CreateDownloadJobCommand): DownloadJobEntity {
            val saved = SavedPlan.from(value.spec)
            return DownloadJobEntity(
                telegramUserId = value.recipient.userId,
                telegramChatId = value.recipient.chatId,
                telegramUpdateId = value.telegramUpdateId,
                retryOfJobId = value.retryOfJobId,
                telegramRequestMessageId = value.recipient.requestMessageId,
                language = value.recipient.language,
                automatic = value.recipient.automatic,
                originalUrl = saved.originalUrl,
                normalizedUrl = saved.normalizedUrl,
                cacheKey = saved.cacheKey,
                outputType = saved.outputType,
                platform = saved.platform,
                sourcePostText = saved.postText,
                subtitles = saved.subtitles,
                workloadType = saved.workloadType,
                playlistDeliveryMode = saved.playlistDeliveryMode,
                playlistTitle = saved.playlistTitle,
                playlistEntries = saved.playlistEntries,
                playlistResults = value.stagedTracks,
                downloadPreset = saved.presetName,
                selectedFormat = saved.formatSelector,
                downloadExtraArgs = saved.extraArgs,
                telegramStatusMessageId = (value.statusAddress as? MessageAddress.Chat)?.messageId,
                telegramInlineMessageId = (value.statusAddress as? MessageAddress.Inline)?.inlineMessageId,
            )
        }
    }
}
