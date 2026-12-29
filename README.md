# Kradnik

[Open @kradnik_bot in Telegram](https://t.me/kradnik_bot)

Kradnik downloads videos, photos, and audio from YouTube, Instagram, VK, and Threads. Send the bot a link, choose a format, and get the files right in your chat.

## Features

- Choose video quality, save thumbnails, or extract audio as MP3.
- Burn subtitles into videos up to two minutes long. Kradnik prefers matching authored captions. Otherwise it detects Russian or English from the audio with TinyLID and generates subtitles locally with TinyASR. If recognition fails or finds no speech, the bot sends the video without subtitles and shows a notice.
- Save full posts with text, photos, and videos.
- Download YouTube playlists as individual MP3 tracks or a single ZIP archive.

## Tech stack

Kotlin, Java 21, Spring Boot, PostgreSQL, Telegram Bot API, yt-dlp, FFmpeg, [TinyASR](https://github.com/dkaraush/tinyasr) and Docker Compose.

## Contact

[Telegram](https://t.me/nicknorthern) · [GitHub](https://github.com/nkudrin713) · [i@nkudrin.ru](mailto:i@nkudrin.ru)
