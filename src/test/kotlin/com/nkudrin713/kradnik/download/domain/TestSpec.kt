package com.nkudrin713.kradnik.download.domain

import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import com.nkudrin713.kradnik.download.source.SourceRequest

fun testSpec(): SinglePlan = SinglePlan(
    source = SourceRequest(
        originalUrl = "",
        normalizedUrl = "",
        platform = DownloadPlatform.YOUTUBE,
        formatSelector = "",
        presetName = "",
    ),
    cacheKey = "",
    outputType = OutputType.VIDEO,
)
