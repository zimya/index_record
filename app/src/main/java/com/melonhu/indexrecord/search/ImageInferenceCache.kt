package com.melonhu.indexrecord.search

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/** Share the in-flight result as well as recent successes, never a transient failure. */
internal class ImageInferenceCache<T : Any>(private val capacity: Int) {
    private class Entry<T>(val deferred: CompletableDeferred<T?>, @Volatile var value: T? = null)

    private val recent = LinkedHashMap<String, Entry<T>>(capacity, 0.75f, true)

    fun getIfCompleted(key: String): T? = synchronized(recent) { recent[key]?.value }

    suspend fun getOrCompute(key: String, compute: suspend () -> T?): T? {
        while (true) {
            val entry = Entry<T>(CompletableDeferred())
            val existing = synchronized(recent) {
                recent[key] ?: run {
                    recent[key] = entry
                    if (recent.size > capacity) recent.remove(recent.keys.first())
                    null
                }
            }
            if (existing != null) {
                try {
                    return existing.deferred.await()
                } catch (ce: CancellationException) {
                    if (!currentCoroutineContext().isActive) throw ce
                    continue
                }
            }
            var result: T? = null
            try {
                result = compute()
                entry.value = result
                entry.deferred.complete(result)
                return result
            } catch (error: Throwable) {
                synchronized(recent) { recent.remove(key, entry) }
                entry.deferred.completeExceptionally(error)
                throw error
            } finally {
                if (result == null) synchronized(recent) { recent.remove(key, entry) }
            }
        }
    }

    fun clear() = synchronized(recent) { recent.clear() }
}
