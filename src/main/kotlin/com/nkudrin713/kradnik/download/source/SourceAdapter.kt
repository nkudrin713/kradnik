package com.nkudrin713.kradnik.download.source

import com.nkudrin713.kradnik.download.domain.DownloadedFile
import com.nkudrin713.kradnik.download.domain.MediaMetadata
import com.nkudrin713.kradnik.download.domain.PlaylistAudioEntry
import com.nkudrin713.kradnik.download.domain.PlaylistPlan
import com.nkudrin713.kradnik.download.domain.PostMediaKind
import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import com.nkudrin713.kradnik.download.platform.PlatformDownloadSpecs
import java.nio.file.Path

interface SourceAdapter {
    val platform: DownloadPlatform
    fun supports(url: String): Boolean
}

data class PlaylistAudioMatch(val sourceId: String, val source: SourceRequest)

interface MediaSourceAdapter : SourceAdapter {
    fun playlistAudioMatch(plan: SinglePlan): PlaylistAudioMatch? = null
    fun resolve(url: String): PlatformDownloadSpecs
    fun select(spec: SinglePlan, selection: MediaSelection): SinglePlan
    suspend fun captions(plan: SinglePlan, language: String, directory: Path): Path? = null
    suspend fun inspect(request: SourceRequest): PreparedSource
    suspend fun prepare(plan: SinglePlan): PreparedSource = inspect(plan.source)
}

interface SingleSourceAdapter : MediaSourceAdapter {
    suspend fun download(plan: SinglePlan, prepared: PreparedSource, directory: Path): DownloadedFile
}

interface PreparedSource {
    val metadata: MediaMetadata
    val canonicalUrl: String? get() = null
}

/** User-selected output parameters; source adapters translate these into their saved execution settings. */
sealed interface MediaSelection {
    data object OriginalVideo : MediaSelection
    data class Video(val videoId: String, val audioId: String?, val key: String) : MediaSelection
    data class Audio(val quality: String) : MediaSelection
    data object Cover : MediaSelection
    data class Post(val text: String?) : MediaSelection
    data object VideoCollection : MediaSelection
}

interface PostSourceAdapter : MediaSourceAdapter {
    suspend fun downloadPostItem(request: SourceRequest, prepared: PreparedPostSource, index: Int, directory: Path): DownloadedFile
}

interface PlaylistSourceAdapter : SourceAdapter {
    suspend fun playlist(url: String, audioQuality: String): PlaylistPlan?
    fun playlistItemUrl(entry: PlaylistAudioEntry): String
    fun playlistItemCacheKey(entry: PlaylistAudioEntry, source: SourceRequest): String?
    suspend fun downloadPlaylistItem(entry: PlaylistAudioEntry, directory: Path, source: SourceRequest): DownloadedFile
}

enum class PostOptions { POST_ONLY, POST_AND_MEDIA, VIDEO_ONLY, VIDEO_COLLECTION }

interface PreparedPostSource : PreparedSource {
    val options: PostOptions get() = PostOptions.POST_ONLY
    val post: SourcePost
    val mediaKinds: List<PostMediaKind> get() = post.items.map { it.kind }
}

/** Ordered source positions are distinct even when several positions reference the same media. */
data class SourcePostItem(val kind: PostMediaKind, val reference: String)

/** Extracted content only; choice planners own the supported menu actions. */
data class SourcePost(
    val items: List<SourcePostItem>,
    val text: String? = null,
    val authorUsername: String? = null,
) {
    init {
        require(items.size <= 20 && (items.isNotEmpty() || !text.isNullOrBlank())) { "A post requires text or up to 20 media items" }
    }
}
