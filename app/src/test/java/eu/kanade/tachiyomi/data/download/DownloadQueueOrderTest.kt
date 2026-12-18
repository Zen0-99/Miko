package eu.kanade.tachiyomi.data.download

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class DownloadQueueOrderTest {

    private fun merge(queue: List<Long>, visible: List<Long>) = mergeQueueOrder(queue, visible) { it }

    @Test
    fun `a full list replaces the order`() {
        merge(listOf(1, 2, 3), listOf(3, 1, 2)) shouldBe listOf<Long>(3, 1, 2)
    }

    @Test
    fun `items hidden by the search keep their place`() {
        merge(listOf(1, 2, 3, 4, 5), listOf(4, 2)) shouldBe listOf<Long>(1, 4, 3, 2, 5)
    }

    @Test
    fun `items that finished meanwhile do not come back`() {
        merge(listOf(2, 3), listOf(3, 1, 2)) shouldBe listOf<Long>(3, 2)
    }
}
