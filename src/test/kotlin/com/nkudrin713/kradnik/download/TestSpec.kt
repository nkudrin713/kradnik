package com.nkudrin713.kradnik.download

import com.nkudrin713.kradnik.source.DownloadPlatform
import com.nkudrin713.kradnik.source.SourceRef
import com.nkudrin713.kradnik.source.SourceRequest

fun testSpec(): SinglePlan = SinglePlan(
    source = SourceRequest(SourceRef(DownloadPlatform.YOUTUBE, "", ""), ""),
    cacheKey = "",
    outputType = OutputType.VIDEO,
)
