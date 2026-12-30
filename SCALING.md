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
3. Flyway V43 migrates the queue. V44 adds runtime, pending-menu and throttle tables. V45 adds source limits and expiring permits. Verify app and worker health, the migration version, image digest and restart counts. Confirm one poller is active. Archive the legacy Compose and .env securely to prevent accidental reuse.

Never start the legacy binary against the distributed queue. It resets active jobs and deletes numeric workspaces. The first upgrade and schema changes block automatic rollback. If migration fails, keep the service stopped and inspect the schema before a forward fix. Restoring a database can lose newer data or replay sends. Reconcile every job and Telegram delivery since the snapshot.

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

## Failure handling

Workers check ownership in batches every second and renew a 60-second lease every 15 seconds. After 45 seconds without a renewal the local watchdog cancels work. Expired claims are checked every 10 seconds. Safe retries become eligible after 10 and 30 seconds, with three attempts total. The 15-second idle poll with jitter covers missed notifications. SIGTERM stops claims and allows 20 seconds for active work before interruption. Forced interruptions recover through lease expiry.

Delivery starts with a durable marker. Completed playlist batches are checkpointed with their positions. A lost acknowledgement stops automatic replay. Check the chat before manually retrying, especially for multi-message posts and partially sent playlists. Telegram cannot atomically commit an HTTP send with a PostgreSQL update. Cancellation cannot recall a request already accepted by Telegram.

Inspect health and ownership without selecting user content:

```sql
SELECT instance_id, role, version, now() - heartbeat AS age, listening, heap_bytes
FROM worker_instances ORDER BY heartbeat DESC;

SELECT id, workload_type, worker_id, attempts, lease_expires_at, delivery_pending
FROM download_jobs WHERE status = 'processing' ORDER BY started_at;

SELECT status, workload_type, count(*) FROM download_jobs GROUP BY 1, 2;
```

Check clock-independent database lease time, listener reconnect warnings, expired claims, PostgreSQL connections and free disk space. The Compose health probe checks a recent readiness heartbeat. The dashboard lists worker slots and JVM heap usage. Offline instances age out of the view after ten minutes.

Before raising production limits, compare one and several replicas at the same total concurrency using representative downloads, playlists and subtitles. Measure queue wait, completion latency, throughput, peak memory, CPU, disk, database lock waits and rate limits. Cached sends to a stub only measure queue and delivery overhead.

## Source traffic

Set `DOWNLOAD_SOURCE_GROUP` per installation. All processes default to one group. PostgreSQL coordinates operation starts and concurrency within a group. YouTube allows three operations spaced at least 500 ms apart, VK three at 300 ms, Instagram and Threads two each at 1 s. Each adapter operation may issue several HTTP requests. Permits renew every 15 seconds and expire after 60 seconds if a process disappears.

HTTP 429 pauses the affected platform in that group for 30 seconds. Repeated limits after resumption increase this to two minutes and then five minutes. A single operation at a time is allowed until one succeeds. New menu lookups without a cached catalog report the temporary limit. Queued downloads wait unless a matching single-file receipt is available. In-flight jobs may still fail on the next source operation. Other groups and platforms can continue.
