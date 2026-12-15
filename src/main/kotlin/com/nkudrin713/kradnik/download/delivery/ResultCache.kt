package com.nkudrin713.kradnik.download.delivery

import com.nkudrin713.kradnik.download.domain.SinglePlan
import com.nkudrin713.kradnik.download.source.SourceRequest

/** Looks up reusable receipts; their encoding is owned by delivery adapters. */
interface ResultCache {
    fun find(request: SinglePlan): String?

    /** Maps source IDs to file IDs, preferring completed standalone tracks. */
    fun findAudio(keysById: Map<String, String?>, source: SourceRequest): Map<String, String>
}
