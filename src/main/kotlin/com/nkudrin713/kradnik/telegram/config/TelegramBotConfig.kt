package com.nkudrin713.kradnik.telegram.config

import com.nkudrin713.kradnik.download.TelegramUploadLimits
import com.pengrad.telegrambot.TelegramBot
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import okio.BufferedSink
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration
@EnableConfigurationProperties(TelegramBotProperties::class)
class TelegramBotConfig(
    private val properties: TelegramBotProperties,
) {
    @Bean
    fun telegramBot(): TelegramBot {
        val httpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                val body = request.body
                // Only the application may retry a send after a confirmed rejection (429).
                if (body == null || !request.url.pathSegments.last().startsWith("send")) {
                    chain.proceed(request)
                } else {
                    chain.proceed(request.newBuilder().method(request.method, SingleSend(body)).build())
                }
            }
            .addInterceptor { chain ->
                if (chain.request().url.encodedPath.startsWith("/file/bot")) {
                    chain.call().timeout().deadline(30, java.util.concurrent.TimeUnit.SECONDS)
                }
                chain.proceed(chain.request())
            }
            .followRedirects(false)
            .connectTimeout(properties.connectTimeout)
            .writeTimeout(properties.requestTimeout)
            .readTimeout(properties.requestTimeout)
            .callTimeout(properties.requestTimeout)
            .build()

        return TelegramBot.Builder(properties.token)
            .apiUrl(properties.normalizedApiUrl)
            .fileApiUrl(properties.normalizedFileApiUrl)
            .okHttpClient(httpClient)
            .build()
    }

    @Bean
    fun telegramUploadLimits(): TelegramUploadLimits {
        return TelegramUploadLimits(
            maxUploadBytes = properties.maxUploadBytes,
            localMode = properties.localApi,
        )
    }
}

private class SingleSend(private val body: RequestBody) : RequestBody() {
    override fun isOneShot() = true
    override fun contentType() = body.contentType()
    override fun contentLength() = body.contentLength()
    override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
}
