package com.nkudrin713.kradnik.transcription

import com.nkudrin713.kradnik.telegram.TelegramApiClient
import com.nkudrin713.kradnik.telegram.config.TelegramBotProperties
import com.pengrad.telegrambot.TelegramBot
import com.pengrad.telegrambot.request.GetFile
import kotlinx.coroutines.runInterruptible
import org.springframework.stereotype.Component
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

internal const val MAX_INPUT = 20_000_000L

@Component
class TelegramFileDownloader(
    private val api: TelegramApiClient,
    private val bot: TelegramBot,
    private val config: TelegramBotProperties,
) {
    suspend fun fetch(recording: Recording, target: Path) {
        val file = api.executeIo(GetFile(recording.file)).file()
        require((file.fileSize() ?: 0) <= MAX_INPUT)
        val path = file.filePath()
        runInterruptible {
            val stream = if (path.startsWith('/')) {
                require(config.localApi)
                localMedia(Path.of("/incoming"), config.token, recording.kind, path)
            } else {
                require(path.matches(Regex("(voice|video_notes)/[A-Za-z0-9_-]+[.][A-Za-z0-9]+")))
                bot.getFileStream(file)
            }
            stream.use { input ->
                Files.newOutputStream(target).use { output ->
                    val buffer = ByteArray(32768)
                    var total = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n == -1) break
                        total += n
                        require(total <= MAX_INPUT)
                        output.write(buffer, 0, n)
                    }
                    require(total > 0)
                }
            }
        }
    }
}

internal fun localMedia(root: Path, token: String, kind: String, path: String): InputStream {
    require(kind == "voice" || kind == "video_notes")
    val prefix = "/var/lib/telegram-bot-api/$token/$kind/"
    require(path.startsWith(prefix))
    val name = path.removePrefix(prefix)
    require(name.isNotBlank() && '/' !in name && name != "." && name != "..")
    val directory = root.resolve(kind)
    require(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
    val file = directory.resolve(name)
    require(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
    return Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)
}
