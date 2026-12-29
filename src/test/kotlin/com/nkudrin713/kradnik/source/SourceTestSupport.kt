package com.nkudrin713.kradnik.source

import com.nkudrin713.kradnik.source.instagram.InstagramSourceAdapter
import com.nkudrin713.kradnik.source.threads.ThreadsSourceAdapter
import com.nkudrin713.kradnik.source.vk.VkSourceAdapter
import com.nkudrin713.kradnik.source.youtube.YouTubeSourceAdapter
import com.nkudrin713.kradnik.source.ytdlp.YtDlpService
import io.mockk.mockk

fun testSourceRegistry(ytDlp: YtDlpService = mockk()): SourceRegistry = SourceRegistry(
    listOf(
        YouTubeSourceAdapter(ytDlp),
        InstagramSourceAdapter(mockk(), ytDlp),
        ThreadsSourceAdapter(ytDlp),
        VkSourceAdapter(mockk(), mockk(), ytDlp),
    ),
)
