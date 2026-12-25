package com.melonhu.indexrecord.search

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * Keep a bounded window of work. Refill it before it drains so that HTTP retries
 * never act as a barrier for unrelated images. Only the scheduler owns inFlight.
 */
internal suspend fun runImagePipeline(
    window: Int,
    allowed: () -> Boolean,
    pending: (Int) -> List<PendingImageTask>,
    process: suspend (List<PendingImageTask>) -> Unit
) = coroutineScope {
    val inFlight = HashSet<Long>()
    val finished = Channel<List<PendingImageTask>>(window)
    while (allowed()) {
        val next = pending(window).filterNot { it.imageId in inFlight }
            .take(window - inFlight.size)
        for (group in next.groupBy { it.imageUrl }.values) {
            group.forEach { inFlight.add(it.imageId) }
            launch {
                try {
                    if (allowed()) process(group)
                } finally {
                    finished.trySend(group)
                }
            }
        }
        if (inFlight.isEmpty()) break
        do {
            for (task in finished.receive()) inFlight.remove(task.imageId)
        } while (inFlight.size > window * 2 / 3 && allowed())
    }
}
