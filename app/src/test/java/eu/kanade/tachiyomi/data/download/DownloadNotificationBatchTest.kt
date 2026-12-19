package eu.kanade.tachiyomi.data.download

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class DownloadNotificationBatchTest {

    private var clock = 0L
    private val batch = DownloadNotificationBatch(minUpdateIntervalMs = 500, now = { clock })

    @Test
    fun `position counts finished items and what is left`() {
        batch.position("a", remaining = 3) shouldBe (1 to 3)
        batch.position("a", remaining = 3) shouldBe (1 to 3)
        batch.position("b", remaining = 2) shouldBe (2 to 3)
        batch.position("c", remaining = 1) shouldBe (3 to 3)
    }

    @Test
    fun `updates are limited to two a second`() {
        clock = 1_000
        batch.shouldPost() shouldBe true
        clock = 1_200
        batch.shouldPost() shouldBe false
        batch.shouldPost(force = true) shouldBe true
        clock = 1_800
        batch.shouldPost() shouldBe true
    }

    @Test
    fun `failures are counted once per item`() {
        batch.position("a", 2)
        batch.position("b", 1)
        batch.fail("b") shouldBe 1
        batch.fail("b") shouldBe 1
        batch.fail(null) shouldBe 2
        batch.succeededCount shouldBe 1
    }

    @Test
    fun `a reset starts a new run`() {
        batch.position("a", 1)
        batch.fail("a")
        batch.isNew shouldBe false
        batch.reset()
        batch.isNew shouldBe true
        batch.succeededCount shouldBe 0
        batch.failedCount shouldBe 0
    }
}
