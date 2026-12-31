package com.nkudrin713.kradnik.source.ytdlp

import com.nkudrin713.kradnik.process.Command
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Timeout(15)
class CatalogProcessPoolTest {
    private val script = """
        import types, time, sys, os
        def main(args):
            if args[0] == 'hang': time.sleep(30)
            if args[0] == 'crash': os._exit(2)
            print(args[0])
            print('error', file=sys.stderr)
            sys.exit(1 if args[0] == 'fail' else 0)
        sys.modules['yt_dlp'] = types.SimpleNamespace(main=main)
    """.trimIndent() + "\n" + checkNotNull(javaClass.getResource("/catalog_worker.py")).readText()

    private fun command(value: String) = object : Command {
        override val executable = "yt-dlp"
        override val args = listOf(value)
        override val workingDir = null
        override val timeout = if (value == "hang") 200.milliseconds else 5.seconds
        override val maxCapturedStdoutChars = 16
    }

    @Test
    fun isolatesOutputAndRestartsAfterTimeoutOrCrash() = runBlocking {
        val pool = CatalogProcessPool("BOT", true, script)
        pool.start()
        try {
            val pair = listOf("video", "fail").map { async { checkNotNull(pool.run(command(it))) } }.awaitAll()
            assertEquals(listOf("video", "fail"), pair.map { it.stdout.trim() })
            assertEquals(listOf(0, 1), pair.map { it.exitCode })
            assertTrue(pair.all { it.stderr.trim() == "error" })
            assertTrue(checkNotNull(pool.run(command("x".repeat(100)))).stdoutTruncated)
            assertNull(pool.run(command("crash")))
            assertTrue(checkNotNull(pool.run(command("hang"))).timedOut)
            repeat(2) { assertEquals("новое", pool.run(command("новое"))?.stdout?.trim()) }
        } finally {
            pool.close()
        }
        assertNull(pool.run(command("closed")))
    }
}
