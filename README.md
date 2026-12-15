# Kradnik

A Telegram bot for saving public videos, photos, and posts from social networks. Send a link, choose what to download, and receive the files in Telegram.

## Features

- Download videos from YouTube, Instagram, VK, and Threads with a choice of quality.
- Save audio as MP3 or download video covers where available.
- Save entire Instagram and VK posts with their text, photos, and videos.
- Download YouTube playlists as individual MP3 tracks or a ZIP archive, up to 100 tracks at a time.
- Track download progress, cancel requests, and retry failed downloads.
- Monitor bot activity and manage enabled sources through a web dashboard.

Use the bot in a private chat or inline in other chats with `@your_bot <link>`. Full posts and playlists require a private chat. The interface supports English and Russian, including an informal Russian mode.

Selecting a language with `/language` also updates command descriptions in the private chat's Menu, independently of the Telegram interface language.

One coordinator cleans interrupted workspaces and requeues interrupted jobs before starting either worker pool. Single downloads and playlists keep separate worker limits. Shutdown interrupts both pools before waiting for either to finish. Each claim runs in one transaction. The store serializes claims across pools, skips locked rows and takes the oldest eligible job for the requested workload. A user can have only one processing job across both pools.

If the database connection is lost while recording a final result, the worker keeps that result in memory and checks the job status every five seconds until the database responds. It writes only while the job is still processing. This recovery never sends the media again. Stopping the process loses an unrecorded result, so startup recovery can repeat delivery.

Queue positions update automatically and appear on one line. Download errors briefly explain the problem and suggest what to do next.

Only public content available without signing in is supported.

VK post links are converted to plain text with their full URLs. Descriptive link labels are retained; repeated or shortened URL labels are omitted. Unrecognized markup is preserved.

## Download architecture

TelegramUpdateHandler routes language, job and menu callbacks by prefix. It decodes each supported command once and passes the callback ID, user, update ID and chat or inline address to one handler. Unknown and malformed commands are ignored. A normal selection is first checked without claiming the menu. For direct chats Telegram creates a status outside the transaction. The service locks the menu, rechecks the selection and platform, then inserts the job and consumes the menu in one transaction. A conflict or rollback removes the provisional status. Inline messages are updated only after commit. Inline eligibility is checked against the saved plan before the menu is consumed. Playlists, image groups, posts and selections with post text require a direct chat, regardless of the button key.

Source adapters extract metadata and download media. `SourcePost` contains text, author, and ordered media references; it carries no menu policy. Each adapter describes the actions supported by a prepared post. FormatSelector ranks streams by audio language, codec compatibility and quality, and estimates the combined size. MediaChoiceBuilder turns the selections into localized options and applies upload limits. PlaylistChoicePlanner owns playlist ranges and delivery modes. SingleMediaDownloader handles every OutputType explicitly. Audio, video and saved photo groups share one metadata and preflight step. Instagram and VK photos share an HTTP download path and a 10,000,000-byte limit per photo. Covers use catalog metadata and allow JPEG, PNG and WebP up to the smaller of 20,000,000 bytes and the configured upload limit. PostHandler preserves post order and text and uses the same video preparer as standalone downloads. The processor checks the cache before creating files and sends the resulting MediaArtifact. JobExecutor owns cleanup.

URL recognition, source settings, and download specifications live in the service packages: `download/youtube`, `download/instagram`, `download/vk`, and `download/threads`. `SourceRegistry` registers one adapter per platform. An adapter can support playlists independently of media planning. Media sources implement standalone downloads, indexed post items, or both. They supply a primary plan for the video or post and an optional audio plan. A detected audio stream alone does not enable audio extraction. The planner matches the submitted URL once and reuses that adapter for playlist detection and media choices. A canonical URL can be resolved separately. Menu and cover requests use `inspect` to list formats without applying a selector. Workers pass the saved single-item plan to preparation and the preflight-approved plan to download. The preset name identifies the cache variant. Extractor settings are optional for direct downloads. VK wall posts and covers omit them, while Instagram retains its yt-dlp fallback. Saved menus and jobs keep their flat fields, using an empty selector and argument list when no extractor is needed. YouTube chooses audio client options from the output type independently of saved yt-dlp flags. Sources with identical metadata paths share the implementation. The menu catalog can become stale while a job waits. Execution checks the saved selection once and passes that preparation to the downloader. Both playlist delivery modes pass the saved source to the adapter even without extractor settings. YouTube applies its legacy 96K fallback only when the saved selector is missing or blank. YouTube playlists use one flat listing and download each uncached track directly without a separate metadata command. Shared planning and media handlers use those contracts; yt-dlp command arguments are assembled outside the common workflows.

Execution depends on contracts for storage, delivery, cache, and notifications. JPA entities, saved JSON formats, and Telegram SDK types stay in their adapters. Menus and jobs share a typed DownloadPlan (SinglePlan or PlaylistPlan). SourceRef identifies the resource by platform and URLs. SourceRequest keeps the cache variant and optional ExtractorSettings for the selected format and arguments. JobExecutor checks the claimed job, runs the matching single or playlist processor and cleans up its workspace. Cached single downloads skip workspace creation. Each playlist occupies one queue slot. Its checkpoints use the original track positions, including repeated tracks. Audio messages resume from recorded results and merge newly persisted tracks in memory. ZIP attempts rebuild local files. Both modes use the same progress and failure accounting. Audio-message playlists look up pending track IDs in two bulk reads at most. Completed single audio takes priority over matching playlist items on the same platform. ZIP delivery always needs local files.

A single cache hit requires the same platform, resource key, output type and saved stream selector (including the audio stream for merged video). The key keeps the preset and menu variant, the cover version, and the language and Telegram delivery profiles where applicable. Posts also version the receipt format. Existing keys and receipts remain readable. Chat deliveries keep the reply target. Inline edits use a cached `file_id` directly or upload a new file to the storage chat first. Posts, photo groups and playlists require a chat destination. `TelegramInput` distinguishes local paths from stored Telegram file IDs. Cloud uploads use multipart files and local Bot API uploads use shared-volume URIs. Stored IDs bypass disk access and video probing. Only an explicit invalid file ID before the first successful Telegram request triggers a fresh download. A later album failure, an incomplete response or an uncertain network outcome stops delivery without replaying earlier messages. Standard tagged YouTube MP3s share a key per video and bitrate in both directions. Custom playlist encodings only reuse matching playlist settings. Retry ancestry lives in retryOfJobId. Retrying a playlist reuses staged tracks and checks missing tracks individually, without reusing a whole playlist receipt. Process, track and archive monitors share a cancellable size scan. AudioDownloader checks the file on disk for single tracks, playlist messages and ZIP entries. Only playlist items use the playlist workspace monitor. The caller owns progress, delivery and cleanup. Both track and archive workspaces allow three times the upload limit for temporary files and require 64 MiB of free space. Only a successful database transition triggers a final notification. The job keeps playlist progress, recipient and status address separate from the plan. The store locks each incoming Telegram update ID and checks for duplicates in the insert transaction. Playlist retries lock the source job and check for an existing child before creating another job. DownloadJobService handles creation and retry rules. Workers, progress reporters and cancellation handlers use JobStore directly. JpaJobStore owns transaction boundaries for individual reads and writes. The store inserts a CreateDownloadJobCommand and returns a DownloadJob with a database-assigned ID. Status checks select only the status column and skip media and playlist data. PlaylistBatches sends up to ten staged tracks at a time, waits one second between requests and replies only on the first request. TelegramMediaSender validates one response per call. Before the next request, PostgreSQL records the exact confirmed positions. Restart skips delivered positions. A failed delivery can reuse staged file IDs on retry. If Telegram accepts a batch and the process stops before the checkpoint commits, that batch may be sent again. The storage layer preserves the original flat menu JSON and job columns. If fresh metadata changes the MP3 bitrate, completion saves the receipt and the corrected cache key atomically. Job creation owns initial cache-key finalization; execution and retries use saved selections and typed failures. Architecture tests enforce the boundaries and exercise fixture sources with independent delivery implementations.

| Source | Supported actions |
| --- | --- |
| YouTube video; VK video or clip | Video quality options, audio, cover |
| YouTube playlist | Audio messages or ZIP; all tracks up to 100, otherwise the first or last 100 |
| Instagram single video | Full post, video quality options, audio, cover |
| Instagram photos or mixed carousel | Full post |
| VK wall post, including text-only posts | Full post |
| Threads single video | Video quality options |
| Threads video collection | Ordered video album |

Options depend on available metadata and upload limits. Video, audio and playlist estimates use decimal kilobits per second and round up to whole bytes. Audio requires a usable duration estimate. The menu and preflight choose the highest supported bitrate that fits 14/15 of the upload limit. A playlist range with missing durations has no size estimate. Covers require a thumbnail. Posts and video albums retain up to 20 supported media items in source order, including duplicates. Full posts, video albums, and playlists require a private chat. Download selections are saved separately from temporary source preparation, so menu policy does not change an already saved selection.

For YouTube format menus, video and audio downloads, and playlists, yt-dlp selects its default player clients. A configured PO Token provider is available to those clients.
For YouTube video quality options, the bot follows the extractor's audio-language ranking. It prefers the marked original track at each resolution, then uses codec compatibility and bitrate to choose between equally ranked tracks.

## Stack

Kotlin, Java 21, Spring Boot, PostgreSQL, yt-dlp, FFmpeg, and Docker Compose.

## Self-hosting

Run your own instance with a Telegram bot token. Deployment configuration is provided in [Docker Compose](docker-compose.yml) and the [environment example](.env.example).

The responsive web dashboard combines activity charts with a compact system sidebar. Charts switch between the last 14 days and all recorded history, grouped by UTC month; monthly active users are counted uniquely within each month. Audience details, all-time totals, diagnostics, source switches, and database backup controls expand on demand.

When yt-dlp exits with an error or times out, the bot saves the stage, available version and format details, exit code, and diagnostic signals such as HTTP 403, a missing YouTube PO token, or a signature challenge failure. It summarizes stderr and removes URLs from the terminal error before saving it.
