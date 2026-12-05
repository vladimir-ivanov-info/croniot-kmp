package com.server.croniot.services

import com.server.croniot.data.db.daos.FirmwareRelease
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.time.OffsetDateTime

class FirmwareFilesTest {

    private val dir = Files.createTempDirectory("fw-files").toFile()
    private val files = FirmwareFiles(dir)
    private val image = ByteArray(2048) { (it % 200).toByte() }
    private val release = FirmwareRelease(
        id = 5, project = "p", version = "1.0.0", sizeBytes = image.size.toLong(),
        sha256 = sha256(image), createdAt = OffsetDateTime.now(),
    )

    @Test
    fun `WHEN no directory is configured THEN nothing is enabled or written`() {
        val off = FirmwareFiles(dir = null)
        assertFalse(off.enabled)
        assertFalse(off.store(release, image))
        assertNull(off.internalPath(release) { image })
    }

    @Test
    fun `WHEN a release is stored THEN the file holds exactly the image and no temp files remain`() {
        assertTrue(files.store(release, image))

        assertArrayEquals(image, File(dir, "5.bin").readBytes())
        assertEquals(listOf("5.bin"), dir.list()!!.toList())
    }

    @Test
    fun `WHEN the image does not match the release hash THEN it is not written`() {
        assertFalse(files.store(release.copy(sha256 = "0".repeat(64)), image))
        assertEquals(0, dir.list()!!.size)
    }

    @Test
    fun `WHEN the file exists with the right size THEN the image is not loaded again`() {
        files.store(release, image)
        var loaded = false

        val path = files.internalPath(release) { loaded = true; image }

        assertEquals("/protected-firmware/5.bin", path)
        assertFalse(loaded)
    }

    @Test
    fun `WHEN the file is truncated THEN it is rewritten from the database`() {
        File(dir, "5.bin").writeBytes(image.copyOf(10))

        assertEquals("/protected-firmware/5.bin", files.internalPath(release) { image })
        assertArrayEquals(image, File(dir, "5.bin").readBytes())
    }

    @Test
    fun `WHEN the directory cannot be written THEN the result is null instead of an exception`() {
        val notADir = File.createTempFile("fwfile", ".txt")
        assertNull(FirmwareFiles(File(notADir, "sub")).internalPath(release) { image })
    }

    companion object {
        fun sha256(bytes: ByteArray) =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
