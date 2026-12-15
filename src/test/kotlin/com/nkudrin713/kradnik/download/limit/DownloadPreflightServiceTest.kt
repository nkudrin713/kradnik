package com.nkudrin713.kradnik.download.limit

import com.nkudrin713.kradnik.download.domain.DownloadRejectedException
import com.nkudrin713.kradnik.download.domain.DownloadedFile
import com.nkudrin713.kradnik.download.domain.MediaFormat
import com.nkudrin713.kradnik.download.domain.MediaMetadata
import com.nkudrin713.kradnik.download.domain.OutputType
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import com.nkudrin713.kradnik.download.source.ExtractorSettings
import com.nkudrin713.kradnik.download.source.SourceRef
import com.nkudrin713.kradnik.download.source.SourceRequest
import java.math.BigDecimal
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class DownloadPreflightServiceTest {
    private val uploadLimits = TelegramUploadLimits(TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES)
    private val service = DownloadPreflightService(
        audioUploadPlanner = AudioUploadPlanner(uploadLimits),
        uploadLimits = uploadLimits,
    )

    @Test
    fun photoAndCoverLimitsAreIndependent() {
        val photo = DownloadedFile(Path.of("photo.jpg"), 10_000_000)
        service.validatePhoto(photo)
        assertFailsWith<DownloadRejectedException> { service.validatePhoto(photo.copy(sizeBytes = 10_000_001)) }
        assertEquals(20_000_000L, uploadLimits.maxCoverBytes)
        assertEquals(500L, TelegramUploadLimits(500).maxCoverBytes)
    }

    @Test
    fun allowsUnknownSize() {
        val actual = service.check(videoRequest(), metadata(filesize = null, filesizeApprox = null))

        assertIs<DownloadPreflightDecision.Allowed>(actual)
    }

    @Test
    fun rejectsLargeAudioWhenDurationIsUnknown() {
        val actual = service.check(
            audioRequest(),
            metadata(
                durationSeconds = null,
                filesize = TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES + 1,
            ),
        )

        assertIs<DownloadPreflightDecision.Rejected>(actual)
    }

    @Test
    fun allowsLargeSourceAudioWithAdaptiveQuality() {
        val actual = service.check(
            audioRequest(extraArgs = listOf("-x", "--audio-format", "mp3")),
            metadata(
                durationSeconds = 8604,
                filesize = TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES + 1,
            ),
        )

        assertEquals(
            "40K",
            assertIs<DownloadPreflightDecision.Allowed>(actual).spec.source.audioQuality,
        )
    }

    @Test
    fun rejectsLargeSourceAudioWhenAdaptiveQualityCannotFitLimit() {
        val actual = service.check(
            audioRequest(extraArgs = listOf("-x", "--audio-format", "mp3")),
            metadata(
                durationSeconds = 4 * 60 * 60,
                filesize = TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES + 1,
            ),
        )

        assertIs<DownloadPreflightDecision.Rejected>(actual)
    }

    @Test
    fun allowsSizeEqualToLimit() {
        val actual = service.check(audioRequest(), metadata(filesize = TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES))

        assertIs<DownloadPreflightDecision.Allowed>(actual)
    }

    @Test
    fun localModeAllowsTwoBillionBytesAndRejectsMore() {
        val localLimits = TelegramUploadLimits(TelegramUploadLimits.LOCAL_MAX_UPLOAD_BYTES)
        val localService = DownloadPreflightService(
            audioUploadPlanner = AudioUploadPlanner(localLimits),
            uploadLimits = localLimits,
        )

        val allowed = localService.check(
            audioRequest(),
            metadata(durationSeconds = null, filesize = TelegramUploadLimits.LOCAL_MAX_UPLOAD_BYTES),
        )
        val rejected = localService.check(
            audioRequest(),
            metadata(durationSeconds = null, filesize = TelegramUploadLimits.LOCAL_MAX_UPLOAD_BYTES + 1),
        )

        assertIs<DownloadPreflightDecision.Allowed>(allowed)
        assertIs<DownloadPreflightDecision.Rejected>(rejected)
    }

    @Test
    fun usesApproximateSizeWhenExactSizeIsMissing() {
        val actual = service.check(
            audioRequest(),
            metadata(
                durationSeconds = null,
                filesize = null,
                filesizeApprox = TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES + 1,
            ),
        )

        assertIs<DownloadPreflightDecision.Rejected>(actual)
    }

    @Test
    fun rejectsLargeNonVerticalVideo() {
        val actual = service.check(
            videoRequest(),
            metadata(
                filesize = TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES + 1,
                width = 1920,
                height = 1080,
            ),
        )

        assertIs<DownloadPreflightDecision.Rejected>(actual)
    }

    @Test
    fun allowsLargeVerticalVideoForCompressionPath() {
        val actual = service.check(
            videoRequest(),
            metadata(
                filesize = TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES + 1,
                width = 1080,
                height = 1920,
            ),
        )

        assertIs<DownloadPreflightDecision.Allowed>(actual)
    }

    @Test
    fun localModeRejectsLargeVerticalVideo() {
        val localLimits = TelegramUploadLimits(
            maxUploadBytes = TelegramUploadLimits.LOCAL_MAX_UPLOAD_BYTES,
            localMode = true,
        )
        val localService = DownloadPreflightService(
            audioUploadPlanner = AudioUploadPlanner(localLimits),
            uploadLimits = localLimits,
        )

        val actual = localService.check(
            videoRequest(),
            metadata(
                filesize = TelegramUploadLimits.LOCAL_MAX_UPLOAD_BYTES + 1,
                width = 1080,
                height = 1920,
            ),
        )

        assertIs<DownloadPreflightDecision.Rejected>(actual)
    }

    @Test
    fun sumsRequestedFormatsWhenTopLevelSizeIsMissing() {
        val actual = service.check(
            videoRequest(),
            metadata(
                requestedFormats = listOf(
                    format(
                        formatId = "video",
                        ext = "mp4",
                        height = 1080,
                        filesize = TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES,
                        filesizeApprox = null,
                    ),
                    format(
                        formatId = "audio",
                        ext = "m4a",
                        height = null,
                        filesize = 1,
                        filesizeApprox = null,
                    ),
                ),
            ),
        )

        assertIs<DownloadPreflightDecision.Rejected>(actual)
    }

    @Test
    fun prefersRequestedFormatSumToTopLevelApproximation() {
        val actual = service.check(
            videoRequest(),
            metadata(
                filesizeApprox = TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES,
                requestedFormats = listOf(
                    format(
                        formatId = "video",
                        ext = "mp4",
                        height = 1080,
                        filesize = TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES,
                        filesizeApprox = null,
                    ),
                    format(
                        formatId = "audio",
                        ext = "m4a",
                        height = null,
                        filesize = 1,
                        filesizeApprox = null,
                    ),
                ),
            ),
        )

        assertIs<DownloadPreflightDecision.Rejected>(actual)
    }

    @Test
    fun allowsEmptyRequestedFormats() {
        val actual = service.check(
            videoRequest(),
            metadata(
                filesize = null,
                filesizeApprox = null,
                requestedFormats = emptyList(),
            ),
        )

        assertIs<DownloadPreflightDecision.Allowed>(actual)
    }

    @Test
    fun allowsRequestedFormatsWithUnknownSize() {
        val actual = service.check(
            videoRequest(),
            metadata(
                filesize = null,
                filesizeApprox = null,
                requestedFormats = listOf(
                    format(
                        formatId = "video",
                        ext = "mp4",
                        height = 1080,
                        filesize = null,
                        filesizeApprox = null,
                    ),
                ),
            ),
        )

        assertIs<DownloadPreflightDecision.Allowed>(actual)
    }

    @Test
    fun sumsApproximateRequestedFormatSizes() {
        val actual = service.check(
            videoRequest(),
            metadata(
                filesize = null,
                filesizeApprox = null,
                requestedFormats = listOf(
                    format(
                        formatId = "video",
                        ext = "mp4",
                        height = 1080,
                        filesize = null,
                        filesizeApprox = TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES,
                    ),
                    format(
                        formatId = "audio",
                        ext = "m4a",
                        height = null,
                        filesize = null,
                        filesizeApprox = 1,
                    ),
                ),
            ),
        )

        assertIs<DownloadPreflightDecision.Rejected>(actual)
    }

    @Test
    fun rejectsLargeVideoWhenWidthIsMissing() {
        val actual = service.check(
            videoRequest(),
            metadata(
                filesize = TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES + 1,
                width = null,
                height = 1920,
            ),
        )

        assertIs<DownloadPreflightDecision.Rejected>(actual)
    }

    @Test
    fun rejectsLargeVideoWhenHeightIsMissing() {
        val actual = service.check(
            videoRequest(),
            metadata(
                filesize = TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES + 1,
                width = 1080,
                height = null,
            ),
        )

        assertIs<DownloadPreflightDecision.Rejected>(actual)
    }

    @Test
    fun rejectedReasonContainsFormattedSize() {
        val actual = service.check(
            audioRequest(),
            metadata(
                durationSeconds = null,
                filesize = TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES + 1,
            ),
        )

        assertEquals(
            "Selected audio is too large for Telegram: sizeMb=45.00, limitMb=45.00",
            assertIs<DownloadPreflightDecision.Rejected>(actual).reason,
        )
    }

    private fun metadata(
        filesize: Long? = null,
        filesizeApprox: Long? = null,
        width: Int? = 1920,
        height: Int? = 1080,
        durationSeconds: Long? = 120,
        requestedFormats: List<MediaFormat>? = null,
    ): MediaMetadata {
        return MediaMetadata(
            title = "title",
            thumbnail = null,
            duration = durationSeconds?.let { BigDecimal.valueOf(it) },
            width = width,
            height = height,
            filesize = filesize,
            filesizeApprox = filesizeApprox,
            track = null,
            artist = null,
            uploader = null,
            channel = null,
            requestedFormats = requestedFormats,
        )
    }

    private fun format(
        formatId: String,
        ext: String,
        height: Int?,
        filesize: Long?,
        filesizeApprox: Long?,
    ): MediaFormat {
        return MediaFormat(
            formatId = formatId,
            ext = ext,
            height = height,
            fps = null,
            filesize = filesize,
            filesizeApprox = filesizeApprox,
            vcodec = null,
            acodec = null,
            tbr = null,
            vbr = null,
            abr = null,
        )
    }

    private fun videoRequest(): SinglePlan {
        return request(OutputType.VIDEO)
    }

    private fun audioRequest(): SinglePlan {
        return request(OutputType.AUDIO)
    }

    private fun audioRequest(extraArgs: List<String>): SinglePlan {
        return request(OutputType.AUDIO, extraArgs)
    }

    private fun request(
        outputType: OutputType,
        extraArgs: List<String> = emptyList(),
    ): SinglePlan {
        return SinglePlan(
            source = SourceRequest(
                SourceRef(DownloadPlatform.YOUTUBE, "https://example.com", "https://example.com"),
                "preset",
                ExtractorSettings("format", extraArgs),
            ),
            cacheKey = "video",
            outputType = outputType,
        )
    }
}
