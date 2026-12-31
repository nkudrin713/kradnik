package com.nkudrin713.kradnik.choice

import com.nkudrin713.kradnik.download.DownloadFailure
import com.nkudrin713.kradnik.download.SinglePlan
import com.nkudrin713.kradnik.localization.BotLanguage
import com.nkudrin713.kradnik.source.PlatformAvailability
import com.nkudrin713.kradnik.source.PlatformDownloadSpecs
import com.nkudrin713.kradnik.source.PreparedPostSource
import com.nkudrin713.kradnik.source.PreparedSource
import com.nkudrin713.kradnik.source.SourceRegistry
import com.nkudrin713.kradnik.source.extractQueryParameter
import com.nkudrin713.kradnik.source.parseUrlOrNull
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode

/** Routes supported workloads and persists no live source preparation data. */
@Component
class DownloadChoicePlanner(
    private val sources: SourceRegistry,
    private val choices: MediaChoiceBuilder,
    private val playlistPlanner: PlaylistChoicePlanner,
    private val availability: PlatformAvailability,
) {
    private val catalog = CatalogCache()

    suspend fun plan(url: String, language: BotLanguage = BotLanguage.EN): DownloadChoicePlan {
        val source = sources.forUrl(url)
        availability.requireEnabled(source.platform)
        playlistPlanner.planOrNull(source, url, language)?.let { return it }
        val specs = source.resolve(url)
        val prepared = catalog.get(specs.primary.source) { extractCatalog(specs.primary) }
        return build(specs, prepared, language)
    }

    /** Pure lookup on the listener. Leave playlist resolution and error reporting to the worker. */
    fun cached(url: String, language: BotLanguage): DownloadChoicePlan? {
        val uri = parseUrlOrNull(url) ?: return null
        if (extractQueryParameter(uri, "list") != null) return null
        return try {
            val source = sources.forUrl(url)
            availability.requireEnabled(source.platform)
            val specs = source.resolve(url)
            val prepared = catalog.peek(specs.primary.source) ?: return null
            build(specs, prepared, language)
        } catch (_: Exception) {
            null
        }
    }

    private fun build(original: PlatformDownloadSpecs, prepared: PreparedSource, language: BotLanguage): DownloadChoicePlan {
        val metadata = prepared.metadata
        val specs = prepared.canonicalUrl?.let { sources.forUrl(it).resolve(it) } ?: original
        val options = choices.options(specs, prepared, language)
        if (options.isEmpty()) throw DownloadChoicePlanningException(specs.primary.platform)
        return DownloadChoicePlan(
            DownloadChoiceMediaInfo(
                title = metadata.title,
                durationSeconds = metadata.duration?.takeIf { it >= BigDecimal.ZERO }?.setScale(0, RoundingMode.DOWN)?.toLong(),
                authorUsername = (prepared as? PreparedPostSource)?.post?.authorUsername,
            ),
            options,
        )
    }

    private suspend fun extractCatalog(spec: SinglePlan): PreparedSource {
        try {
            return sources.inspect(spec.source)
        } catch (error: DownloadFailure) {
            throw DownloadChoicePlanningException(spec.platform, error)
        }
    }
}
