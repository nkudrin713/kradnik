package com.nkudrin713.kradnik.download

import com.nkudrin713.kradnik.download.video.TelegramVideoPolicy
import com.nkudrin713.kradnik.source.ExtractorSettings
import com.nkudrin713.kradnik.source.SourceRef
import com.nkudrin713.kradnik.source.SourceRequest

/** Existing cache identities. Menu identities are finalized only when creating a new job. */
object ResultKeyFactory {
    fun single(ref: SourceRef, identity: String, output: OutputType, presetName: String, extractor: ExtractorSettings? = null): SinglePlan = SinglePlan(SourceRequest(ref, presetName, extractor), output, source(identity, output, presetName))

    fun source(identity: String, output: OutputType, preset: String): String = "$identity:${output.dbValue}:$preset"
    fun choice(base: String, suffix: String): String = "$base:$suffix"
    fun optionSuffix(key: String, preset: String): String = "choice:$key:$preset"
    fun audioSuffix(quality: String): String = "audio:$quality"
    fun audio(base: String, quality: String): String = choice(base, audioSuffix(quality))

    /** The menu bitrate is an estimate. Preserve the resource and preset when preflight selects another rate. */
    fun adjustedAudioKey(key: String, quality: String): String? {
        val base = key.replace(bitrateSuffix, "")
        return audio(base, quality).takeUnless { it == key }
    }

    private val bitrateSuffix = Regex(":audio:[0-9]+K$")

    fun coverSuffix(): String = "cover:v1"
    fun subtitles(base: String): String = "$base:subs:v2"
    fun subtitleFallback(base: String): String = "$base:fallback"
    fun audioLanguage(base: String): String = "$base:audio-language:v1"
    fun playlistAudio(base: String): String = base.removeSuffix(":zip")
    fun playlistZip(base: String): String = "$base:zip"
    fun forNewJob(menuKey: String, output: OutputType): String {
        val suffix = when (output) {
            OutputType.VIDEO -> TelegramVideoPolicy.versionCacheKey("")
            OutputType.POST -> TelegramVideoPolicy.versionCacheKey(":post:v2")
            else -> return menuKey
        }
        return if (menuKey.endsWith(suffix)) menuKey else menuKey + suffix
    }
}
