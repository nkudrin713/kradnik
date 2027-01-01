import os
from pathlib import Path
import shutil
import tempfile
import unittest
from unittest.mock import patch

import deploy


class DeploymentTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.addCleanup(os.chdir, Path.cwd())
        source = Path(__file__).resolve().parent
        os.chdir(self.tmp.name)
        self.version = "v1.2.3"
        self.folder = Path("releases", self.version)
        self.folder.mkdir(parents=True)
        shutil.copy(source / "compose.yaml", self.folder)
        self.settings = Path("production.env")
        self.settings.write_text((source / "production.env.example").read_text())
        self.secrets = Path("secrets.env")
        self.hash = "$2b$12$" + "a" * 53
        self.secrets.write_text("".join(f"{k}='dummy'\n" for k in deploy.SECRETS if k != "ADMIN_PASSWORD_HASH")
                                + f"ADMIN_PASSWORD_HASH='{self.hash}'\n")
        self.secrets.chmod(0o600)
        (self.folder / "release.env").write_text(
            f"BOT_VERSION={self.version}\nSCHEMA_VERSION=44\nAPP_IMAGE=ghcr.io/nkudrin713/kradnik@sha256:" + "a" * 64 + "\n")

    def test_production_topology_and_secret_scopes(self):
        self.settings.write_text(self.settings.read_text().replace("REPLICAS=1", "REPLICAS=3")
                                 + "WORKER_MEMORY=768m\nWORKER_CPUS=1.5\n")
        with patch.dict(os.environ, {"ADMIN_PASSWORD_HASH": "unexpected", "WORKER_REPLICAS": "8"}):
            release = deploy.Release(self.version)
        services = release.model["services"]
        self.assertEqual(set(services), {"app", "worker", *deploy.INFRA})
        self.assertEqual(release.model["name"], "kradnik-prod")
        self.assertEqual(services["worker"]["scale"], 3)
        self.assertEqual(release.env["ADMIN_PASSWORD_HASH"], self.hash)
        # Compose escapes literal dollars when serializing its model for reuse.
        rendered = services["app"]["environment"]["ADMIN_PASSWORD_HASH"]
        self.assertEqual(rendered.replace("$$", "$"), self.hash)
        self.assertEqual(services["app"]["environment"]["ADMIN_COOKIE_SECURE"], "true")
        self.assertEqual(services["app"]["ports"][0]["host_ip"], "127.0.0.1")
        self.assertEqual(services["app"]["volumes"][-1]["source"], str(Path.cwd() / "backups"))
        for name, service in services.items():
            keys = service.get("environment", {}).keys()
            if name != "app":
                self.assertNotIn("ADMIN_PASSWORD_HASH", keys)
            if name != "telegram-bot-api":
                self.assertNotIn("TELEGRAM_API_HASH", keys)
            if name in deploy.INFRA:
                self.assertNotIn("TELEGRAM_BOT_TOKEN", keys)
        self.assertTrue(all(v["external"] for v in release.model["volumes"].values()))

    def test_group_media_is_scoped_to_worker_and_read_only(self):
        shutil.copy(Path(__file__).resolve().parent / "compose.transcription.yaml", self.folder)
        self.settings.write_text(self.settings.read_text().replace("GROUP_TRANSCRIPTION_ENABLED=false", "GROUP_TRANSCRIPTION_ENABLED=true"))
        self.secrets.write_text(self.secrets.read_text().replace("TELEGRAM_BOT_TOKEN='dummy'", "TELEGRAM_BOT_TOKEN='123:dummy'"))
        services = deploy.Release(self.version).model["services"]
        for name in ("app", "worker"):
            self.assertEqual(services[name]["environment"]["GROUP_TRANSCRIPTION_ENABLED"], "true")
        mounts = [m for m in services["worker"]["volumes"] if m["source"] == "telegram-bot-api-data"]
        self.assertEqual({m["volume"]["subpath"] for m in mounts}, {"123:dummy/voice", "123:dummy/video_notes"})
        self.assertTrue(all(m["read_only"] for m in mounts))
        self.assertFalse(any(m.get("source") == "telegram-bot-api-data" for m in services["app"]["volumes"]))

    def test_disabled_admin_needs_no_credentials(self):
        self.settings.write_text(self.settings.read_text().replace("true", "false").replace("ADMIN_USERNAME=admin", ""))
        self.secrets.write_text(self.secrets.read_text().replace(self.hash, ""))
        self.assertNotIn("ADMIN_PASSWORD_HASH", deploy.configuration(self.folder))

    def test_invalid_settings_fail_without_disclosing_secrets(self):
        initial = self.settings.read_text()
        for value in ("WORKER_REPLICAS=0", "ADMIN_ENABLED=yes", "ADMIN_COOKIE_SECURE=yes",
                      "ADMIN_USERNAME=admin\nINJECTED=true", "DB_POOL_SIZE=-1", "WORKER_MEMORY=1g\nX=true",
                      "ADMIN_PUBLIC_PORT=0", "APP_IMAGE=bad", "DOWNLOAD_WORKERS=0"):
            with self.subTest(value=value):
                key = value.split("=")[0]
                self.settings.write_text("".join(line + "\n" for line in initial.splitlines()
                                                 if not line.startswith(key + "=")) + value + "\n")
                with self.assertRaises(ValueError) as raised:
                    deploy.configuration(self.folder)
                self.assertNotIn(self.hash, str(raised.exception))
                self.assertNotIn("dummy", str(raised.exception))

    def test_invalid_hash_or_permissions_fail_closed(self):
        original = self.secrets.read_text()
        for bad in ("", "plaintext", self.hash.replace("12", "04")):
            self.secrets.write_text(original.replace(self.hash, bad))
            with self.assertRaisesRegex(ValueError, "ADMIN_PASSWORD_HASH"):
                deploy.configuration(self.folder)
        self.secrets.write_text(original)
        self.secrets.chmod(0o644)
        with self.assertRaisesRegex(ValueError, "Restrict"):
            deploy.configuration(self.folder)

    def test_release_cannot_override_host_settings(self):
        with (self.folder / "release.env").open("a") as manifest:
            manifest.write("POSTGRES_PASSWORD=unexpected\n")
        with self.assertRaisesRegex(ValueError, "Invalid"):
            deploy.configuration(self.folder)


class MigrationTest(unittest.TestCase):
    def setUp(self):
        from unittest.mock import Mock
        self.current = Mock(schema=44)
        self.current.compose.return_value = "bot\nworker\n"
        self.target = Mock(schema=45)
        self.target.preflight.return_value = "postgres"
        self.target.compose.return_value = ""
        recovery = patch("deploy.recovery")
        self.db = recovery.start()
        self.addCleanup(recovery.stop)
        self.db.schema.return_value = 44
        self.db.query.return_value = "0"
        docker = patch("deploy.sp.run")
        self.run = docker.start()
        self.addCleanup(docker.stop)
        self.run.return_value.returncode = 0

    def test_busy_queue_does_not_stop_services(self):
        self.db.query.return_value = "1"
        with self.assertRaisesRegex(ValueError, "Processing jobs"):
            deploy.deploy(self.target, self.current, False)
        self.current.compose.assert_not_called()
        self.target.apply.assert_not_called()

    def test_failed_drill_restarts_only_previously_running_containers(self):
        self.db.verify.side_effect = ValueError("bad dump")
        with self.assertRaisesRegex(ValueError, "bad dump"):
            deploy.deploy(self.target, self.current, False)
        self.run.assert_called_with(["docker", "start", "bot", "worker"], check=True)
        self.target.apply.assert_not_called()

    def test_job_claimed_during_shutdown_prevents_migration(self):
        self.db.query.side_effect = ["0", "1"]
        with self.assertRaisesRegex(ValueError, "Processing jobs"):
            deploy.deploy(self.target, self.current, False)
        self.run.assert_called_with(["docker", "start", "bot", "worker"], check=True)
        self.db.backup.assert_not_called()

    def test_first_deployment_never_restarts_legacy_app(self):
        self.db.schema.return_value = 42
        self.db.verify.side_effect = ValueError("bad dump")
        with self.assertRaisesRegex(ValueError, "bad dump"):
            deploy.deploy(self.target, None, False)
        self.assertEqual(self.run.call_count, 1)
        self.target.apply.assert_not_called()

    def test_migration_failure_never_restarts_previous_version(self):
        self.target.apply.side_effect = ValueError("health check failed")
        with self.assertRaisesRegex(ValueError, "health check failed"):
            deploy.deploy(self.target, self.current, False)
        self.target.compose.assert_called_once_with("stop", "app", "worker")
        self.current.apply.assert_not_called()
        self.assertEqual(self.run.call_count, 1)

    def test_failed_compatible_update_reapplies_previous_version(self):
        self.target.schema = 44
        self.target.apply.side_effect = ValueError("health check failed")
        with self.assertRaisesRegex(ValueError, "health check failed"):
            deploy.deploy(self.target, self.current, False)
        self.current.apply.assert_called_once_with("postgres")
        self.db.backup.assert_not_called()
