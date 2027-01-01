"""Private recovery sets live outside the admin application's writable backup mount."""
from datetime import datetime, timezone
from pathlib import Path
import shutil
import subprocess as sp
import time

VERSION_SQL = ("SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL "
               "ORDER BY installed_rank DESC LIMIT 1")


def query(pg, sql):
    return sp.check_output(["docker", "exec", pg, "psql", "-XAt", "-v", "ON_ERROR_STOP=1",
                            "-U", "kradnik", "-d", "kradnik_prod", "-c", sql], text=True).strip()


def schema(pg):
    return int(query(pg, VERSION_SQL))


def backup(pg, current):
    dest = Path("recovery") / datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    dest.mkdir(mode=0o700, parents=True)
    (dest / "INCOMPLETE").touch()
    for name in ("production.env", "secrets.env"):
        shutil.copyfile(name, dest / name)
    if current:
        shutil.copytree(current.folder, dest / current.folder.name)
    else:
        for name in (".env", "docker-compose.yml"):
            shutil.copyfile(name, dest / name)
    (dest / "schema").write_text(str(schema(pg)))
    with (dest / "database.dump").open("wb") as dump:
        sp.run(["docker", "exec", pg, "pg_dump", "--exclude-table-data=public.transcription_jobs", "-U", "kradnik", "-Fc", "kradnik_prod"], stdout=dump, check=True)
    with (dest / "globals.sql").open("wb") as roles:
        sp.run(["docker", "exec", pg, "pg_dumpall", "-U", "kradnik", "--globals-only"], stdout=roles, check=True)
    files = sorted(p.relative_to(dest) for p in dest.rglob("*") if p.is_file() and p.name != "INCOMPLETE")
    with (dest / "SHA256SUMS").open("wb") as sums:
        sp.run(["sha256sum", *files], cwd=dest, check=True, stdout=sums)
    (dest / "INCOMPLETE").unlink()
    print(f"Private recovery set: {dest}", flush=True)
    return dest


def verify(dest):
    if (dest / "INCOMPLETE").exists():
        raise ValueError("Incomplete recovery set")
    sp.run(["sha256sum", "--check", "--strict", "--quiet", "SHA256SUMS"], cwd=dest, check=True)
    expected = int((dest / "schema").read_text())
    pg = sp.check_output(["docker", "run", "--rm", "-d", "--network=none",
                          "-e", "POSTGRES_HOST_AUTH_METHOD=trust", "-e", "POSTGRES_USER=kradnik",
                          "-e", "POSTGRES_DB=kradnik_prod", "postgres:17-alpine"], text=True).strip()
    try:
        for _ in range(60):
            if sp.run(["docker", "exec", pg, "pg_isready", "-h", "127.0.0.1", "-U", "kradnik", "-d", "kradnik_prod"],
                      stdout=sp.DEVNULL).returncode == 0:
                break
            time.sleep(1)
        else:
            raise ValueError("Restore database startup timed out")
        with (dest / "database.dump").open("rb") as dump:
            sp.run(["docker", "exec", "-i", pg, "pg_restore", "-U", "kradnik", "-d", "kradnik_prod",
                    "--exit-on-error", "--no-acl", "--no-owner"], stdin=dump, check=True)
        if schema(pg) != expected:
            raise ValueError("Restored schema mismatch")
        print(f"Restore verified: V{expected}", flush=True)
    finally:
        sp.run(["docker", "stop", pg], check=True, stdout=sp.DEVNULL)
