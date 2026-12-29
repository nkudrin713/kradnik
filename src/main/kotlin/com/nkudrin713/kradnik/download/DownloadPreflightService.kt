package com.nkudrin713.kradnik.download

import com.nkudrin713.kradnik.source.MediaFormat
import com.nkudrin713.kradnik.source.MediaMetadata
import org.springframework.stereotype.Service

/** Checks the selected format before transfer. Unknown sizes are checked after download. */
@Service
class DownloadPreflightService(
    private val audioUploadPlanner: AudioUploadPlanner,
    private val uploadLimits: TelegramUploadLimits,
) {
    fun requireAllowed(spec: SinglePlan, metadata: MediaMetadata): SinglePlan {
        if (spec.outputType == OutputType.COVER || spec.outputType == OutputType.IMAGES) return spec

        if (spec.outputType == OutputType.AUDIO) {
            when (val plan = audioUploadPlanner.plan(metadata)) {
                is AudioUploadPlan.Allowed -> return spec.withAudioQuality(plan.audioQuality)
                is AudioUploadPlan.Rejected -> throw DownloadRejectedException(plan.reason)
                AudioUploadPlan.Unavailable -> Unit
            }
        }

        val selectedSize = selectedSize(metadata) ?: return spec
        if (uploadLimits.allows(selectedSize)) return spec
        if (!uploadLimits.localMode && spec.outputType == OutputType.VIDEO && metadata.isVertical()) return spec

        throw DownloadRejectedException(
            "Selected ${spec.outputType.dbValue} is too large for Telegram: " +
                "sizeMb=${formatMegabytes(selectedSize)}, limitMb=${formatMegabytes(uploadLimits.maxUploadBytes)}",
        )
    }

    fun validateFile(file: DownloadedFile) {
        if (!uploadLimits.allows(file.sizeBytes)) throw DownloadRejectedException("File exceeds Telegram upload limit")
    }

    fun validatePhoto(file: DownloadedFile) {
        if (file.sizeBytes > TelegramUploadLimits.MAX_PHOTO_BYTES) throw DownloadRejectedException("Photo exceeds Telegram upload limit")
    }

    /** Preserve the existing aggregate post budget independently of album splitting. */
    fun validatePostSize(totalBytes: Long) {
        if (!uploadLimits.allows(totalBytes)) throw DownloadRejectedException("Post exceeds total media size limit")
    }

    private fun selectedSize(metadata: MediaMetadata): Long? {
        return metadata.filesize
            ?: metadata.requestedFormats?.totalSize()
            ?: metadata.filesizeApprox
    }

    private fun List<MediaFormat>.totalSize(): Long? {
        if (isEmpty()) {
            return null
        }

        var total = 0L
        for (format in this) {
            val size = format.filesize ?: format.filesizeApprox ?: return null
            total += size
        }

        return total
    }

    private fun MediaMetadata.isVertical(): Boolean {
        val width = width ?: return false
        val height = height ?: return false
        return height > width
    }
}
