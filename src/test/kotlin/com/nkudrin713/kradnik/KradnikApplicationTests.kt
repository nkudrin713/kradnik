package com.nkudrin713.kradnik

import com.nkudrin713.kradnik.choice.DownloadChoiceSessionRepository
import com.nkudrin713.kradnik.process.ProcessRunner
import com.nkudrin713.kradnik.queue.DownloadJobRepository
import com.nkudrin713.kradnik.queue.worker.DownloadQueueWorker
import com.nkudrin713.kradnik.telegram.TelegramUserPreferenceRepository
import com.nkudrin713.kradnik.telegram.config.TelegramCommandsInitializer
import com.nkudrin713.kradnik.telegram.handler.TelegramPollingService
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.transaction.PlatformTransactionManager
import kotlin.test.assertTrue

@SpringBootTest(
    properties = [
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration,org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
        "telegram.bot.token=test-token",
        "download.worker.enabled=false",
    ],
)
class KradnikApplicationTests {
    @field:MockitoBean
    private lateinit var telegramPollingService: TelegramPollingService

    @field:MockitoBean
    private lateinit var telegramCommandsInitializer: TelegramCommandsInitializer

    @Test
    fun contextLoads(context: ApplicationContext) {
        assertTrue(context.getBeansOfType(DownloadQueueWorker::class.java).isEmpty())
    }

    @TestConfiguration
    class Mocks {
        @Bean
        fun downloadJobRepository(): DownloadJobRepository = mockk(relaxed = true)

        @Bean
        fun downloadChoiceSessionRepository(): DownloadChoiceSessionRepository = mockk(relaxed = true)

        @Bean
        fun telegramUserPreferenceRepository(): TelegramUserPreferenceRepository = mockk(relaxed = true)

        @Bean
        fun processRunner(): ProcessRunner = mockk(relaxed = true)

        @Bean
        fun jdbcTemplate(): JdbcTemplate = mockk(relaxed = true)

        @Bean
        fun platformTransactionManager(): PlatformTransactionManager = mockk(relaxed = true)
    }
}
