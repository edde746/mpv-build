package com.edde746.mpv.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ShaderDirectoriesTest {
    private val root = Files.createTempDirectory("shaders").toFile().apply { deleteOnExit() }
    private val cache = File(root, "cache")
    private val custom = File(root, "custom")
    private var reads = 0
    private val shipped = "//!HOOK MAIN\n".encodeToByteArray()

    private val files = ShaderDirectories(
        ShaderRenderer.LIBPLACEBO,
        BundledShaders.Packaged { path ->
            reads++
            require(path == "nvscaler/NVScaler.glsl") { path }
            shipped
        },
        cache.path,
        custom.path,
        Dispatchers.Unconfined,
    )

    private val nvscaler = listOf(ShaderFile.Bundled("nvscaler/NVScaler.glsl"))

    @Test
    fun aPackagedShaderIsCopiedIntoTheCacheOncePerProcess() = runBlocking<Unit> {
        assertEquals(emptyList(), files.paths(emptyList()))
        assertEquals(0, reads, "nothing bundled asked for yet")
        val copy = File(cache, "nvscaler/NVScaler.glsl")
        assertEquals(listOf(copy.path), files.paths(nvscaler))
        files.paths(nvscaler)
        assertEquals(1, reads)
        assertTrue(copy.readBytes().contentEquals(shipped))
    }

    @Test
    fun aStaleOrTruncatedCopyIsReplacedWhole() = runBlocking<Unit> {
        val copy = File(cache, "nvscaler/NVScaler.glsl").apply { parentFile.mkdirs(); writeText("//!HO") }
        files.paths(nvscaler)
        assertTrue(copy.readBytes().contentEquals(shipped))
        assertEquals(listOf("NVScaler.glsl"), copy.parentFile.list()!!.toList(), "no copy left beside it")
    }

    @Test
    fun aShaderInADirectoryIsReadWhereItIs() = runBlocking<Unit> {
        val bundled = File(root, "bundled").apply { mkdirs() }
        File(bundled, "a.glsl").writeText("x")
        val direct = ShaderDirectories(ShaderRenderer.LIBPLACEBO, BundledShaders.Directory(bundled.path), cache.path, custom.path, Dispatchers.Unconfined)
        assertEquals(listOf(File(bundled, "a.glsl").path), direct.paths(listOf(ShaderFile.Bundled("a.glsl"))))
        assertFailsWith<IllegalArgumentException> { direct.paths(listOf(ShaderFile.Bundled("missing.glsl"))) }
    }

    @Test
    fun anImportedShaderIsKeptUnderANewNameUntilDeleted() = runBlocking<Unit> {
        val name = files.import("//!HOOK LUMA\n")
        val copy = File(custom, name)
        assertEquals("//!HOOK LUMA\n", copy.readText())
        assertEquals(listOf(copy.path), files.paths(listOf(ShaderFile.Custom(name))))
        assertTrue(files.import("//!HOOK LUMA\n") != name, "each import gets its own file")
        files.delete(name)
        assertFalse(copy.exists())
        assertFailsWith<IllegalArgumentException> { files.paths(listOf(ShaderFile.Custom(name))) }
    }

    @Test
    fun aNameThatIsntAnImportsReachesNoFile() = runBlocking<Unit> {
        File(root, "secret.glsl").writeText("x")
        assertFailsWith<IllegalArgumentException> { files.paths(listOf(ShaderFile.Custom("../secret.glsl"))) }
        assertFailsWith<IllegalArgumentException> { files.delete("../secret.glsl") }
        assertTrue(File(root, "secret.glsl").exists())
    }
}
