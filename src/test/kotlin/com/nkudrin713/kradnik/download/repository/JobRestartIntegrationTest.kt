package com.nkudrin713.kradnik.download.repository

import com.nkudrin713.kradnik.download.choice.DownloadChoiceSession
import com.nkudrin713.kradnik.download.domain.DownloadWorkloadType
import com.nkudrin713.kradnik.download.domain.JobRecipient
import com.nkudrin713.kradnik.download.service.CreateDownloadJobCommand
import com.nkudrin713.kradnik.download.service.DownloadJobService
import com.nkudrin713.kradnik.download.service.JobStore
import com.nkudrin713.kradnik.process.Command
import com.nkudrin713.kradnik.process.ProcessExecutionResult
import com.nkudrin713.kradnik.process.ProcessRunner
import com.nkudrin713.kradnik.ytdlp.YtDlpService
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.test.context.support.TestPropertySourceUtils
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

@Testcontainers(disabledWithoutDocker = true)
class JobRestartIntegrationTest {
    @Container
    val postgres = PostgreSQLContainer("postgres:17-alpine")

    private fun openContext() = AnnotationConfigApplicationContext().apply {
        TestPropertySourceUtils.addInlinedPropertiesToEnvironment(
            this,
            "spring.datasource.url=${postgres.jdbcUrl}",
            "spring.datasource.username=${postgres.username}",
            "spring.datasource.password=${postgres.password}",
            "spring.jpa.hibernate.ddl-auto=validate",
        )
        register(DownloadJobRepositoryTestApplication::class.java)
        refresh()
    }

    @Test
    fun legacyMenuAndQueuedJobKeepTheSameInvocationAcrossRestart(@TempDir directory: Path) {
        val options = DownloadChoiceOptionsJsonConverter().convertToEntityAttribute(
            """[{"key":"audio","label":"Audio","available":true,"approximateSize":false,"spec":{
                "originalUrl":"https://youtu.be/old?t=2","normalizedUrl":"https://youtu.be/old",
                "platform":"YOUTUBE","outputType":"AUDIO","cacheKey":"legacy:96",
                "presetName":"old-audio","formatSelector":"ba","extraArgs":["-x","--audio-quality","96K"]
            }}]""",
        )
        val session = DownloadChoiceSession(telegramUserId = 1, telegramChatId = 2, telegramMenuMessageId = 3, options = options)
        val plan = options.single().spec
        val id = openContext().use { context ->
            context.getBean(JpaDownloadChoiceSessionRepository::class.java).saveAndFlush(DownloadChoiceSessionEntity.from(session))
            val command = CreateDownloadJobCommand(recipient = JobRecipient(1, 2), spec = plan)
            assertNotNull(context.getBean(DownloadJobService::class.java).createJob(command)).id
        }

        openContext().use { context ->
            val menu = context.getBean(JpaDownloadChoiceSessionRepository::class.java).findById(session.token).orElseThrow()
            assertEquals(options, menu.options)
            val job = assertNotNull(context.getBean(JobStore::class.java).claimNext(DownloadWorkloadType.SINGLE))
            assertEquals(id, job.id)
            assertEquals(plan, job.spec)
            assertEquals("legacy:96", job.spec.cacheKey)

            val runner = object : ProcessRunner {
                override suspend fun run(command: Command): ProcessExecutionResult {
                    assertEquals("yt-dlp", command.executable)
                    assertEquals("ba", command.args.windowed(2).single { it.first() == "-f" }.last())
                    assertEquals(listOf("-x", "--audio-quality", "96K", "https://youtu.be/old?t=2"), command.args.takeLast(4))
                    val file = directory.resolve("track.mp3").apply { writeText("audio") }
                    return ProcessExecutionResult(false, 0, stdout = "KRADNIK_FILEPATH:\"$file\"")
                }
            }
            runBlocking { YtDlpService(runner).download(job.spec.source, directory) }
        }
    }
}
