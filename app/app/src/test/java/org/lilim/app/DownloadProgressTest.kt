package org.lilim.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/**
 * Focused coverage for /model/download progress fields when a multimodal
 * catalog entry fetches its vision projector after the weights.
 *
 * The sidecar is a second real transfer: while it runs, and when it completes,
 * url/dest/bytes/total must be its own values, not the main model file's.
 */
class DownloadProgressTest {

    private val mainUrl = "https://example.invalid/model.gguf"
    private val mainDest = "/models/model.gguf"
    private val mmprojUrl = "https://example.invalid/mmproj.gguf"
    private val mmprojDest = "/models/mmproj.gguf"

    private fun state() = JSONObject(DownloadState.toJson())

    @Test
    fun sidecarTransferFieldsComeFromTheActualTransfer() {
        DownloadState.begin(mainUrl, mainDest)
        DownloadState.progress(1_000, 10_000)

        DownloadState.begin(mmprojUrl, mmprojDest)
        DownloadState.progress(400, 668)

        val json = state()
        assertTrue(json.getBoolean("active"))
        assertFalse(json.getBoolean("done"))
        assertEquals(mmprojUrl, json.getString("url"))
        assertEquals(mmprojDest, json.getString("dest"))
        assertEquals(400L, json.getLong("bytes"))
        assertEquals(668L, json.getLong("total"))
    }

    @Test
    fun sidecarCompletionReportsItsTransferNotTheMainModelFile() {
        val dir = Files.createTempDirectory("lilim-download-state").toFile()
        try {
            // A main file whose size differs from the sidecar's, so a
            // success() that re-reads disk would visibly misreport the sidecar.
            val main = java.io.File(dir, "model.gguf")
            main.writeBytes(ByteArray(10_000))
            val projector = java.io.File(dir, "mmproj.gguf")

            DownloadState.begin(mainUrl, main.path)
            DownloadState.progress(10_000, 10_000)
            DownloadState.begin(mmprojUrl, projector.path)
            DownloadState.progress(668, 668)
            DownloadState.success(mmprojUrl, projector.path, 668, 668)

            val json = state()
            assertFalse(json.getBoolean("active"))
            assertTrue(json.getBoolean("done"))
            assertEquals(mmprojUrl, json.getString("url"))
            assertEquals(projector.path, json.getString("dest"))
            assertEquals(668L, json.getLong("bytes"))
            assertEquals(668L, json.getLong("total"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun mainModelWithoutSidecarStillCompletesWithItsOwnActualTransfer() {
        val dir = Files.createTempDirectory("lilim-download-main").toFile()
        try {
            val main = java.io.File(dir, "model.gguf")
            main.writeBytes(ByteArray(10_000))
            DownloadState.begin(mainUrl, main.path)
            DownloadState.progress(10_000, 10_000)
            DownloadState.success(mainUrl, main.path, 10_000, 10_000)

            val json = state()
            assertTrue(json.getBoolean("done"))
            assertEquals(mainUrl, json.getString("url"))
            assertEquals(main.path, json.getString("dest"))
            assertEquals(10_000L, json.getLong("bytes"))
            assertEquals(10_000L, json.getLong("total"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
