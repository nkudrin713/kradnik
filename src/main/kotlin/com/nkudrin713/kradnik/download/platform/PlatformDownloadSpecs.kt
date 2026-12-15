package com.nkudrin713.kradnik.download.platform

import com.nkudrin713.kradnik.download.domain.SinglePlan

class UnsupportedPlatformException(message: String) : RuntimeException(message)

data class PlatformDownloadSpecs(val primary: SinglePlan, val audio: SinglePlan? = null)
