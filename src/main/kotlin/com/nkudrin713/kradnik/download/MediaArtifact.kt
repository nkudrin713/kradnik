package com.nkudrin713.kradnik.download

import java.nio.file.Path

/** Ready-to-send local media. Its shape determines delivery independently of the requested product. */
sealed interface MediaArtifact {
    data class Video(val file: Path, val subtitleFallback: Boolean = false, val caption: String? = null) : MediaArtifact

    data class Audio(val file: Path, val metadata: AudioMetadata, val quality: String? = null) : MediaArtifact

    data class Document(val file: Path) : MediaArtifact

    data class Post(val items: List<PostMedia>, val text: String? = null) : MediaArtifact {
        init {
            require(items.size <= 20 && (items.isNotEmpty() || !text.isNullOrBlank())) { "A post requires text or up to 20 media items" }
        }
    }

    data class Photos(val files: List<Path>) : MediaArtifact {
        init {
            require(files.isNotEmpty()) { "At least one photo is required" }
        }
    }
}

enum class PostMediaKind { PHOTO, VIDEO }

data class PostMedia(val kind: PostMediaKind, val file: Path)

data class AudioMetadata(
    val title: String?,
    val performer: String?,
    val durationSeconds: Int?,
)

data class DownloadedFile(
    val file: Path,
    val sizeBytes: Long,
    val additionalFiles: List<Path> = emptyList(),
) {
    val files: List<Path>
        get() = listOf(file) + additionalFiles
}
