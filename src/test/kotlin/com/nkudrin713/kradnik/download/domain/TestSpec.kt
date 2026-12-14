package com.nkudrin713.kradnik.download.domain

import com.nkudrin713.kradnik.download.platform.DownloadPlatform

fun testSpec(): DownloadSpec = DownloadSpec(
    originalUrl = "",
    normalizedUrl = "",
    cacheKey = "",
    outputType = OutputType.VIDEO,
    platform = DownloadPlatform.YOUTUBE,
    formatSelector = "",
    presetName = "",
)
