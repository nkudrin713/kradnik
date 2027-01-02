# Documentation

When changing project features, behavior, configuration, or architecture, review `README.md` and relevant diagrams.

Update documentation in the same change whenever it would otherwise become inaccurate or incomplete.

Avoid unrelated documentation changes.

`README.md` must stay simple and concise enough to convey the essence of the project without unnecessary details.

# Verification

On macOS, run the full `./gradlew check bootJar` outside the Codex sandbox with approval. The sandbox can block process inspection in `ProcessRunnerTest` and `CatalogProcessPoolTest` (`ProcessHandleImpl`). Keep these tests enabled.

Wait for the previous Gradle test run to finish before retrying in the same checkout. Concurrent runs can overwrite each other's files in `build/test-results`.

The production Telegram Bot API runs on linux/amd64. Application deployments update only app and workers. Follow the separate Bot API upgrade procedure in `SCALING.md` and verify the running binary with `docker exec kradnik-prod-telegram-bot-api telegram-bot-api --version`.
