package com.nkudrin713.kradnik.download.instagram

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.nkudrin713.kradnik.download.domain.PostMediaKind
import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import com.nkudrin713.kradnik.download.source.ExtractorSettings
import com.nkudrin713.kradnik.download.source.SourceRef
import com.nkudrin713.kradnik.download.source.SourceRequest
import com.nkudrin713.kradnik.ytdlp.YtDlpMetadataDto
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class InstagramCarouselTest {
    private val http: InstagramHttpClient = mockk(relaxed = true)
    private val downloader = InstagramEmbedDownloader(http)
    private val request = SourceRequest(
        SourceRef(DownloadPlatform.INSTAGRAM, "https://www.instagram.com/p/TEST/", "https://www.instagram.com/p/TEST/"),
        "instagram",
        ExtractorSettings("best"),
    )
    private val mapper = jacksonObjectMapper()

    @Test
    fun shareUsesDirectPostForMetadataAndCache() = runTest {
        val adapter = InstagramSourceAdapter(downloader, mockk())
        val direct = adapter.resolve("https://www.instagram.com/p/TEST/")
        coEvery { http.shareRedirect(URI("https://www.instagram.com/share/token")) } returns "/share/reel/token_2/"
        coEvery { http.shareRedirect(URI("https://www.instagram.com/share/reel/token_2/")) } returns "/p/TEST/?tracking=1"
        coEvery { http.getText(URI("https://www.instagram.com/p/TEST/embed/captioned/")) } returns embed(listOf(photo(), video()))
        val initial = adapter.resolve("https://instagram.com/share/token?tracking=2")
        val prepared = adapter.inspect(initial.primary.source)
        assertEquals(listOf(PostMediaKind.PHOTO, PostMediaKind.VIDEO), prepared.content.items.map { it.kind })
        val canonical = adapter.resolve(assertNotNull(prepared.canonicalUrl))
        assertEquals(direct.primary, canonical.primary)
        assertEquals(direct.audio, canonical.audio)
        adapter.prepare(canonical.primary)
        coVerify(exactly = 2) { http.shareRedirect(any()) }
    }

    @Test
    fun stopsAtLoginInvalidRedirectOrCycle() = runTest {
        val url = URI("https://www.instagram.com/share/token")
        for (location in listOf(null, "/accounts/login/", "https://example.org/reel/id/", "http://instagram.com/p/id/", "/share/token", "%")) {
            coEvery { http.shareRedirect(url) } returns location
            assertFailsWith<InstagramContentUnavailableException> { downloader.resolveShare(url) }
        }
        coVerify(exactly = 6) { http.shareRedirect(any()) }
    }

    @Test
    fun limitsShareRedirects() = runTest {
        coEvery { http.shareRedirect(any()) } returnsMany listOf("/share/b", "/share/c", "/share/d", "/reel/end/")
        assertFailsWith<InstagramContentUnavailableException> { downloader.resolveShare(URI("https://www.instagram.com/share/a")) }
        coVerify(exactly = 3) { http.shareRedirect(any()) }
    }

    @Test
    fun preservesMixedOrderRepeatedPhotosAndPostCaption() = runTest {
        coEvery { http.getText(any()) } returns embed(listOf(photo(), video(), photo(), video(null)))
        val post = downloader.prepare(request)
        assertEquals(listOf(PostMediaKind.PHOTO, PostMediaKind.VIDEO, PostMediaKind.PHOTO, PostMediaKind.VIDEO), post.items.map { it.kind })
        assertEquals(post.items[0].uri, post.items[2].uri)
        assertEquals(null, post.items[3].uri)
        assertEquals("Caption <&>\n😀", post.metadata.description)
        assertEquals(null, post.mediaUri)
    }

    @Test
    fun mediaUrlsFollowTheOrderedItemsWhenPreparedContentIsCopied() = runTest {
        coEvery { http.getText(any()) } returns embed(listOf(photo(), video(), photo()))
        val prepared = downloader.prepare(request)
        assertEquals(listOf(prepared.items[0].uri, prepared.items[2].uri), prepared.imageUris)

        val videoOnly = prepared.copy(items = listOf(prepared.items[1]))
        assertEquals(prepared.items[1].uri, videoOnly.mediaUri)
        assertEquals(emptyList(), videoOnly.imageUris)

        val fallbackVideo = videoOnly.copy(items = listOf(InstagramMedia(PostMediaKind.VIDEO, null)))
        assertEquals(null, fallbackVideo.mediaUri)
    }

    @Test
    fun supportsTwentyItemsAndRejectsLargerOrEmptyCarousels() = runTest {
        coEvery { http.getText(any()) } returns embed(List(20) { photo() })
        assertEquals(20, downloader.prepare(request).items.size)
        for (size in listOf(0, 21)) {
            coEvery { http.getText(any()) } returns embed(List(size) { photo() })
            assertFailsWith<InstagramEmbedException> { downloader.prepare(request) }
        }
    }

    @Test
    fun doesNotReplaceMissingOrUntrustedCarouselMediaWithTheCover() = runTest {
        for (invalid in listOf(mapOf("is_video" to false), photo("https://example.com/photo.jpg"))) {
            coEvery { http.getText(any()) } returns embed(listOf(video(), invalid))
            assertFailsWith<InstagramEmbedException> { downloader.prepare(request) }
        }
    }

    @Test
    fun metadataFallbackPreservesMixedItemsAndIgnoresAudioOnlyFormatsForPhotos() {
        val metadata = mapper.readValue(
            """{"description":"Post text","entries":[
                {"thumbnails":[{"url":"https://scontent.cdninstagram.com/photo.jpg"}]},
                {"formats":[{"vcodec":"h264","acodec":"aac"}]},
                {"formats":[{"vcodec":"none","acodec":"aac"}],"thumbnails":[{"url":"https://scontent.cdninstagram.com/photo.jpg"}]}
            ]}""",
            YtDlpMetadataDto::class.java,
        )
        val prepared = assertNotNull(downloader.prepareFromMetadata(request, metadata))
        assertEquals(listOf(PostMediaKind.PHOTO, PostMediaKind.VIDEO, PostMediaKind.PHOTO), prepared.items.map { it.kind })
        assertEquals(null, prepared.items[1].uri)
        assertEquals("Post text", prepared.metadata.description)
    }

    private fun photo(url: String = "https://scontent.cdninstagram.com/photo.jpg") = mapOf("is_video" to false, "display_url" to url)
    private fun video(url: String? = "https://scontent.cdninstagram.com/video.mp4") = mapOf("is_video" to true, "video_url" to url)
    private fun embed(items: List<Map<String, Any?>>): String {
        val context = listOf(
            mapOf(
                "gql_data" to mapOf(
                    "shortcode_media" to mapOf(
                        "is_video" to false,
                        "display_url" to "https://scontent.cdninstagram.com/cover.jpg",
                        "edge_media_to_caption" to mapOf("edges" to listOf(mapOf("node" to mapOf("text" to "Caption <&>\n😀")))),
                        "edge_sidecar_to_children" to mapOf("edges" to items.map { mapOf("node" to it) }),
                    ),
                ),
            ),
        )
        val payload = mapper.writeValueAsString(mapOf("contextJSON" to mapper.writeValueAsString(context)))
        return "<script>[\"init\",[],[$payload]],</script>"
    }
}
