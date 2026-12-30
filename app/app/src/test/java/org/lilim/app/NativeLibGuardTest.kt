package org.lilim.app

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Focused build guard: a release APK/lib directory without the llama.cpp
 * native libraries must be rejected before shipping.
 *
 * The required set is shared with app/sync-native.sh, app/verify-native-libs.sh
 * and app/app/build.gradle.kts through app/native-libs.required.
 */
class NativeLibGuardTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val required: List<String> = run {
        val candidates = listOf(
            File("native-libs.required"),
            File("../native-libs.required"),
            File("../../app/native-libs.required"),
        )
        val manifest = candidates.firstOrNull { it.isFile }
            ?: error("native-libs.required not found from ${File(".").absolutePath}")
        manifest.readLines()
            .map { it.substringBefore('#').trim() }
            .filter { it.isNotEmpty() }
    }

    private fun missingInLibDir(dir: File): List<String> =
        required.filter { !File(dir, it).isFile }

    private fun missingInApk(apk: File): List<String> {
        val entries = ZipFile(apk).use { zip ->
            zip.entries().asSequence().map { it.name }.toSet()
        }
        return required
            .map { "lib/arm64-v8a/$it" }
            .filter { it !in entries }
            .map { it.removePrefix("lib/arm64-v8a/") }
    }

    private fun writeApk(file: File, libs: List<String>) {
        ZipOutputStream(file.outputStream().buffered()).use { zip ->
            for (name in libs) {
                zip.putNextEntry(ZipEntry("lib/arm64-v8a/$name"))
                zip.write("fixture $name\n".toByteArray())
                zip.closeEntry()
            }
        }
    }

    @Test
    fun manifestRequiresServerAndCpuVariants() {
        assertEquals(true, required.contains("libllama-server.so"))
        assertEquals(true, required.contains("libggml.so"))
        assertTrue(
            "manifest must include the per-ISA CPU backends",
            required.any { it.startsWith("libggml-cpu-android_armv") },
        )
    }

    @Test
    fun completeLibDirectoryPasses() {
        val dir = tmp.newFolder("jniLibs", "arm64-v8a")
        required.forEach { File(dir, it).writeText("fixture") }
        assertEquals(emptyList<String>(), missingInLibDir(dir))
    }

    @Test
    fun libDirectoryMissingServerIsRejected() {
        val dir = tmp.newFolder("jniLibs", "arm64-v8a")
        required.filter { it != "libllama-server.so" }
            .forEach { File(dir, it).writeText("fixture") }
        assertEquals(listOf("libllama-server.so"), missingInLibDir(dir))
    }

    @Test
    fun libDirectoryMissingCpuVariantIsRejected() {
        val dir = tmp.newFolder("jniLibs", "arm64-v8a")
        val variant = "libggml-cpu-android_armv8.0_1.so"
        required.filter { it != variant }.forEach { File(dir, it).writeText("fixture") }
        assertEquals(listOf(variant), missingInLibDir(dir))
    }

    @Test
    fun completeApkPasses() {
        val apk = tmp.newFile("complete.apk")
        writeApk(apk, required)
        assertEquals(emptyList<String>(), missingInApk(apk))
    }

    @Test
    fun apkMissingNativeLibIsRejected() {
        val apk = tmp.newFile("missing-server.apk")
        writeApk(apk, required.filter { it != "libllama-server.so" })
        assertEquals(listOf("libllama-server.so"), missingInApk(apk))
    }

    @Test
    fun apkWithOnlyTwoNativeLibsIsRejected() {
        val apk = tmp.newFile("two-libs.apk")
        writeApk(apk, listOf("libggml-base.so", "libggml.so"))
        val missing = missingInApk(apk)
        assertTrue("libllama-server.so must be reported missing", "libllama-server.so" in missing)
        assertTrue("CPU variants must be reported missing", missing.any { it.startsWith("libggml-cpu-") })
        assertEquals(required.size - 2, missing.size)
    }
}
