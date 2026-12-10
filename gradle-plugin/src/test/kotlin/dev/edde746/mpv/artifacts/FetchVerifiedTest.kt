package dev.edde746.mpv.artifacts

import com.sun.net.httpserver.HttpServer
import org.gradle.api.logging.Logging
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails

class FetchVerifiedTest {
    private val body = Random(7).nextBytes(8 shl 20)
    private val sha256 = sha256(body)
    private val cache = Files.createTempDirectory("mpv-artifacts-test").toFile()
    private val name = "libmpv-test.tar.gz"
    private val target = File(cache, "$sha256/$name")

    /** Another build's bytes under the same file name. */
    private val other = Random(8).nextBytes(1 shl 20)
    private val otherSha256 = sha256(other)
    private val logger = Logging.getLogger(FetchVerifiedTest::class.java)
    private val requests = AtomicInteger()

    /** Set: the first two requests get their headers and first bytes together, then the second its rest 1.5 s later. */
    @Volatile private var overlap = false
    private val arrived = CountDownLatch(2)
    private val released = CountDownLatch(1)

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool()
        createContext("/other") { exchange ->
            exchange.sendResponseHeaders(200, other.size.toLong())
            exchange.responseBody.use { it.write(other) }
        }
        createContext("/asset") { exchange ->
            val n = requests.incrementAndGet()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { out ->
                var sent = 0
                if (overlap) {
                    sent = 1 shl 16
                    out.write(body, 0, sent)
                    out.flush()
                    arrived.countDown()
                    arrived.await(30, TimeUnit.SECONDS)
                    Thread.sleep(if (n == 1) 300 else 1500)
                }
                out.write(body, sent, body.size - sent)
            }
        }
        // Headers and the first bytes, then nothing until the test ends.
        createContext("/stall") { exchange ->
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { out ->
                out.write(body, 0, 1 shl 16)
                out.flush()
                released.await(60, TimeUnit.SECONDS)
            }
        }
        start()
    }
    private val url = "http://127.0.0.1:${server.address.port}/asset"

    @AfterTest
    fun stop() {
        released.countDown()
        server.stop(0)
        cache.deleteRecursively()
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun fetch(from: String = url, sha: String = sha256, idleTimeout: Duration = Duration.ofMinutes(1)) =
        fetchVerified(from, sha, cache, name, logger, idleTimeout)

    /** The cache's files, by their path in it. */
    private fun cached(): List<String> =
        cache.walk().filter { it.isFile }.map { it.relativeTo(cache).invariantSeparatorsPath }.sorted().toList()

    private val targetPath get() = target.relativeTo(cache).invariantSeparatorsPath

    @Test
    fun twoConcurrentDownloadsOfOneAssetBothSucceedAndLeaveOneFile() {
        overlap = true
        val pool = Executors.newFixedThreadPool(2)
        val fetches = List(2) { pool.submit<File> { fetch() } }
        val results = fetches.map { it.get(60, TimeUnit.SECONDS) }
        pool.shutdown()
        assertEquals(listOf(target, target), results)
        assertEquals(2, requests.get())
        assertEquals(listOf(targetPath), cached())
        assertContentEquals(body, target.readBytes())
    }

    @Test
    fun aCorruptCachedAssetIsReplacedAndAValidOneReused() {
        target.parentFile.mkdirs()
        target.writeText("truncated")
        fetch()
        assertContentEquals(body, target.readBytes())
        fetch()
        assertEquals(1, requests.get())
        assertEquals(listOf(targetPath), cached())
    }

    @Test
    fun aDownloadWithTheWrongChecksumFailsAndLeavesNothing() {
        assertFails { fetch(sha = "0".repeat(64)) }
        assertEquals(emptyList(), cached())
    }

    @Test
    fun aDownloadThatStallsFailsAndLeavesNothing() {
        val stalled = url.replace("/asset", "/stall")
        assertTimeoutPreemptively(Duration.ofSeconds(20)) {
            assertFails { fetch(from = stalled, idleTimeout = Duration.ofSeconds(1)) }
        }
        assertEquals(emptyList(), cached())
    }

    @Test
    fun aKilledBuildsTempFileGoesADayOnAndALiveOneStays() {
        val killed = File(cache, "$otherSha256/$name.123.part").apply { parentFile.mkdirs(); writeText("x") }
        killed.setLastModified(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(25))
        val live = File(cache, "$otherSha256/$name.456.part").apply { writeText("x") }
        fetch()
        assertEquals(listOf(targetPath, live.relativeTo(cache).invariantSeparatorsPath).sorted(), cached())
    }

    /**
     * Two builds pinning different bytes under one file name, fetching at once: each gets a file that holds its own
     * bytes and still does once the other is done, so what one verified is what it extracts.
     */
    @Test
    fun twoPinsOfOneFileNameKeepTheirOwnBytes() {
        val pool = Executors.newFixedThreadPool(2)
        val mine = pool.submit<File> { fetch() }
        val theirs = pool.submit<File> { fetch(from = url.replace("/asset", "/other"), sha = otherSha256) }
        val (a, b) = listOf(mine, theirs).map { it.get(60, TimeUnit.SECONDS) }
        pool.shutdown()
        assertContentEquals(body, a.readBytes())
        assertContentEquals(other, b.readBytes())
        // Fetching again reuses each, untouched by the other.
        assertEquals(a, fetch())
        assertContentEquals(body, a.readBytes())
        assertEquals(1, requests.get())
    }
}
