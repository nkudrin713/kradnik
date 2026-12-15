package com.nkudrin713.kradnik.download.repository

import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.JobRecipient
import com.nkudrin713.kradnik.download.domain.PlaylistAudioEntry
import com.nkudrin713.kradnik.download.domain.PlaylistAudioResult
import com.nkudrin713.kradnik.download.domain.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.domain.PlaylistItemFailure
import com.nkudrin713.kradnik.download.domain.PlaylistItemState
import com.nkudrin713.kradnik.download.domain.PlaylistPlan
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.domain.testSpec
import com.nkudrin713.kradnik.download.identity.ResultKeyFactory
import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import com.nkudrin713.kradnik.download.source.ExtractorSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class DownloadRequestMapperTest {
    @Test
    fun onlyHistoricalResultsReinterpretDiagnostics() {
        val converter = PlaylistAudioResultsJsonConverter()
        val legacy = """[{"position":1,"failure":"SOURCE","error":"Private video"}]"""
        val restored = converter.convertToEntityAttribute(legacy).single()
        assertEquals(PlaylistItemFailure.PRIVATE, restored.failure)
        val classified = restored.copy(failure = PlaylistItemFailure.SOURCE)
        assertEquals(classified, converter.convertToEntityAttribute(converter.convertToDatabaseColumn(listOf(classified))).single())
    }

    @Test
    fun oldAndConfirmedTracksKeepTheirFlatJsonOnRestart() {
        val converter = PlaylistAudioResultsJsonConverter()
        val restored = converter.convertToEntityAttribute("""[{"position":3,"fileId":"old"},{"position":8,"fileId":"sent","delivered":true},{"position":9,"error":"missing"}]""")
        assertEquals(listOf(PlaylistItemState.STAGED, PlaylistItemState.DELIVERED, PlaylistItemState.FAILED), restored.map { it.state })
        val json = converter.convertToDatabaseColumn(restored)
        assertEquals(false, json.contains("state"))
        assertEquals(restored, converter.convertToEntityAttribute(json))
    }

    @Test
    fun oldPlaylistEntriesKeepTheirIdentityAndImplicitPlatform() {
        val converter = PlaylistAudioEntriesJsonConverter()
        val entries = converter.convertToEntityAttribute("""[{"position":3,"videoId":"legacy-id","url":"https://youtu.be/legacy-id","title":"Saved title","durationSeconds":60}]""")
        assertEquals("legacy-id", entries.single().sourceId)
        assertEquals(com.nkudrin713.kradnik.download.platform.DownloadPlatform.YOUTUBE, entries.single().platform)
        val json = converter.convertToDatabaseColumn(entries)
        kotlin.test.assertTrue("\"videoId\"" in json)
        kotlin.test.assertFalse("\"sourceId\"" in json)
    }

    @Test
    fun oldMenuPreservesItsSelectionAndVersionsOnlyTheNewJobKey() {
        val options = DownloadChoiceOptionsJsonConverter().convertToEntityAttribute(
            """[{
                "key":"video_original", "label":"Original", "sizeBytes":null,
                "approximateSize":false, "available":true, "unavailableReason":null,
                "spec":{
                    "originalUrl":"https://vk.com/video-1_2?context=old",
                    "normalizedUrl":"https://vk.com/video-1_2",
                    "cacheKey":"legacy-video", "outputType":"VIDEO", "platform":"VK",
                    "formatSelector":"old-video+old-audio", "extraArgs":["--merge-output-format","mp4"],
                    "presetName":"old-preset"
                }
            }]""",
        )
        val spec = options.single().spec
        val request = spec as SinglePlan
        assertEquals("old-video+old-audio", request.source.requireExtractor().formatSelector)
        assertEquals(listOf("--merge-output-format", "mp4"), request.source.requireExtractor().extraArgs)
        assertEquals("https://vk.com/video-1_2?context=old", request.source.ref.originalUrl)
        assertEquals("old-preset", request.source.presetName)
        assertEquals("legacy-video", request.cacheKey)
        assertEquals("legacy-video:telegram-video-h264-v1", ResultKeyFactory.forNewJob(spec.cacheKey, spec.outputType))
    }

    @Test
    fun queuedJobIsNotReversionedAndExecutionQualityDoesNotMutateItsSnapshot() {
        val job = DownloadJob(
            id = 1,
            recipient = JobRecipient(0, 0),
            spec = testSpec().copy(
                source = testSpec().source.copy(
                    extractor = ExtractorSettings(formatSelector = "old-format", extraArgs = listOf("--audio-quality", "40K", "--embed-metadata")),
                ),
                cacheKey = "legacy:telegram-video-h264-v1",
                postText = "Saved description",
            ),
        )
        val request = assertIs<SinglePlan>(job.spec)
        val adjusted = request.withAudioQuality("96K")
        assertEquals(job.spec.cacheKey, request.cacheKey)
        assertEquals(job.spec.cacheKey, adjusted.cacheKey)
        assertEquals("Saved description", request.postText)
        assertEquals("old-format", adjusted.source.requireExtractor().formatSelector)
        assertEquals("96K", adjusted.source.audioQuality)
        assertEquals(job.spec.source.requireExtractor().extraArgs, adjusted.source.requireExtractor().extraArgs)
        assertEquals(listOf("--audio-quality", "40K", "--embed-metadata"), job.spec.source.requireExtractor().extraArgs)
    }

    @Test
    fun playlistUsesSavedPresetAndQualityAcrossRestarts() {
        for (quality in listOf("96K", "320K")) {
            val job = DownloadJob(
                id = 1,
                recipient = JobRecipient(0, 0),
                spec = PlaylistPlan(
                    source = testSpec().source.copy(
                        presetName = "saved-preset",
                        extractor = ExtractorSettings(
                            formatSelector = "saved-format",
                            extraArgs = listOf("-x", "--audio-format", "mp3", "--audio-quality", quality),
                        ),
                    ),
                    entries = emptyList(),
                    cacheKey = testSpec().cacheKey,
                ),
            )
            val request = job.playlistPlan()
            assertEquals(job.spec.source.requireExtractor().formatSelector, request.source.extractor?.formatSelector)
            assertEquals(job.spec.source.requireExtractor().extraArgs, request.source.extractor?.extraArgs)
            assertEquals(job.spec.source.presetName, request.source.presetName)
        }
    }

    @Test
    fun playlistSnapshotRetainsFailedPositionsAndDeliveryMode() {
        val entries = listOf(PlaylistAudioEntry(3, "id", "url", "Title", 60))
        val results = listOf(PlaylistAudioResult(3, error = "Unavailable"))
        val job = DownloadJob(
            id = 1,
            recipient = JobRecipient(0, 0),
            playlistResults = results,
            spec = PlaylistPlan(
                source = testSpec().source,
                entries = entries,
                title = "Playlist",
                deliveryMode = PlaylistDeliveryMode.ZIP,
                cacheKey = testSpec().cacheKey,
            ),
        )
        val request = job.playlistPlan()
        assertEquals(entries, request.entries)
        assertEquals(results, job.playlistResults)
        assertEquals("Playlist", request.title)
        assertEquals(PlaylistDeliveryMode.ZIP, request.deliveryMode)
        assertIs<PlaylistPlan>(job.spec)
        assertFailsWith<IllegalArgumentException> { DownloadJob(id = 1, recipient = JobRecipient(0, 0), spec = testSpec()).playlistPlan() }
    }
}
