package com.nkudrin713.kradnik.download.instagram

import com.nkudrin713.kradnik.download.identity.parseUrlOrNull
import com.nkudrin713.kradnik.download.identity.pathSegments
import java.net.URI

internal data class InstagramMediaUrl(
    val normalized: String,
    val key: String,
    val shortcode: String,
)

internal fun parseInstagramMediaUrl(value: String): InstagramMediaUrl? {
    val uri = parseUrlOrNull(value.trim()) ?: return null
    if (!isInstagramHostName(uri.host)) {
        return null
    }

    val segments = uri.pathSegments()
    val type = segments.firstOrNull()?.takeIf { it in INSTAGRAM_MEDIA_TYPES } ?: return null
    val shortcode = segments.getOrNull(1)?.takeIf(INSTAGRAM_SHORTCODE::matches) ?: return null
    return InstagramMediaUrl(
        normalized = "https://www.instagram.com/$type/$shortcode/",
        key = "$type:$shortcode",
        shortcode = shortcode,
    )
}

internal fun isInstagramHost(value: String): Boolean {
    return isInstagramHostName(parseUrlOrNull(value.trim())?.host)
}

private fun isInstagramHostName(value: String?): Boolean {
    val host = value?.lowercase()
    return host == "instagram.com" || host == "www.instagram.com" || host == "m.instagram.com"
}

private val INSTAGRAM_MEDIA_TYPES = setOf("p", "reel", "reels", "tv")
private val INSTAGRAM_SHORTCODE = Regex("[A-Za-z0-9_-]+")

private val SHARE_PATH = Regex("/share/(?:reel/)?[A-Za-z0-9_-]+/?")

internal fun parseInstagramShareUrl(value: String): URI? {
    val uri = parseUrlOrNull(value.trim()) ?: return null
    if (!uri.isInstagramHttps() || !SHARE_PATH.matches(uri.rawPath)) return null
    return URI("https://www.instagram.com${uri.rawPath}")
}

internal fun URI.isInstagramHttps(): Boolean = scheme.equals("https", ignoreCase = true) && isInstagramHostName(host) && userInfo == null && (port == -1 || port == 443)
