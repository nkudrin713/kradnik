#!/usr/bin/env python3
"""Run from the installation directory. Never source an env file or print its contents."""
import argparse
import fcntl
import json
import os
from pathlib import Path
import re
import shutil
import subprocess as sp
import sys

import recovery

VERSION = r"v[0-9]+\.[0-9]+\.[0-9]+"
IMAGE = r"ghcr.io/nkudrin713/kradnik@sha256:[0-9a-f]{64}"
INFRA = ("postgres", "telegram-bot-api", "youtube-pot-provider")
SECRETS = {"POSTGRES_PASSWORD", "TELEGRAM_BOT_TOKEN", "TELEGRAM_FILE_STORAGE_CHAT_ID",
           "TELEGRAM_API_ID", "TELEGRAM_API_HASH", "ADMIN_PASSWORD_HASH"}
COUNTS = {"DOWNLOAD_WORKERS", "DOWNLOAD_PLAYLIST_WORKERS", "DOWNLOAD_PLAYLIST_ITEM_PARALLELISM", "WORKER_REPLICAS"}
OPTIONS = {"DOWNLOAD_CLUSTER_SINGLES", "DOWNLOAD_CLUSTER_PLAYLISTS", "WORKER_CPUS", "WORKER_MEMORY", "DB_POOL_SIZE"}
SETTINGS = COUNTS | OPTIONS | {"GROUP_TRANSCRIPTION_ENABLED", "DOWNLOAD_SOURCE_GROUP", "ADMIN_ENABLED", "ADMIN_COOKIE_SECURE", "ADMIN_USERNAME"}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def read_settings(path, keys):
    values = {}
    for number, line in enumerate(path.read_text().splitlines(), 1):
        if not line.strip() or line.startswith("#"):
            continue
        key, sep, value = line.partition("=")
        require(sep and key in keys and key not in values, f"Invalid or duplicate setting at {path}:{number}")
        if value.startswith("'"):
            require(len(value) >= 2 and value.endswith("'"), f"Invalid quoting at {path}:{number}")
            value = value[1:-1]
        values[key] = value
    return values


def configuration(folder):
    secrets = Path("secrets.env")
    require(secrets.stat().st_mode & 0o077 == 0, "Restrict secrets.env to its owner")
    env = read_settings(secrets, SECRETS) | read_settings(Path("production.env"), SETTINGS)
    env.update(read_settings(folder / "release.env", {"APP_IMAGE", "BOT_VERSION", "SCHEMA_VERSION"}))

    def check(key, pattern):
        require(re.fullmatch(pattern, env.get(key, "")), f"Missing or invalid {key}")

    if "DOWNLOAD_SOURCE_GROUP" in env:
        check("DOWNLOAD_SOURCE_GROUP", r"[a-zA-Z0-9_.-]{1,64}")
    check("BOT_VERSION", VERSION)
    require(env["BOT_VERSION"] == folder.name, "Release folder/version mismatch")
    check("APP_IMAGE", IMAGE)
    check("SCHEMA_VERSION", "[1-9][0-9]*")
    for key in COUNTS | (OPTIONS & env.keys()):
        pattern = {"WORKER_CPUS": r"[0-9]+(\.[0-9]+)?", "WORKER_MEMORY": "[0-9]+[kKmMgG]?"}.get(key)
        check(key, pattern or ("[0-9]+" if key.startswith("DOWNLOAD_CLUSTER_") else "[1-9][0-9]*"))
    for key in SECRETS - {"ADMIN_PASSWORD_HASH"}:
        check(key, r"\S+")
    if "GROUP_TRANSCRIPTION_ENABLED" in env:
        check("GROUP_TRANSCRIPTION_ENABLED", "true|false")
        if env["GROUP_TRANSCRIPTION_ENABLED"] == "true":
            check("TELEGRAM_BOT_TOKEN", r"[0-9]+:[A-Za-z0-9_-]+")
    check("ADMIN_ENABLED", "true|false")
    check("ADMIN_COOKIE_SECURE", "true|false")
    if env["ADMIN_ENABLED"] == "true":
        check("ADMIN_USERNAME", "[a-zA-Z0-9_.@-]+")
        check("ADMIN_PASSWORD_HASH", r"\$2[aby]\$1[0-4]\$[./A-Za-z0-9]{53}")
    else:
        env.pop("ADMIN_PASSWORD_HASH", None)
    return env


def output(*args):
    return sp.check_output(args, text=True).strip()


class Release:
    def __init__(self, version):
        require(re.fullmatch(VERSION, version), "Expected vMAJOR.MINOR.PATCH")
        self.folder = Path("releases") / version
        self.env = configuration(self.folder)
        self.schema = int(self.env["SCHEMA_VERSION"])
        self.image = self.env["APP_IMAGE"]
        self.replicas = int(self.env["WORKER_REPLICAS"])
        self.model = json.loads(self.compose("config", "--format", "json", capture=True))

    def compose(self, *args, capture=False):
        base = ["docker", "compose", "--env-file", "/dev/null", "-f", self.folder / "compose.yaml"]
        if self.env.get("GROUP_TRANSCRIPTION_ENABLED") == "true" and (self.folder / "compose.transcription.yaml").exists():
            base.extend(["-f", self.folder / "compose.transcription.yaml"])
        env = {k: os.environ[k] for k in ("PATH", "HOME", "DOCKER_CONFIG") if k in os.environ}
        return sp.run([*base, *args], env=env | self.env, check=True, text=True,
                      stdout=sp.PIPE if capture else None).stdout

    def containers(self, service):
        return self.compose("ps", "-aq", service, capture=True).split()

    def verify(self, service, count=1, image=None):
        ids = self.containers(service)
        require(len(ids) == count, f"Unexpected replica count for {service}")
        for cid in ids:
            state = output("docker", "inspect", "-f", "{{.State.Health.Status}} {{.RestartCount}} {{.Config.Image}}", cid)
            health, restarts, ref = state.split()
            require(health == "healthy", f"{service} is unhealthy")
            if image:
                require(ref == image and restarts == "0", f"{service} restarted or runs the wrong image")

    def preflight(self):
        require(Path("backups").is_dir(), "Missing backups directory")
        require(shutil.disk_usage(".").free >= 1024**3, "Less than 1 GiB free")
        for volume in self.model["volumes"].values():
            output("docker", "volume", "inspect", volume["name"])
        for service in INFRA:
            self.verify(service)
        if self.env.get("GROUP_TRANSCRIPTION_ENABLED") == "true" and self.schema >= 51:
            require((self.folder / "compose.transcription.yaml").is_file(), "Missing worker media mounts")
            # Pass the directory name on stdin. Never echo a token-bearing path in deployment logs.
            check = ('read -r bot && cd /var/lib/telegram-bot-api && test ! -L "$bot" && '
                     'cd "$bot" && test ! -L voice && test ! -L video_notes && '
                     'test -d voice && test -d video_notes')
            result = sp.run(["docker", "exec", "-i", self.containers("telegram-bot-api")[0], "sh", "-c", check],
                            input=self.env["TELEGRAM_BOT_TOKEN"] + "\n", text=True, stderr=sp.DEVNULL)
            require(result.returncode == 0, "Prepare the Bot API media directories before enabling transcription")
        return self.containers("postgres")[0]

    def apply(self, postgres, scale=None):
        args = ["up", "-d", "--no-deps", "--wait", "--wait-timeout", "150", "--pull", "never"]
        if scale:
            self.compose(*args, "--scale", f"worker={scale}", "worker")
        else:
            self.compose(*args, "app", "worker")
        self.verify("app", image=self.image)
        self.verify("worker", scale or self.replicas, self.image)
        require(recovery.schema(postgres) == self.schema, "Unexpected Flyway version")


def link(name, release):
    tmp = Path(f".{name}.{os.getpid()}")
    tmp.symlink_to(release.folder)
    tmp.replace(name)


def prepare_migration(pg, current, schema):
    def check_idle():
        require(recovery.query(pg, "SELECT count(*) FROM download_jobs WHERE status='processing'") == "0",
                "Processing jobs remain. Reconcile before migration.")

    check_idle()
    running = current.compose("ps", "--status", "running", "-q", "app", "worker", capture=True).split() if current else []
    try:
        if current:
            current.compose("stop", "app", "worker")
            check_idle()  # A worker may have claimed a job between the first check and SIGTERM.
        recovery.verify(recovery.backup(pg, current))
    except (OSError, ValueError, sp.CalledProcessError):
        # No target process has started yet. Preserve temporary scaling and the old configuration.
        if running and current.schema == schema and recovery.schema(pg) == schema:
            sp.run(["docker", "start", *running], check=True)
        raise


def deploy(target, current, rollback):
    pg = target.preflight()
    schema = recovery.schema(pg)
    require(schema <= target.schema, "Schema downgrade refused")
    if rollback:
        require(current and schema == current.schema == target.schema, "Incompatible rollback")
    if not current:
        require(not target.compose("ps", "-q", "app", "worker", capture=True).strip(),
                "Stop the legacy application before the first deployment")
    if sp.run(["docker", "image", "inspect", target.image], stdout=sp.DEVNULL, stderr=sp.DEVNULL).returncode:
        sp.run(["docker", "pull", target.image], check=True)
    if schema < target.schema or not current:
        prepare_migration(pg, current, schema)
    try:
        target.apply(pg)
    except (sp.CalledProcessError, ValueError):
        if current and schema == current.schema == target.schema and recovery.schema(pg) == schema:
            print("Reapplying current release", file=sys.stderr)
            current.apply(pg)
        else:
            target.compose("stop", "app", "worker")
            print("Automatic rollback blocked. Inspect migrations before retrying.", file=sys.stderr)
        raise
    if current and current.folder != target.folder:
        link("previous", current)
    link("current", target)
    print(f"Healthy: {target.folder.name}, Flyway V{target.schema}")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=("deploy", "rollback", "scale", "status", "check", "backup", "verify-backup"))
    parser.add_argument("value", nargs="?")
    args = parser.parse_args()
    action, value = args.action, args.value
    require(bool(value) == (action in ("deploy", "scale", "check", "verify-backup")), "Invalid arguments")
    os.umask(0o077)
    with open("deploy.lock", "a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        if action == "verify-backup":
            return recovery.verify(Path(value))
        if action == "check":
            Release(value)
            return
        current = Release(Path("current").resolve(strict=True).name) if Path("current").is_symlink() else None
        if action in ("deploy", "rollback"):
            version = value or Path("previous").resolve(strict=True).name
            return deploy(Release(version), current, action == "rollback")
        require(current, "No active release")
        if action == "status":
            current.compose("ps", "-a")
        elif action == "backup":
            recovery.backup(current.containers("postgres")[0], current)
        else:
            require(re.fullmatch("[1-9][0-9]*", value), "Invalid worker count")
            pg = current.preflight()
            require(recovery.schema(pg) == current.schema, "Schema mismatch")
            current.apply(pg, int(value))


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, sp.CalledProcessError) as error:
        sys.exit(str(error))
