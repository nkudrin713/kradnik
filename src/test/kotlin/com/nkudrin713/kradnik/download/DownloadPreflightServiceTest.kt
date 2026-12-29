package com.nkudrin713.kradnik.download

import com.nkudrin713.kradnik.source.DownloadPlatform
import com.nkudrin713.kradnik.source.ExtractorSettings
import com.nkudrin713.kradnik.source.MediaFormat
import com.nkudrin713.kradnik.source.MediaMetadata
import com.nkudrin713.kradnik.source.SourceRef
import com.nkudrin713.kradnik.source.SourceRequest
import java.math.BigDecimal
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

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
        val actual = service.requireAllowed(videoRequest(), metadata(filesize = null, filesizeApprox = null))

        assertEquals(videoRequest(), actual)
    }

    @Test
    fun rejectsLargeAudioWhenDurationIsUnknown() {
        assertFailsWith<DownloadRejectedException> {
            service.requireAllowed(
                audioRequest(),
                metadata(
                    durationSeconds = null,
                    filesize = TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES + 1,
                ),
            )
        }
    }

    @Test
    fun allowsLargeSourceAudioWithAdaptiveQuality() {
        val actual = service.requireAllowed(
            audioRequest(extraArgs = listOf("-x", "--audio-format", "mp3")),
            metadata(
                durationSeconds = 8604,
                filesize = TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES + 1,
            ),
        )

        assertEquals(
            "40K",
            actual.source.audioQuality,
        )
    }

    @Test
    fun rejectsLargeSourceAudioWhenAdaptiveQualityCannotFitLimit() {
        assertFailsWith<DownloadRejectedException> {
            service.requireAllowed(
                audioRequest(extraArgs = listOf("-x", "--audio-format", "mp3")),
                metadata(
                    durationSeconds = 4 * 60 * 60,
                    filesize = TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES + 1,
                ),
            )
        }
    }

    @Test
    fun allowsSizeEqualToLimit() {
        val actual = service.requireAllowed(audioRequest(), metadata(filesize = TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES))

        assertEquals(audioRequest().withAudioQuality("128K"), actual)
    }

    @Test
    fun localModeAllowsTwoBillionBytesAndRejectsMore() {
        val localLimits = TelegramUploadLimits(TelegramUploadLimits.LOCAL_MAX_UPLOAD_BYTES)
        val localService = DownloadPreflightService(
            audioUploadPlanner = AudioUploadPlanner(localLimits),
            uploadLimits = localLimits,
        )

        val allowed = localService.requireAllowed(
            audioRequest(),
            metadata(durationSeconds = null, filesize = TelegramUploadLimits.LOCAL_MAX_UPLOAD_BYTES),
        )
        assertEquals(audioRequest(), allowed)

        assertFailsWith<DownloadRejectedException> {
            localService.requireAllowed(
                audioRequest(),
                metadata(durationSeconds = null, filesize = TelegramUploadLimits.LOCAL_MAX_UPLOAD_BYTES + 1),
            )
        }
    }

    @Test
    fun usesApproximateSizeWhenExactSizeIsMissing() {
        assertFailsWith<DownloadRejectedException> {
            service.requireAllowed(
                audioRequest(),
                metadata(
                    durationSeconds = null,
                    filesize = null,
                    filesizeApprox = TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES + 1,
                ),
            )
        }
    }

    @Test
    fun rejectsLargeNonVerticalVideo() {
        assertFailsWith<DownloadRejectedException> {
            service.requireAllowed(
                videoRequest(),
                metadata(
                    filesize = TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES + 1,
                    width = 1920,
                    height = 1080,
                ),
            )
        }
    }

    @Test
    fun allowsLargeVerticalVideoForCompressionPath() {
        val actual = service.requireAllowed(
            videoRequest(),
            metadata(
                filesize = TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES + 1,
                width = 1080,
                height = 1920,
            ),
        )

        assertEquals(videoRequest(), actual)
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

        assertFailsWith<DownloadRejectedException> {
            localService.requireAllowed(
                videoRequest(),
                metadata(
                    filesize = TelegramUploadLimits.LOCAL_MAX_UPLOAD_BYTES + 1,
                    width = 1080,
                    height = 1920,
                ),
            )
        }
    }

    @Test
    fun sumsRequestedFormatsWhenTopLevelSizeIsMissing() {
        assertFailsWith<DownloadRejectedException> {
            service.requireAllowed(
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
        }
    }

    @Test
    fun prefersRequestedFormatSumToTopLevelApproximation() {
        assertFailsWith<DownloadRejectedException> {
            service.requireAllowed(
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
        }
    }

    @Test
    fun allowsEmptyRequestedFormats() {
        val actual = service.requireAllowed(
            videoRequest(),
            metadata(
                filesize = null,
                filesizeApprox = null,
                requestedFormats = emptyList(),
            ),
        )

        assertEquals(videoRequest(), actual)
    }

    @Test
    fun allowsRequestedFormatsWithUnknownSize() {
        val actual = service.requireAllowed(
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

        assertEquals(videoRequest(), actual)
    }

    @Test
    fun sumsApproximateRequestedFormatSizes() {
        assertFailsWith<DownloadRejectedException> {
            service.requireAllowed(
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
        }
    }

    @Test
    fun rejectsLargeVideoWhenWidthIsMissing() {
        assertFailsWith<DownloadRejectedException> {
            service.requireAllowed(
                videoRequest(),
                metadata(
                    filesize = TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES + 1,
                    width = null,
                    height = 1920,
                ),
            )
        }
    }

    @Test
    fun rejectsLargeVideoWhenHeightIsMissing() {
        assertFailsWith<DownloadRejectedException> {
            service.requireAllowed(
                videoRequest(),
                metadata(
                    filesize = TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES + 1,
                    width = 1080,
                    height = null,
                ),
            )
        }
    }

    @Test
    fun rejectedReasonContainsFormattedSize() {
        val error = assertFailsWith<DownloadRejectedException> {
            service.requireAllowed(
                audioRequest(),
                metadata(
                    durationSeconds = null,
                    filesize = TelegramUploadLimits.CLOUD_MAX_UPLOAD_BYTES + 1,
                ),
            )
        }

        assertEquals(
            "Selected audio is too large for Telegram: sizeMb=45.00, limitMb=45.00",
            error.message,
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
