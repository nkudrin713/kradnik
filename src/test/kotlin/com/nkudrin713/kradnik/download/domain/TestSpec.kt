package com.nkudrin713.kradnik.download.domain

import com.nkudrin713.kradnik.download.platform.DownloadPlatform
import com.nkudrin713.kradnik.download.source.DownloadSettings
import com.nkudrin713.kradnik.download.source.SourceRef
import com.nkudrin713.kradnik.download.source.SourceRequest

fun testSpec(): SinglePlan = SinglePlan(
    source = SourceRequest(SourceRef(DownloadPlatform.YOUTUBE, "", ""), DownloadSettings("", "")),
    cacheKey = "",
    outputType = OutputType.VIDEO,
)
