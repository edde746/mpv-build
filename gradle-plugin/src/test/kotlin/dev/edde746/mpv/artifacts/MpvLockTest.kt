package dev.edde746.mpv.artifacts

import org.gradle.api.GradleException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a lock must hold for a group to be fetched, and that every refusal names the lock it read. */
class MpvLockTest {
    private val sha = "0123456789abcdef".repeat(4)
    private val commit = "0123456789".repeat(4)

    private fun lock(group: String, apple: String? = """{"commit": "$commit"}""", version: String = "2") =
        """{"formatVersion": $version, "artifacts": {${apple?.let { "\"apple\": $it, " } ?: ""}"linux": $group, "android": {"aar": {}}}}"""

    private fun read(text: String, group: String = "linux") = MpvLock.read(text, "/work/pins/lock.json", group)

    private fun refusal(text: String, group: String = "linux"): String =
        assertFailsWith<GradleException> { read(text, group) }.message.orEmpty()

    @Test
    fun aGroupsAssetsResolveAgainstTheirOwnReleaseElseTheGroups() {
        val lock = read(
            lock(
                """{"assetBase": "https://example.com/r/binaries-linux/", "assets": {
                    "x86_64": {"asset": "libmpv-x86_64.tar.zst", "checksum": "$sha"},
                    "aarch64": {"asset": "libmpv-aarch64.tar.zst", "checksum": "$sha", "assetBase": "https://example.com/r/binaries-0123"}
                }}""",
            ),
        )
        assertEquals(commit, lock.appleCommit)
        assertEquals(
            mapOf(
                "x86_64" to MpvLock.Asset("libmpv-x86_64.tar.zst", sha, "https://example.com/r/binaries-linux/libmpv-x86_64.tar.zst"),
                "aarch64" to MpvLock.Asset("libmpv-aarch64.tar.zst", sha, "https://example.com/r/binaries-0123/libmpv-aarch64.tar.zst"),
            ),
            lock.assets,
        )
    }

    @Test
    fun anAppleEntryIsOptional() {
        assertNull(read(lock("""{"assetBase": "https://example.com", "assets": {"x86_64": {"asset": "a.zip", "checksum": "$sha"}}}""", apple = null)).appleCommit)
    }

    @Test
    fun aMalformedLockIsRefusedNamingItsPathAndTheEntry() {
        val asset = """{"asset": "a.zip", "checksum": "$sha"}"""
        val cases = mapOf(
            "{" to "/work/pins/lock.json is not valid JSON",
            "[]" to "/work/pins/lock.json: the lock is not a JSON object",
            lock("{}", version = "1") to "/work/pins/lock.json: unsupported formatVersion 1; this plugin reads 2",
            """{"formatVersion": 2}""" to "/work/pins/lock.json: artifacts is not a JSON object",
            lock("[]") to "/work/pins/lock.json: artifacts.linux is not a JSON object",
            lock("""{"assetBase": "https://example.com"}""") to "/work/pins/lock.json: artifacts.linux has no assets",
            lock("""{"assetBase": "https://example.com", "assets": {}}""") to "/work/pins/lock.json: artifacts.linux.assets is empty",
            lock("""{"assets": {"x86_64": $asset}}""") to
                "/work/pins/lock.json: artifacts.linux.assets.x86_64 has no assetBase, and neither has artifacts.linux",
            lock("""{"assetBase": "file:///tmp", "assets": {"x86_64": $asset}}""") to
                "/work/pins/lock.json: artifacts.linux.assetBase is not an http(s) URL: file:///tmp",
            lock("""{"assetBase": "https://example.com", "assets": {"x86_64": {"asset": "a.zip", "checksum": "${sha.uppercase()}"}}}""") to
                "/work/pins/lock.json: artifacts.linux.assets.x86_64.checksum is not a sha256 (64 lowercase hex digits)",
            lock("""{"assetBase": "https://example.com", "assets": {"x86_64": {"asset": "a.zip"}}}""") to
                "/work/pins/lock.json: artifacts.linux.assets.x86_64 has no checksum",
            lock("""{"assetBase": "https://example.com", "assets": {"x86_64": {"asset": "../a.zip", "checksum": "$sha"}}}""") to
                "/work/pins/lock.json: artifacts.linux.assets.x86_64.asset is not a file name: ../a.zip",
            lock("""{"assetBase": "https://example.com", "assets": {"x86_64": {"asset": "a.dmg", "checksum": "$sha"}}}""") to
                "/work/pins/lock.json: artifacts.linux.assets.x86_64.asset is not a .zip, .tar.gz, .tgz or .tar.* archive: a.dmg",
            lock("""{"assetBase": "https://example.com", "assets": {"x 86": $asset}}""") to
                "/work/pins/lock.json: artifacts.linux.assets.x 86: 'x 86' is not a variant name",
            lock("""{"assetBase": "https://example.com", "assets": {"x86_64": $asset}}""", apple = """{"commit": "main"}""") to
                "/work/pins/lock.json: artifacts.apple.commit is not a 40-character commit sha: main",
        )
        for ((text, expected) in cases) {
            val message = refusal(text)
            assertTrue(expected in message, "for $text: expected '$expected' in '$message'")
        }
    }

    @Test
    fun aMissingGroupNamesTheGroupsTheLockHas() {
        assertEquals(
            "/work/pins/lock.json: no 'windows' group (it has apple, linux, android)",
            refusal(lock("""{"assetBase": "https://example.com", "assets": {}}"""), group = "windows"),
        )
    }
}
