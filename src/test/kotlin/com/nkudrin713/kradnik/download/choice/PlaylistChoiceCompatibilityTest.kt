package com.nkudrin713.kradnik.download.choice

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.nkudrin713.kradnik.download.domain.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.domain.PlaylistPlan
import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import com.nkudrin713.kradnik.download.repository.DownloadChoiceOptionsJsonConverter
import com.nkudrin713.kradnik.download.source.ExtractorSettings
import com.nkudrin713.kradnik.download.source.SourceRef
import com.nkudrin713.kradnik.download.source.SourceRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PlaylistChoiceCompatibilityTest {
    private val converter = DownloadChoiceOptionsJsonConverter()

    @Test
    fun roundTripsArchiveSelectionIncludingTitle() {
        val restored = converter.convertToEntityAttribute(converter.convertToDatabaseColumn(listOf(option()))).single()
        assertEquals(PlaylistDeliveryMode.ZIP, (restored.spec as PlaylistPlan).deliveryMode)
        assertEquals("My playlist", (restored.spec as PlaylistPlan).title)
    }

    @Test
    fun oldSavedMenusKeepAudioDelivery() {
        val json = jacksonObjectMapper().readTree(converter.convertToDatabaseColumn(listOf(option())))
        val spec = json[0]["spec"] as com.fasterxml.jackson.databind.node.ObjectNode
        spec.remove(listOf("playlistDeliveryMode", "playlistTitle"))
        val restored = converter.convertToEntityAttribute(json.toString()).single()
        assertEquals(PlaylistDeliveryMode.AUDIO_MESSAGES, (restored.spec as PlaylistPlan).deliveryMode)
        assertNull((restored.spec as PlaylistPlan).title)
    }

    @Test
    fun writesFlatLegacyFieldsWithoutRuntimeOrNestedSourceData() {
        val option = option()
        val spec = jacksonObjectMapper().readTree(converter.convertToDatabaseColumn(listOf(option)))[0]["spec"]
        assertEquals(
            setOf(
                "originalUrl", "normalizedUrl", "cacheKey", "outputType", "platform", "formatSelector", "extraArgs",
                "presetName", "postText", "workloadType", "playlistDeliveryMode", "playlistTitle", "playlistEntries",
            ),
            spec.fieldNames().asSequence().toSet(),
        )
        assertEquals("PLAYLIST_AUDIO", spec["workloadType"].asText())
        assertEquals("AUDIO", spec["outputType"].asText())
        assertEquals("bestaudio", spec["formatSelector"].asText())
    }

    private fun option() = DownloadChoiceOptionSnapshot(
        key = "playlist_all_zip",
        label = "ZIP",
        sizeBytes = null,
        approximateSize = true,
        available = true,
        unavailableReason = null,
        spec = PlaylistPlan(
            source = SourceRequest(
                SourceRef(DownloadPlatform.YOUTUBE, "https://youtube.com/playlist?list=PL1", "https://youtube.com/playlist?list=PL1"),
                "playlist",
                ExtractorSettings("bestaudio"),
            ),
            cacheKey = "playlist:zip",
            deliveryMode = PlaylistDeliveryMode.ZIP,
            title = "My playlist",
            entries = emptyList(),
        ),
    )
}
