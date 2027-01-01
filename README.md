# Kradnik

[@kradnik_bot in Telegram](https://t.me/kradnik_bot)

Kradnik downloads videos, photos, and audio from YouTube, Instagram, VK, and Threads. Send a link and get the files in your chat. Choose a format each time or set a default.

## Features

### Supported links

- **YouTube and YouTube Music** — videos, Shorts, playlists and short `youtu.be` links.
- **Instagram** — Reels, photos, videos and carousels, including Instagram share links.
- **VK** — videos, clips and wall posts with text, photos and videos.
- **Threads** — individual videos and video collections from carousel posts.

### Download options

- Preview the title, author or duration and file sizes when available.
- Choose the original video or an available resolution from 1080p, 720p, 480p and 360p.
- Extract audio as MP3 or save the cover image.
- Save a full Instagram or VK post with its text and attachments.
- In Telegram Guest Mode, send `@kradnik_bot <link>` for a single video, audio file or cover. Use a private chat for full posts, albums and playlists.

### Personal settings

- Open `/settings` in a private chat. By default, Kradnik asks what to download for each link.
- Download automatically in the best available quality, set a resolution limit, or choose MP3, cover or full post.
- With a resolution limit, Kradnik picks the highest available quality at or below it. If no matching format fits, the bot shows the available alternatives.
- Tap **Other format** after an automatic download to choose again without changing your default.
- Set subtitles on or off by default. Groups, Guest Mode and playlists keep manual format selection.
- Choose English, Russian or informal Russian for messages and buttons in settings or with `/language`. Command descriptions follow Telegram’s interface language (Russian or English, with English as the fallback).

### Group transcription

- When [enabled by the operator](SCALING.md#group-transcription), [add Kradnik as a group admin](https://t.me/kradnik_bot?startgroup&admin=manage_chat) to receive silent replies to new voice and video notes. Music files, documents and ordinary videos are ignored.
- Keep Privacy Mode on. Admins receive all group messages. Kradnik recognizes Russian and English locally, up to 10 minutes and 20 MB per recording. Replies stay in the original topic and may outlive the recording.
- New groups start with transcription on. In existing groups, an admin can enable it with `/settings`. The choice applies to all topics.

### Subtitles

- Toggle burned-in subtitles in the format menu for videos up to two minutes long.
- Kradnik prefers matching creator-provided captions. Otherwise it detects Russian or English with TinyLID and transcribes speech locally with TinyASR.
- If recognition fails or finds no speech, Kradnik sends the video without subtitles and adds a notice.

### YouTube playlists

- Download up to 100 tracks as individual MP3 files or one ZIP archive. For longer playlists, choose the first or last 100 tracks.
- Preview the track count, total duration and estimated size when available.
- Follow progress by track, see why items were skipped and retry failed tracks.

### Queue and retries

- Track your queue position and watch download, ZIP creation and upload progress.
- Cancel a queued or active download and return to the format menu.
- Retry a failed link lookup or repeat a failed download with the same format and subtitle choice.
- Receive previously uploaded files directly from Telegram when a cached copy is available.

### Bot commands

- `/start` — start the bot and choose a language on first use.
- `/help` — see supported downloads and limits.
- `/settings` — change personal preferences or group transcription.
- `/language` — switch languages.
- `/legal` — read the disclaimer.
- `/donate` — support the project.

### Optional admin dashboard

- Monitor queues, workers, memory usage, user activity, download outcomes and errors.
- Enable or disable individual platforms, check database size and start a backup.

## Tech stack

Kotlin, Java 21, Spring Boot, PostgreSQL, Telegram Bot API, yt-dlp, FFmpeg, [TinyASR](https://github.com/dkaraush/tinyasr) and Docker Compose.

## Code map

Follow a request from `telegram/handler` through the format menu in `choice`, the PostgreSQL queue in `queue` and media processing in `download`. Platform adapters live in `source`.

```mermaid
flowchart LR
    Handler[BOT · Telegram handler] --> Menu[choice]
    Handler -->|Group voice or video note| SpeechQueue[(Transcription queue)]
    SpeechQueue --> Speech[WORKER · FFmpeg + TinyASR]
    Speech --> Sender
    Menu -->|Catalog miss| Source[source]
    Sender -->|Save failed download for retry| Menu
    Menu -->|Persist menu| Session[(DownloadChoiceSessionEntity)]
    Menu -->|Automatic or manual selection| Queue[(PostgreSQL queue)]
    Queue -->|Shared NOTIFY and atomic claim| Download[WORKER · download]
    Download -->|Fetch files| Source
    Download --> Sender[Telegram sender]
```

`DownloadChoiceService` returns immutable `DownloadChoiceSession` snapshots to Telegram handlers. It locks and revalidates the stored menu before creating a job and marking the selection in the same transaction. `JobExecutor` dispatches singles and playlists. `JobLifecycle` records the result before publishing final status updates.

## Scaling

Compose runs one bot and one worker by default. Set `WORKER_REPLICAS` to scale downloads. PostgreSQL stores jobs and signals replicas by workload with `LISTEN/NOTIFY`. A standalone JVM defaults to `KRADNIK_ROLE=ALL`.

The bot shares format lookups for five minutes and sends manual menus directly on cache hits in regular chats. Two preloaded yt-dlp processes handle catalog requests. Workers serialize identical single downloads and reuse completed Telegram files. Each platform has a shared request limit per outbound IP group.

See [deployment, upgrades and worker limits](SCALING.md) before switching from a single instance.
