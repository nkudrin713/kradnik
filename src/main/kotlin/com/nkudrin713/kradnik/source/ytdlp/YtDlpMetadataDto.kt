package com.nkudrin713.kradnik.source.ytdlp

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import java.math.BigDecimal

@JsonIgnoreProperties(ignoreUnknown = true)
data class YtDlpMetadataDto(
    val id: String? = null,
    val url: String? = null,
    @JsonProperty("webpage_url")
    val webpageUrl: String? = null,
    val title: String?,
    val thumbnail: String?,
    val duration: BigDecimal?,
    val width: Int?,
    val height: Int?,
    val filesize: Long?,
    @JsonProperty("filesize_approx")
    val filesizeApprox: Long?,
    val track: String?,
    val artist: String?,
    val uploader: String?,
    val channel: String?,
    @JsonProperty("requested_formats")
    val requestedFormats: List<YtDlpFormatDto>?,
    val formats: List<YtDlpFormatDto>? = null,
    val thumbnails: List<YtDlpThumbnailDto>? = null,
    val entries: List<YtDlpMetadataDto>? = null,
    @JsonProperty("playlist_count")
    val playlistCount: Int? = null,
    val description: String? = null,
    val language: String? = null,
    val subtitles: Map<String, List<Any>>? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class YtDlpThumbnailDto(
    val id: String?,
    val url: String?,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class YtDlpFormatDto(
    @JsonProperty("format_id")
    val formatId: String?,
    val ext: String?,
    val height: Int?,
    val fps: BigDecimal?,
    val filesize: Long?,
    @JsonProperty("filesize_approx")
    val filesizeApprox: Long?,
    val vcodec: String?,
    val acodec: String?,
    val tbr: BigDecimal?,
    val vbr: BigDecimal?,
    val abr: BigDecimal?,
    @JsonProperty("language_preference")
    val languagePreference: Int? = null,
    val language: String? = null,
)
