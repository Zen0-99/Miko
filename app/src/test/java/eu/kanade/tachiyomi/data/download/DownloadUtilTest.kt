package eu.kanade.tachiyomi.data.download

import com.hippo.unifile.UniFile
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import java.io.IOException

class DownloadUtilTest {

    @Test
    fun `a failed attempt is retried after a growing wait`() = runTest {
        var attempts = 0
        val result = retryDownload {
            attempts++
            if (attempts < 3) throw IOException("flaky")
            "text"
        }
        result shouldBe "text"
        attempts shouldBe 3
        currentTime shouldBe 6_000 // 2 s + 4 s
    }

    @Test
    fun `the last failure reaches the caller`() = runTest {
        var attempts = 0
        val error = shouldThrow<IOException> {
            retryDownload<Unit> { throw IOException("attempt ${++attempts}") }
        }
        error.message shouldBe "attempt 3"
    }

    @Test
    fun `a timeout inside the source counts as a failed attempt`() = runTest {
        var attempts = 0
        val result = retryDownload {
            if (++attempts == 1) withTimeout(10) { awaitCancellation() }
            "text"
        }
        result shouldBe "text"
        attempts shouldBe 2
    }

    @Test
    fun `a cancelled download is not retried`() = runTest {
        var attempts = 0
        val job = launch {
            retryDownload<Unit> {
                attempts++
                awaitCancellation()
            }
        }
        runCurrent()
        job.cancelAndJoin()
        attempts shouldBe 1
    }

    @Test
    fun `a failed rename is an error`() {
        val file = mockk<UniFile> { every { renameTo(any()) } returns false }
        shouldThrow<IOException> { file.renameOrThrow("Chapter 1.txt") }
    }
}
