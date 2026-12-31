package com.nkudrin713.kradnik.choice

import com.nkudrin713.kradnik.source.MediaMetadata
import com.nkudrin713.kradnik.source.PostOptions
import com.nkudrin713.kradnik.source.PreparedPostSource
import com.nkudrin713.kradnik.source.PreparedSource
import com.nkudrin713.kradnik.source.SourcePost
import com.nkudrin713.kradnik.source.SourceRequest
import kotlinx.coroutines.CompletableDeferred
import java.time.Duration

/** Only menu data is shared. Each caller still resolves its own source, language and Telegram session. */
internal class CatalogCache(private val nanoTime: () -> Long = System::nanoTime) {
    private val ttl = Duration.ofMinutes(5).toNanos()
    private data class Entry(val created: Long, val catalog: PreparedSource)
    private val entries = LinkedHashMap<SourceRequest, Entry>(256, 0.75f, true)
    private val pending = mutableMapOf<SourceRequest, CompletableDeferred<PreparedSource>>()

    private fun key(request: SourceRequest) = request.copy(ref = request.ref.copy(originalUrl = request.ref.normalizedUrl))

    fun peek(request: SourceRequest): PreparedSource? = synchronized(entries) {
        entries[key(request)]?.takeIf { nanoTime() - it.created < ttl }?.catalog
    }

    suspend fun get(request: SourceRequest, load: suspend () -> PreparedSource): PreparedSource {
        val key = key(request)
        val owner = CompletableDeferred<PreparedSource>()
        val existing = synchronized(entries) {
            entries[key]?.let {
                if (nanoTime() - it.created < ttl) return it.catalog
                entries.remove(key)
            }
            pending.putIfAbsent(key, owner)
        }
        if (existing != null) return existing.await()
        try {
            val catalog = snapshot(load())
            synchronized(entries) {
                entries[key] = Entry(nanoTime(), catalog)
                if (entries.size > 256) entries.remove(entries.keys.first())
            }
            owner.complete(catalog)
            return catalog
        } catch (error: Throwable) {
            owner.completeExceptionally(error)
            throw error
        } finally {
            synchronized(entries) { pending.remove(key) }
        }
    }

    private data class Media(override val metadata: MediaMetadata, override val canonicalUrl: String?, override val hasThumbnail: Boolean) : PreparedSource
    private data class Post(
        override val metadata: MediaMetadata,
        override val canonicalUrl: String?,
        override val hasThumbnail: Boolean,
        override val options: PostOptions,
        override val post: SourcePost,
    ) : PreparedPostSource

    private fun snapshot(source: PreparedSource): PreparedSource {
        val metadata = source.metadata.copy(thumbnail = null)
        if (source !is PreparedPostSource) return Media(metadata, source.canonicalUrl, source.hasThumbnail)
        val post = source.post.copy(items = source.post.items.mapIndexed { i, item -> item.copy(reference = i.toString()) })
        return Post(metadata, source.canonicalUrl, source.hasThumbnail, source.options, post)
    }
}
