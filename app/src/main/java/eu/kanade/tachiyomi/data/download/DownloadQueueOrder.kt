package eu.kanade.tachiyomi.data.download

/**
 * Applies the order of [visible] to [queue] without touching anything else.
 *
 * The queue screen can be filtered, so the list it hands back may be only
 * part of the queue: items missing from [visible] keep their position, and
 * items that left the queue in the meantime are ignored.
 */
internal fun <T> mergeQueueOrder(queue: List<T>, visible: List<T>, key: (T) -> Long): List<T> {
    val queued = queue.associateBy(key)
    val reordered = visible.mapNotNull { queued[key(it)] }.distinctBy(key)
    val reorderedKeys = reordered.mapTo(mutableSetOf(), key)
    val next = reordered.iterator()
    return queue.map { if (key(it) in reorderedKeys) next.next() else it }
}
