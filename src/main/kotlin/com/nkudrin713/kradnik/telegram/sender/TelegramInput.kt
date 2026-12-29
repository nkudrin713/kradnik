package com.nkudrin713.kradnik.telegram.sender

import java.io.File
import java.nio.file.Path

sealed interface TelegramInput {
    data class Local(val path: Path) : TelegramInput
    data class Stored(val fileId: String) : TelegramInput
}

/** Only local files can become multipart attachments or shared-volume URIs. */
internal inline fun <T> TelegramInput.attach(localApi: Boolean, upload: (File) -> T, reference: (String) -> T): T = when (this) {
    is TelegramInput.Stored -> reference(fileId)
    is TelegramInput.Local -> if (localApi) reference(path.toAbsolutePath().normalize().toUri().toString()) else upload(path.toFile())
}
