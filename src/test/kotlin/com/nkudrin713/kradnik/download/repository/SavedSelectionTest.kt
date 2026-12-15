package com.nkudrin713.kradnik.download.repository

import com.nkudrin713.kradnik.download.domain.DownloadJob
import com.nkudrin713.kradnik.download.domain.JobRecipient
import com.nkudrin713.kradnik.download.domain.PlaylistDeliveryMode
import com.nkudrin713.kradnik.download.domain.PlaylistPlan
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import com.nkudrin713.kradnik.download.service.CreateDownloadJobCommand
import com.nkudrin713.kradnik.download.service.DownloadJobService
import io.mockk.every
import io.mockk.mockk
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SavedSelectionTest {
    private fun enqueue(json: String): DownloadJob {
        val option = DownloadChoiceOptionsJsonConverter().convertToEntityAttribute(json).single()
        val repository = mockk<DownloadJobRepository>()
        every { repository.save(any<DownloadJobEntity>()) } answers { firstArg<DownloadJobEntity>().apply { id = 42 } }
        val jobs = DownloadJobService(JpaJobStore(repository))
        val job = assertNotNull(jobs.createJob(CreateDownloadJobCommand(recipient = JobRecipient(11, 22), spec = option.spec)))
        when (val plan = option.spec) {
            is SinglePlan -> assertEquals(plan.copy(cacheKey = job.spec.cacheKey), job.spec)
            is PlaylistPlan -> assertEquals(plan, job.spec)
        }
        return job
    }

    @Test
    fun directPostSurvivesMenuAndJobStorageWithoutExtractorSettings() {
        val job = enqueue(
            """[{
                "key":"post","label":"Post","available":true,"approximateSize":false,
                "spec":{
                    "originalUrl":"https://vk.com/wall-1_2","normalizedUrl":"https://vk.com/wall-1_2",
                    "platform":"VK","outputType":"POST","cacheKey":"vk:wall:-1_2:post:vk_post:choice:post:vk_post",
                    "presetName":"vk_post","formatSelector":"","extraArgs":[],"postText":"Text"
                }
            }]""",
        )
        val plan = assertIs<SinglePlan>(job.spec)
        assertNull(plan.source.extractor)
        assertEquals("Text", plan.postText)
        assertEquals("vk_post", plan.source.presetName)
        val saved = SavedPlan.from(plan)
        assertEquals("", saved.formatSelector)
        assertEquals(emptyList(), saved.extraArgs)
        assertEquals(plan, saved.toPlan())
    }

    @Test
    fun savedPostKeepsItsTextAndSettingsAndIsVersionedOnce() {
        val job = enqueue(
            """[{
                "key":"post","label":"Post","available":true,"approximateSize":false,
                "spec":{
                    "originalUrl":"https://vk.com/wall-1_2?context=old","normalizedUrl":"https://vk.com/wall-1_2",
                    "platform":"VK","outputType":"POST","cacheKey":"legacy:post",
                    "presetName":"saved-post","formatSelector":"saved-format","extraArgs":["--no-playlist"],
                    "postText":"Line one\nLine two"
                }
            }]""",
        )
        val request = assertIs<SinglePlan>(job.spec)
        assertEquals("legacy:post:post:v2:telegram-video-h264-v1", request.cacheKey)
        assertEquals("Line one\nLine two", request.postText)
        assertEquals(DownloadPlatform.VK, request.source.ref.platform)
        assertEquals("saved-format", request.source.requireExtractor().formatSelector)
        assertEquals(listOf("--no-playlist"), request.source.requireExtractor().extraArgs)
    }

    @Test
    fun savedArchiveKeepsRepeatedTracksInOriginalPositionsAndUsesItsSavedEncoding() {
        val job = enqueue(
            """[{
                "key":"playlist_last_zip","label":"ZIP","available":true,"approximateSize":true,
                "spec":{
                    "originalUrl":"https://youtube.com/playlist?list=old","normalizedUrl":"https://youtube.com/playlist?list=old",
                    "platform":"YOUTUBE","outputType":"AUDIO","cacheKey":"legacy:last:zip",
                    "presetName":"saved-audio","formatSelector":"ba","extraArgs":["-x","--audio-quality","96K"],
                    "workloadType":"PLAYLIST_AUDIO","playlistDeliveryMode":"ZIP","playlistTitle":"Saved",
                    "playlistEntries":[
                        {"position":41,"videoId":"repeat","url":"https://youtu.be/repeat","title":"First"},
                        {"position":43,"videoId":"repeat","url":"https://youtu.be/repeat","title":"Again"}
                    ]
                }
            }]""",
        )
        val request = job.playlistPlan()
        assertEquals("legacy:last:zip", job.spec.cacheKey)
        assertEquals(PlaylistDeliveryMode.ZIP, request.deliveryMode)
        assertEquals("Saved", request.title)
        assertEquals(listOf(41, 43), request.entries.map { it.position })
        assertEquals(listOf("repeat", "repeat"), request.entries.map { it.sourceId })
        assertEquals(listOf("-x", "--audio-quality", "96K"), request.source.requireExtractor().extraArgs)
    }
}
