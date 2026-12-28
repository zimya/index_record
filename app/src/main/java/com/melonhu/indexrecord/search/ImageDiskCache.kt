package com.melonhu.indexrecord.search

import java.io.File

/** Keep LRU order and byte counts in memory. Only startup enumerates the cache directory. */
internal class ImageDiskCache(directory: File) {
    private val entries = LinkedHashMap<File, Long>()
    // Content hashes are recorded while streaming. Older files can still reuse their URL key.
    private val contentIds = HashMap<File, String>()
    private val readers = HashMap<File, Int>()
    private val deleteOnRelease = HashSet<File>()

    @Volatile
    var generation = 0L
        private set

    @Volatile
    var sizeBytes = 0L
        private set

    init {
        directory.mkdirs()
        val files = directory.listFiles().orEmpty()
        files.forEach { if (it.name.endsWith(".img.tmp")) it.delete() }
        files.filter { it.name.endsWith(".img") && it.isFile }
            .map { it to it.lastModified() }
            .sortedBy { it.second }
            .forEach { (file, _) -> track(file, file.length()) }
    }

    private fun track(file: File, length: Long) {
        val prev = entries.remove(file) ?: 0L
        val next = if (length > 0) {
            entries[file] = length
            length
        } else {
            contentIds.remove(file)
            0L
        }
        sizeBytes += next - prev
    }

    @Synchronized
    fun acquireIfPresent(file: File): Boolean {
        val length = file.length()
        track(file, length)
        if (length <= 0 || file in deleteOnRelease) return false
        readers[file] = (readers[file] ?: 0) + 1
        file.setLastModified(System.currentTimeMillis())
        return true
    }

    @Synchronized
    fun acquire(file: File): Boolean {
        readers[file] = (readers[file] ?: 0) + 1
        // Android may reclaim cache files even while the application is running.
        val length = file.length()
        track(file, length)
        if (length > 0) file.setLastModified(System.currentTimeMillis())
        return length > 0 && file !in deleteOnRelease
    }

    @Synchronized
    fun contentId(file: File) = contentIds[file] ?: file.name

    // Clear and the final rename must be serialized. A fresh request for the same
    // URL can still replace an old file pinned by another reader.
    @Synchronized
    fun publish(tmp: File, file: File, expected: Long, limit: Long, contentId: String): Boolean {
        if (expected != generation) {
            tmp.delete()
            return false
        }
        if (!tmp.renameTo(file)) throw java.io.IOException("Cannot publish image")
        published(file, limit, contentId)
        return true
    }

    @Synchronized
    fun invalidate(file: File, expected: Long, expectedId: String) {
        if (generation != expected || contentId(file) != expectedId) return
        if (file in readers) deleteOnRelease.add(file)
        else if (file.delete() || !file.exists()) track(file, 0L)
    }

    @Synchronized
    fun published(file: File, limit: Long, contentId: String = file.name) {
        deleteOnRelease.remove(file)
        contentIds[file] = contentId
        track(file, file.length())
        trim(limit)
    }

    @Synchronized
    fun release(file: File, limit: Long) {
        val count = readers.getValue(file)
        if (count == 1) {
            readers.remove(file)
            if (deleteOnRelease.remove(file) && (file.delete() || !file.exists())) track(file, 0L)
        } else {
            readers[file] = count - 1
        }
        trim(limit)
    }

    @Synchronized
    fun trim(limit: Long): Long {
        if (limit <= 0 || sizeBytes <= limit) return 0L
        return evictUntil(limit)
    }

    @Synchronized
    fun clear(): Long {
        generation++
        deleteOnRelease.addAll(readers.keys)
        return evictUntil(0L)
    }

    private fun evictUntil(targetBytes: Long): Long {
        val before = sizeBytes
        val iterator = entries.iterator()
        while (sizeBytes > targetBytes && iterator.hasNext()) {
            val (file, length) = iterator.next()
            if (file in readers) continue
            if (file.delete() || !file.exists()) {
                sizeBytes -= length
                contentIds.remove(file)
                iterator.remove()
            }
        }
        return before - sizeBytes
    }
}
