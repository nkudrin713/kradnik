package com.nkudrin713.kradnik.download.repository

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.nkudrin713.kradnik.download.diagnostics.PlaylistFailureDiagnostics
import com.nkudrin713.kradnik.download.domain.DownloadJobStatus
import com.nkudrin713.kradnik.download.domain.DownloadWorkloadType
import com.nkudrin713.kradnik.download.domain.OutputType
import com.nkudrin713.kradnik.download.domain.PlaylistAudioEntry
import com.nkudrin713.kradnik.download.domain.PlaylistAudioResult
import com.nkudrin713.kradnik.download.domain.PlaylistItemFailure
import com.nkudrin713.kradnik.download.domain.PlaylistItemState
import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import jakarta.persistence.AttributeConverter
import jakarta.persistence.Converter

@Converter
class DownloadOutputTypeConverter : AttributeConverter<OutputType, String> {
    override fun convertToDatabaseColumn(attribute: OutputType?): String? = attribute?.dbValue

    override fun convertToEntityAttribute(dbData: String?): OutputType? = dbData?.let(OutputType::fromDb)
}

@Converter
class DownloadJobStatusConverter : AttributeConverter<DownloadJobStatus, String> {
    override fun convertToDatabaseColumn(attribute: DownloadJobStatus?): String? = attribute?.dbValue

    override fun convertToEntityAttribute(dbData: String?): DownloadJobStatus? = dbData?.let(DownloadJobStatus::fromDb)
}

@Converter
class DownloadWorkloadTypeConverter : AttributeConverter<DownloadWorkloadType, String> {
    override fun convertToDatabaseColumn(attribute: DownloadWorkloadType?): String? = attribute?.dbValue

    override fun convertToEntityAttribute(dbData: String?): DownloadWorkloadType? = dbData?.let(DownloadWorkloadType::fromDb)
}

@Converter
class DownloadPlatformConverter : AttributeConverter<DownloadPlatform, String> {
    override fun convertToDatabaseColumn(attribute: DownloadPlatform?): String? = attribute?.dbValue

    override fun convertToEntityAttribute(dbData: String?): DownloadPlatform? = dbData?.let(DownloadPlatform::fromDb)
}

@Converter
class StringListJsonConverter : AttributeConverter<List<String>, String> {
    private val objectMapper = jacksonObjectMapper()

    override fun convertToDatabaseColumn(attribute: List<String>?): String = objectMapper.writeValueAsString(attribute ?: emptyList<String>())

    override fun convertToEntityAttribute(dbData: String?): List<String> = dbData?.takeIf { it.isNotBlank() }?.let { objectMapper.readValue(it) } ?: emptyList()
}

@Converter
class PlaylistAudioEntriesJsonConverter : AttributeConverter<List<PlaylistAudioEntry>, String> {
    private val objectMapper = SavedDownloadJson.mapper

    override fun convertToDatabaseColumn(attribute: List<PlaylistAudioEntry>?): String = objectMapper.writeValueAsString(attribute.orEmpty())

    override fun convertToEntityAttribute(dbData: String?): List<PlaylistAudioEntry> = dbData?.takeIf { it.isNotBlank() }?.let { objectMapper.readValue(it) } ?: emptyList()
}

@Converter
class PlaylistAudioResultsJsonConverter : AttributeConverter<List<PlaylistAudioResult>, String> {
    private val objectMapper = jacksonObjectMapper()

    override fun convertToDatabaseColumn(attribute: List<PlaylistAudioResult>?): String = objectMapper.writeValueAsString(
        attribute.orEmpty().map { SavedResult(it.position, it.fileId, it.error, it.failure, it.state == PlaylistItemState.DELIVERED, it.failure != null) },
    )

    override fun convertToEntityAttribute(dbData: String?): List<PlaylistAudioResult> {
        if (dbData.isNullOrBlank()) return emptyList()
        return objectMapper.readValue<List<SavedResult>>(dbData).map { saved ->
            val result = PlaylistAudioResult(saved.position, saved.fileId, saved.error, saved.failure)
            when {
                saved.fileId != null && saved.delivered -> result.copy(state = PlaylistItemState.DELIVERED)
                saved.classified && saved.failure != null -> result
                else -> PlaylistFailureDiagnostics.normalizeSavedResult(result)
            }
        }
    }

    private data class SavedResult(
        val position: Int,
        val fileId: String? = null,
        val error: String? = null,
        val failure: PlaylistItemFailure? = null,
        val delivered: Boolean = false,
        @get:JsonInclude(JsonInclude.Include.NON_DEFAULT) val classified: Boolean = false,
    )
}
