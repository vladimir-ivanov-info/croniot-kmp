package com.server.croniot.services

import com.server.croniot.data.db.daos.FirmwareRelease
import io.github.oshai.kotlinlogging.KotlinLogging
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import javax.inject.Inject

private val logger = KotlinLogging.logger {}

// Copies of the firmware images on disk, in a volume that the nginx container also mounts
// (read-only), so that nginx can send them to the devices with X-Accel-Redirect instead of
// Ktor holding the connection open for the ~17 s a slow device needs (documentation/server.md).
//
// The database stays the source of truth (V2__firmware_ota.sql keeps the image in the row):
// this is a cache that is written on upload and, for releases that predate it, lazily the first
// time one is downloaded. Nothing here is required: with no directory configured, or if a file
// cannot be written, the download is served by Ktor from the database as before.
//
//   CRONIOT_FIRMWARE_DIR            directory shared with nginx (unset = feature off)
//   CRONIOT_OTA_DOWNLOAD_PORT       port where devices reach nginx; goes into the manifest
//                                   (unset = devices keep downloading from Ktor)
//   CRONIOT_OTA_ACCEL_PREFIX        nginx's `internal` location for the directory
//                                   (default /protected-firmware/)
class FirmwareFiles(
    private val dir: File?,
    val downloadPort: Int? = null,
    accelPrefix: String = DEFAULT_ACCEL_PREFIX,
) {
    @Inject
    constructor() : this(
        dir = env("CRONIOT_FIRMWARE_DIR")?.let(::File),
        downloadPort = env("CRONIOT_OTA_DOWNLOAD_PORT")?.toIntOrNull()?.takeIf { it in 1..65535 },
        accelPrefix = env("CRONIOT_OTA_ACCEL_PREFIX") ?: DEFAULT_ACCEL_PREFIX,
    )

    private val accelPrefix = accelPrefix.let { if (it.endsWith("/")) it else "$it/" }

    val enabled: Boolean get() = dir != null

    // Writes the image if it is not there with the right size. Never throws: a disk problem
    // must not fail an upload, and a download then simply falls back to the database.
    fun store(release: FirmwareRelease, image: ByteArray): Boolean {
        val target = fileFor(release.id) ?: return false
        if (isPresent(target, release.sizeBytes)) return true
        // The same check the device does: whatever lands here is what the manifest promises.
        if (sha256(image) != release.sha256) {
            logger.warn { "Firmware release ${release.id}: image does not match its sha256, not cached on disk" }
            return false
        }
        return try {
            target.parentFile.mkdirs()
            val tmp = Files.createTempFile(target.parentFile.toPath(), "${release.id}.", ".part")
            try {
                Files.write(tmp, image)
                // Atomic: nginx never sees half a file, and an old copy is replaced in one step.
                Files.move(tmp, target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                // The nginx worker runs as another user.
                target.setReadable(true, false)
                true
            } finally {
                Files.deleteIfExists(tmp)
            }
        } catch (e: Exception) {
            logger.warn(e) { "Firmware release ${release.id}: could not write ${target.path}" }
            false
        }
    }

    // The path nginx must serve for this release, or null if there is no usable copy.
    // `loadImage` is only called when the file is missing (a release uploaded before this
    // existed): that is the whole migration of the binaries already stored.
    fun internalPath(release: FirmwareRelease, loadImage: () -> ByteArray?): String? {
        val target = fileFor(release.id) ?: return null
        if (!isPresent(target, release.sizeBytes)) {
            val image = loadImage() ?: return null
            if (!store(release, image)) return null
        }
        return "$accelPrefix${target.name}"
    }

    private fun fileFor(releaseId: Long): File? = dir?.let { File(it, "$releaseId.bin") }

    private fun isPresent(file: File, expectedSize: Long) = file.isFile && file.length() == expectedSize

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    companion object {
        const val DEFAULT_ACCEL_PREFIX = "/protected-firmware/"

        private fun env(name: String) = System.getenv(name)?.trim()?.takeIf { it.isNotEmpty() }
    }
}
