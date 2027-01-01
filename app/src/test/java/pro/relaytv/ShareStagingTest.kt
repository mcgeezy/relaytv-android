package pro.relaytv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ShareStagingTest {
    @get:Rule val cache = TemporaryFolder()

    @Test
    fun failedMetadataAndMissingStreamDoNotLeaveFiles() {
        val mime = { "audio/mpeg" }
        val name = { "song.mp3" }
        val denied = { throw SecurityException("grant revoked") }
        assertEquals(ShareStaging.Failed, ShareStaging.stage(cache.root, denied, name, denied))
        assertEquals(ShareStaging.Failed, ShareStaging.stage(cache.root, mime, denied, denied))
        assertEquals(ShareStaging.Failed, ShareStaging.stage(cache.root, mime, name, { null }))
        assertTrue(File(cache.root, "shared-media").listFiles().isNullOrEmpty())
    }

    @Test
    fun runningOutOfDiskSpaceRemovesPartialCopy() {
        var checks = 0
        val result = ShareStaging.stage(
            cache.root, { "video/mp4" }, { "film.mp4" }, { ByteArray(1024 * 1024 + 1).inputStream() },
            freeSpace = { if (++checks == 1) Long.MAX_VALUE else 0 },
        )
        assertEquals(2, checks)
        assertEquals(ShareStaging.Failed, result)
        assertTrue(File(cache.root, "shared-media").listFiles().isNullOrEmpty())
    }

    @Test
    fun simultaneousSharesBoundCopiesAndKeepDisplayTitleSeparateFromUniqueFiles() {
        val started = CountDownLatch(2)
        val release = CountDownLatch(1)
        val done = CountDownLatch(3)
        val results = arrayOfNulls<ShareStaging.Result>(3)
        try {
            repeat(3) { index ->
                ShareStaging.submit({}, {
                    ShareStaging.stage(
                        cache.root, { "application/octet-stream" }, { "Café mix.01.MP3" },
                        open = {
                            started.countDown()
                            if (index < 2) release.await(5, TimeUnit.SECONDS)
                            "song".byteInputStream()
                        },
                    )
                }, { result ->
                    results[index] = result
                    done.countDown()
                })
            }
            assertTrue(started.await(3, TimeUnit.SECONDS))
            assertFalse(done.await(100, TimeUnit.MILLISECONDS))
            assertEquals(3L, done.count)
        } finally {
            release.countDown()
        }
        assertTrue(done.await(3, TimeUnit.SECONDS))
        val media = results.filterIsInstance<ShareStaging.Media>()
        assertEquals(3, media.map { it.file }.distinct().size)
        media.forEach {
            assertEquals("Café mix.01", it.title)
            assertEquals("audio/mpeg", it.mimeType)
            assertNotEquals(it.file.nameWithoutExtension, it.title)
            assertEquals("song", it.file.readText())
        }
    }

    @Test
    fun deadlineClosesBlockedStreamAndDiscardsLateCompletion() {
        val opened = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val results = java.util.concurrent.LinkedBlockingQueue<ShareStaging.Result>()
        val file = cache.newFile()
        ShareStaging.submit(
            cancelProvider = { cancelled.countDown() },
            copy = { track ->
                track(object : java.io.InputStream() {
                    override fun read() = -1
                    override fun close() { closed.countDown() }
                })
                opened.countDown()
                closed.await(3, TimeUnit.SECONDS)
                finished.countDown()
                ShareStaging.Media(file, "audio/mpeg", "late")
            },
            complete = { results.add(it) },
            timeoutMs = 500,
        )
        assertTrue(opened.await(2, TimeUnit.SECONDS))
        assertEquals(ShareStaging.Failed, results.poll(2, TimeUnit.SECONDS))
        assertTrue(cancelled.await(2, TimeUnit.SECONDS))
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        assertEquals(null, results.poll(100, TimeUnit.MILLISECONDS))
        assertFalse(file.exists())
    }

    @Test
    fun twoUnresponsiveProvidersCannotBlockTheNextShareAfterTimeout() {
        val started = CountDownLatch(2)
        val release = CountDownLatch(1)
        val results = java.util.concurrent.LinkedBlockingQueue<ShareStaging.Result>()
        try {
            repeat(2) {
                ShareStaging.submit(
                    cancelProvider = { release.await(5, TimeUnit.SECONDS) },
                    copy = {
                        started.countDown()
                        release.await(5, TimeUnit.SECONDS)
                        ShareStaging.Unsupported
                    },
                    complete = { results.add(it) },
                    timeoutMs = 500,
                )
            }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            repeat(2) { assertEquals(ShareStaging.Failed, results.poll(2, TimeUnit.SECONDS)) }
            ShareStaging.submit({}, { ShareStaging.Unsupported }, { results.add(it) })
            assertEquals(ShareStaging.Unsupported, results.poll(1, TimeUnit.SECONDS))
        } finally {
            release.countDown()
        }
        assertEquals(null, results.poll(100, TimeUnit.MILLISECONDS))
    }
}
