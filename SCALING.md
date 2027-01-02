# Operating Kradnik workers

## Deployment

Use the root `docker-compose.yml` for development. Production runs from the existing installation directory with Linux, Python 3.9+, Docker Compose, GNU coreutils and the existing `kradnik-prod` project. Keep PostgreSQL, the local Telegram Bot API and the YouTube provider running. Update them separately. The three named volumes must already exist.

Create `production.env` and `secrets.env` from the examples in `deploy/` in the installation directory, with mode 0600. Use one literal KEY=value per line. Single quotes are optional. Keep the admin backup mount at `backups/`. Store an encrypted copy of the configuration and recovery sets outside the VPS.

GitHub's production environment needs only DEPLOY_HOST, DEPLOY_USER, DEPLOY_PATH, DEPLOY_KNOWN_HOSTS and DEPLOY_SSH_KEY. Run Release on main to build and publish, then deploy. Deploy release can also select a published version from this system. The annotated tag records the image digest. If publishing stops after tagging, verify the digest and finish creating the GitHub release for that tag before invoking Deploy release.

The workflow installs each release under `releases/vX.Y.Z/`. It verifies the tag and image, then updates only app and worker. Run these commands from the installation directory after activation.

```sh
./current/deploy.py status
./current/deploy.py scale 2
./current/deploy.py backup
./current/deploy.py verify-backup recovery/20261230T010203Z
./current/deploy.py rollback
./current/deploy.py deploy v1.2.3
```

Manual deployment uses an installed release and needs registry access if its image is missing. Scaling is temporary. Edit WORKER_REPLICAS and reapply the current release to persist the change. Current and previous releases share host settings. Rollback changes the application and Compose definition only. It requires matching Flyway versions and does not restore settings, data or prior replica overrides.

## First upgrade from the single-instance release

1. Schedule a maintenance window. Let active transfers finish, stop the legacy app and verify there are no processing jobs. Keep its original .env and docker-compose.yml for the first backup. Verify an off-host recovery copy before upgrading.
2. Run the new release. The deployer refuses a running legacy app. It creates a private recovery set under `recovery/` and verifies a database restore in an isolated container before starting the new roles. The set includes secrets and PostgreSQL globals. The restore drill validates the application dump and schema, excluding grants and roles.
3. Flyway V43 migrates the queue. V44 adds runtime, pending-menu and throttle tables. V45 adds source limits and expiring permits. V47 replaces the V46 routing registry with shared notifications. V48 validates uniqueness of active users, subtitle work and single downloads. Conflicts abort migration without changing job data. V49 indexes successful audio tracks from completed playlists in a separate table. Allow disk space and migration time proportional to the saved track count. Drain all old replicas before upgrading. Verify app and worker health, the migration version, image digest and restart counts. Confirm one poller is active. Archive the legacy Compose and .env securely to prevent accidental reuse.

Never start the legacy binary against the distributed queue. It resets active jobs and deletes numeric workspaces. The first upgrade and schema changes block automatic rollback. If migration fails, keep the service stopped and inspect the schema before a forward fix. Restoring a database can lose newer data or replay sends. Reconcile every job and Telegram delivery since the snapshot.

For subsequent schema upgrades, the deployer checks for processing jobs before stopping the current release and again after shutdown. If the second check or backup verification fails before the target starts, it restarts only the containers that were running, provided PostgreSQL still reports the current schema. Check their health with `./current/deploy.py status`. The first upgrade never restarts the legacy app.

## Group transcription

V51 adds group preferences and a separate processing queue. The deployment switch `GROUP_TRANSCRIPTION_ENABLED` defaults to false. Apply it consistently to BOT and all WORKER replicas. Only one recording is processed across replicas. The worker checks the bot's current administrator status before fetching any media. Disabling a group invalidates existing jobs. A send already in progress may complete. A lost acknowledgement is never replayed.

With the cloud Bot API, enable the switch in the development environment. With the local server, start it first and let the bot initialize its own directory. Development and production use Bot API 10.4.

Upgrade the production Bot API separately from application releases. Match the tag in `deploy/compose.yaml` to the upstream commit in `Dockerfile.telegram-bot-api`. Run the manual `Publish Telegram Bot API` workflow on main to build for `linux/amd64` and publish to GHCR. Pull and test the image on the VPS before switching. Drain the queues, stop app and workers, stop the API and back up its data volume. Recreate only `telegram-bot-api` with the existing volumes. Check its version and health before restarting app and workers, then verify `getMe` and polling.

Before enabling local transcription, ensure the authenticated bot's `voice` and `video_notes` directories exist in the server data volume. The following preparation uses the existing bot directory and the API container's own user. Supply the token through the shell environment with tracing disabled. Never print expanded Compose configuration, mount paths or container environments.

```sh
printf '%s\n' "$TELEGRAM_BOT_TOKEN" | docker exec -i kradnik-prod-telegram-bot-api sh -ec '
  read -r bot
  test -n "$bot"
  cd /var/lib/telegram-bot-api
  test ! -L "$bot"
  cd "$bot" 2>/dev/null
  test ! -L voice && test ! -L video_notes
  mkdir -p voice video_notes
'
```

Use the development container name when appropriate. On production set `GROUP_TRANSCRIPTION_ENABLED=true` in production.env. The release tool validates both directories and applies `deploy/compose.transcription.yaml`. In development pass `-f docker-compose.yml -f deploy/compose.transcription.yaml --profile telegram-local` to Docker Compose when using a local server. Use Compose and Engine with volume subpath support. Never mount the entire Bot API data volume on a worker. Token rotation requires checking both directories again and recreating workers.

The worker reads only those media directories, copies each input to private temporary storage and removes it after processing. The Bot API maintains its own files. Monitor that volume separately. Application and recovery dumps omit transient job rows. Settings are retained. Check delivery with a non-reply voice note and a round video in a test group before rollout.

## Roles and capacity

`app` runs BOT, handles menus, polling and administration, and holds a session advisory lock in the shared database. Each WORKER sends media directly to the same Bot API. ALL runs both roles in one JVM. Run only one BOT or ALL per database and token. Use PostgreSQL connections that preserve sessions for LISTEN and advisory locks.

| Setting | Compose default | Scope |
|---|---:|---|
| WORKER_REPLICAS | 1 | Containers |
| DOWNLOAD_WORKERS | 3 | Single jobs per replica |
| DOWNLOAD_PLAYLIST_WORKERS | 1 | Parent playlists per replica |
| DOWNLOAD_PLAYLIST_ITEM_PARALLELISM | 2 | Tracks per active playlist |
| DOWNLOAD_SOURCE_GROUP | default | Use the same group on all instances sharing an outbound IP |
| DOWNLOAD_CLUSTER_SINGLES | 0 | Cluster cap, 0 disables the cap |
| DOWNLOAD_CLUSTER_PLAYLISTS | 1 | Cluster cap, 0 disables the cap |
| WORKER_CPUS / WORKER_MEMORY | 0 | Docker limits per replica, 0 leaves each unset |
| DB_POOL_SIZE | 8 | Maximum pooled connections per JVM |

Use identical cluster limits across workers. A standalone JVM defaults to uncapped pools at cluster level. Set either local pool to zero to specialize a replica. Keep at least one slot for each supported workload across the deployment. The queue allows one processing job per user and one subtitle job globally. Reserve additional DB connections for LISTEN, polling, concurrent Telegram status edits and admin statistics.

With the local Bot API, AUTO uses a shared volume mounted at the same absolute path. Cloud uploads use multipart. A worker on another host must use MULTIPART unless it shares that filesystem. Set `TELEGRAM_FILE_TRANSFER_MODE` accordingly and provide private connectivity to PostgreSQL and the Bot API. Compose scaling here targets one Docker host. It does not provision remote servers.

## Queue notifications

Each worker replica listens on `jobs_ready` and a private cancellation channel. Each insert signals every replica once per pool with ready jobs. Each pool coalesces shared notifications and schedules one wakeup with 0–15 ms of random jitter. Local refills and fallback checks bypass the delay. A busy pool keeps at most one pending signal. Only free slots claim work. The claim returns a `hasMore` hint when another job of the same workload is due in the statement snapshot. This wakes the next local slot even if eligibility rules may still block that job. Completion prompts a refill when the hint was true or the pool received another external signal during claim or execution. PostgreSQL signals the other pool when it has pending work. Platform changes still reach all instances.

Each LISTEN connection is probed after 15 seconds of silence. Any notification or successful probe restarts the interval.

Notifications only prompt a claim. The database checks ownership, user limits, duplicate downloads, platform cooldowns and cluster caps at claim time. A replica may find no eligible job. Uncapped pools select with `FOR UPDATE SKIP LOCKED`, claim the job and return the refill hint in one SQL statement without an advisory lock. A capped pool takes its own transaction advisory lock only when work is due, then checks capacity in a separate statement. Never mix pre-V48 workers with this release because they use a different lock.

Partial unique indexes enforce one processing job per user, one subtitle job globally and one active single download per platform, cache key, output type and selected format. The index stores SHA-256 digests of the two unbounded text keys. Concurrent conflicts on these indexes roll back and retry in a fresh transaction, up to three attempts per wakeup. Other database failures follow normal worker error handling.

Workers check active leases in batches every 5 seconds while LISTEN is connected and every second during a detected disconnect. Cancellation notifications still take effect immediately. A missed notification can delay cancellation until the next check. Roughly every 15 seconds a renewal takes priority and checks ownership using `UPDATE ... RETURNING` for the 60-second lease. The independent local watchdog runs every second and cancels work after 45 seconds without a renewal.

Each worker checks for expired claims once at startup. Only the BOT or ALL instance holding the polling lock repeats this check every 10 seconds. The polling owner also handles queue position edits and recovery notices. While polling has no owner, expired jobs wait for a worker startup or the next check after polling resumes. Safe retries become eligible after 10 and 30 seconds, with three attempts total. Each replica checks both queues with one read-only query every 15–16.5 seconds and on reconnect. This covers lost notifications, delayed retries and expired cooldowns. Idle slots wait without individual polling timers. SIGTERM stops claims and allows 20 seconds for active work before interruption. Forced interruptions recover through lease expiry.

Delivery starts with a durable marker. Workers append each track result atomically and confirm delivered positions together with the delivery marker. Audio lookups prefer single downloads, then search indexed tracks from completed audio-message playlists. A lost acknowledgement, HTTP 408 or Telegram server error stops automatic replay. The HTTP client cannot replay sends. An explicit Telegram 429 allows one application retry after the shared cooldown and a fresh ownership check. Check the chat before manually retrying, especially for multi-message posts and partially sent playlists. Telegram cannot atomically commit an HTTP send with a PostgreSQL update. Cancellation cannot recall a request already accepted by Telegram.

Inspect health and ownership without selecting user content:

```sql
SELECT instance_id, role, version, now() - heartbeat AS age, listening, heap_bytes
FROM worker_instances ORDER BY heartbeat DESC;

SELECT id, workload_type, worker_id, attempts, lease_expires_at, delivery_pending
FROM download_jobs WHERE status = 'processing' ORDER BY started_at;

SELECT status, workload_type, count(*) FROM download_jobs GROUP BY 1, 2;
```

Check clock-independent database lease time, listener reconnect warnings, expired claims, PostgreSQL connections and free disk space. Compose checks that the readiness file is at most 15 seconds old. Every 3 seconds the process refreshes it if LISTEN is connected, BOT or ALL owns polling where required, and the main database pool is responsive. A successful instance heartbeat, lease check, recovery or queue poll counts for 10 seconds. A failed tracked query clears that result. Without a recent success, readiness runs `SELECT 1` through the main pool.

The dashboard lists worker slots and JVM heap usage. While the snapshot API is in use, the collector reads queue and instance data every 2 seconds and refreshes job outcomes and error counts from other instances every 10 seconds. After 15 seconds without a request these intervals increase to 10 and 60 seconds respectively. Queue history and error counters keep their 10-second persistence interval. The first request returns the cached snapshot and restores the faster cadence on the next tick. Offline instances age out of the view after ten minutes.

Before raising production limits, compare one and several replicas at the same total concurrency using representative downloads, playlists and subtitles. Measure queue wait, completion latency, throughput, peak memory, CPU, disk, database lock waits and rate limits. Cached sends to a stub only measure queue and delivery overhead.

## Source traffic

Set `DOWNLOAD_SOURCE_GROUP` per installation. All processes default to one group. PostgreSQL coordinates operation starts and concurrency within a group. YouTube allows three operations spaced at least 500 ms apart, VK three at 300 ms, Instagram and Threads two each at 1 s. Each adapter operation may issue several HTTP requests. Permits renew every 15 seconds and expire after 60 seconds if a process disappears.

HTTP 429 pauses the affected platform in that group for 30 seconds. Repeated limits after resumption increase this to two minutes and then five minutes. A single operation at a time is allowed until one succeeds. New menu lookups without a cached catalog report the temporary limit. Queued downloads wait unless a matching single-file receipt is available. In-flight jobs may still fail on the next source operation. Other groups and platforms can continue.
