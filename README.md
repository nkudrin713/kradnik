# Kradnik

[@kradnik_bot in Telegram](https://t.me/kradnik_bot)

Kradnik downloads videos, photos, and audio from YouTube, Instagram, VK, and Threads. Send the bot a link, choose a format, and get the files right in your chat.

## Features

- Choose video quality, save thumbnails, or extract audio as MP3.
- Burn subtitles into videos up to two minutes long. Kradnik prefers matching authored captions. Otherwise it detects Russian or English from the audio with TinyLID and generates subtitles locally with TinyASR. If recognition fails or finds no speech, the bot sends the video without subtitles and shows a notice.
- Retry a failed download with the same format and subtitle setting without reopening the menu.
- Save full posts with text, photos, and videos.
- Download YouTube playlists as individual MP3 tracks or a single ZIP archive.

## Tech stack

Kotlin, Java 21, Spring Boot, PostgreSQL, Telegram Bot API, yt-dlp, FFmpeg, [TinyASR](https://github.com/dkaraush/tinyasr) and Docker Compose.

## Code map

Follow a request from `telegram/handler` through the format menu in `choice`, the PostgreSQL queue in `queue` and media processing in `download`. Platform adapters live in `source`.

```mermaid
flowchart LR
    Handler[BOT · Telegram handler] --> Menu[choice]
    Menu -->|Catalog miss| Source[source]
    Sender -->|Save failed download for retry| Menu
    Menu -->|Persist menu| Session[(DownloadChoiceSessionEntity)]
    Menu -->|Confirm selection| Queue[(PostgreSQL queue)]
    Queue -->|Shared NOTIFY and atomic claim| Download[WORKER · download]
    Download -->|Fetch files| Source
    Download --> Sender[Telegram sender]
```

`DownloadChoiceService` returns immutable `DownloadChoiceSession` snapshots to Telegram handlers. It locks and revalidates the stored menu before creating a job and marking the selection in the same transaction. `JobExecutor` dispatches singles and playlists. `JobLifecycle` records the result before publishing final status updates.

## Scaling

Compose runs one bot and one worker by default. Set `WORKER_REPLICAS` to scale downloads. PostgreSQL stores jobs and signals replicas by workload with `LISTEN/NOTIFY`. A standalone JVM defaults to `KRADNIK_ROLE=ALL`.

The bot shares format lookups for five minutes and replies directly with a menu on cache hits in regular chats. Two preloaded yt-dlp processes handle catalog requests. Workers serialize identical single downloads and reuse completed Telegram files. Each platform has a shared request limit per outbound IP group.

See [deployment, upgrades and worker limits](SCALING.md) before switching from a single instance.

## Contact

[@nicknorthern](https://t.me/nicknorthern) · [n_kudrin@icloud.com](mailto:n_kudrin@icloud.com)
