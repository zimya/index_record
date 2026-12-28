package com.melonhu.indexrecord.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ImageCacheTrimTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Test
    fun unlimitedLimitDeletesNothing() {
        val dir = tempFolder.newFolder("cache")
        val f1 = writeImg(dir, "a.img", 100, 1000L)
        val f2 = writeImg(dir, "b.img", 100, 2000L)

        val freed = ImageDiskCache(dir).trim(0L)
        assertEquals(0L, freed)
        assertTrue(f1.exists())
        assertTrue(f2.exists())
    }

    @Test
    fun trimsOldestFilesAndPreservesProtectedFile() {
        val dir = tempFolder.newFolder("cache2")
        val oldest = writeImg(dir, "1.img", 60, 1000L)
        val protectedOld = writeImg(dir, "2.img", 60, 2000L)
        val middle = writeImg(dir, "3.img", 60, 3000L)
        val newest = writeImg(dir, "4.img", 60, 4000L)

        val cache = ImageDiskCache(dir)
        assertTrue(cache.acquire(protectedOld))
        val freed = cache.trim(120L)
        cache.release(protectedOld, 120L)
        assertEquals(120L, cache.sizeBytes)
        assertEquals(120L, freed)
        assertFalse(oldest.exists())
        assertTrue(protectedOld.exists())
        assertFalse(middle.exists())
        assertTrue(newest.exists())
    }

    @Test
    fun publicationTracksBytesAndClearWaitsForTheLastReader() {
        val dir = tempFolder.newFolder("active")
        val old = writeImg(dir, "old.img", 20, 1L)
        val tmp = writeImg(dir, "orphan.img.tmp", 50, 2L)
        val cache = ImageDiskCache(dir)
        assertFalse(tmp.exists())
        val image = File(dir, "new.img")
        assertFalse(cache.acquire(image))
        image.writeBytes(ByteArray(80))
        cache.published(image, 80, "identical bytes")
        assertEquals("identical bytes", cache.contentId(image))
        assertFalse(old.exists())
        assertTrue(cache.acquire(image))
        assertEquals(80L, cache.sizeBytes)
        cache.clear()
        cache.release(image, 80)
        assertTrue(image.exists())
        cache.release(image, 80)
        assertFalse(image.exists())
        assertEquals(image.name, cache.contentId(image))
        assertEquals(0L, cache.sizeBytes)
    }

    @Test
    fun externalEvictionDoesNotDoubleCountRedownload() {
        val dir = tempFolder.newFolder("reclaimed")
        val image = writeImg(dir, "a.img", 100, 1L)
        val cache = ImageDiskCache(dir)
        image.delete()
        assertFalse(cache.acquire(image))
        assertEquals(0L, cache.sizeBytes)
        image.writeBytes(ByteArray(50))
        cache.published(image, 0)
        cache.release(image, 0)
        assertEquals(50L, cache.sizeBytes)
    }

    @Test
    fun acquireIfPresentPinsHitsWithoutLeakingMisses() {
        val dir = tempFolder.newFolder("fastpath")
        val present = writeImg(dir, "hit.img", 60, 1L)
        val missing = File(dir, "miss.img")
        val cache = ImageDiskCache(dir)

        assertFalse(cache.acquireIfPresent(missing))
        assertTrue(cache.acquireIfPresent(present))
        cache.clear()
        assertTrue(present.exists())
        cache.release(present, 0L)
        assertFalse(present.exists())
        assertEquals(0L, cache.sizeBytes)
    }

    @Test
    fun publishedClearsStaleDeleteOnReleaseTombstoneFromEarlierClear() {
        val dir = tempFolder.newFolder("tombstone")
        val target = File(dir, "fresh.img")
        val cache = ImageDiskCache(dir)
        assertFalse(cache.acquire(target))
        cache.clear()
        target.writeBytes(ByteArray(42))
        cache.published(target, 0L, "fresh-hash")
        cache.release(target, 0L)
        assertTrue(target.exists())
        assertEquals(42L, cache.sizeBytes)
    }

    @Test
    fun lateDownloadCannotPublishAfterClearButNewRequestCan() {
        val dir = tempFolder.newFolder()
        val cache = ImageDiskCache(dir)
        val target = File(dir, "photo.img")
        val before = cache.generation
        assertFalse(cache.acquire(target))
        cache.clear()
        val old = writeImg(dir, "photo.img.tmp", 42, 1)
        assertFalse(cache.publish(old, target, before, 0, "old"))
        assertFalse(old.exists())
        assertFalse(target.exists())
        assertEquals(0L, cache.sizeBytes)
        assertFalse(cache.acquire(target))
        val fresh = writeImg(dir, "photo.img.tmp", 22, 2)
        assertTrue(cache.publish(fresh, target, cache.generation, 0, "new"))
        cache.invalidate(target, before, "new")
        repeat(2) { cache.release(target, 0) }
        assertTrue(target.exists())
        assertEquals(22L, cache.sizeBytes)
    }

    @Test
    fun brokenPayloadIsNotReusedOrAllowedToEvictItsReplacement() {
        val dir = tempFolder.newFolder()
        val file = writeImg(dir, "bad.img", 20, 1)
        val cache = ImageDiskCache(dir)
        assertTrue(cache.acquireIfPresent(file))
        val broken = cache.contentId(file)
        cache.invalidate(file, cache.generation, broken)
        assertFalse(cache.acquireIfPresent(file))
        assertFalse(cache.acquire(file))
        val fresh = writeImg(dir, "bad.img.tmp", 80, 2)
        assertTrue(cache.publish(fresh, file, cache.generation, 0, "decoded"))
        cache.invalidate(file, cache.generation, broken)
        repeat(2) { cache.release(file, 0) }
        assertEquals(80L, cache.sizeBytes)
        assertEquals("decoded", cache.contentId(file))
        assertTrue(cache.acquireIfPresent(file))
        cache.invalidate(file, cache.generation, "decoded")
        cache.release(file, 0)
        assertFalse(file.exists())
        assertEquals(0L, cache.sizeBytes)
    }

    private fun writeImg(dir: File, name: String, sizeBytes: Int, lastModified: Long): File {
        val f = File(dir, name)
        f.writeBytes(ByteArray(sizeBytes))
        f.setLastModified(lastModified)
        return f
    }
}
