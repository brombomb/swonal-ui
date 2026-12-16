package com.swonal.kiosk.net

import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

/** Read one optional clip on an IO dispatcher. Only the APK can authorize a filename and digest. */
internal class FormDemoPack(allowlist: List<String>) {
    private val approved = allowlist.mapNotNull { line ->
        val match = RECORD.matchEntire(line) ?: return@mapNotNull null
        match.groupValues[2] to match.groupValues[1]
    }.toMap()

    fun clip(key: String, archive: File, cache: File): File? {
        val expected = approved[key] ?: return null
        return runCatching {
            if (!archive.isFile) return null
            ZipFile(archive).use { zip ->
                val entry = zip.getEntry("$key.mp4") ?: return null
                if (entry.size !in 1L..MAX_BYTES) return null
                // Never play from writable external storage. Verify and stage one clip privately.
                val temp = File.createTempFile("demo-", ".tmp", cache)
                try {
                    val digest = MessageDigest.getInstance("SHA-256")
                    zip.getInputStream(entry).use { input ->
                        temp.outputStream().use { output ->
                            val buffer = ByteArray(32768)
                            var total = 0L
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                total += count
                                if (total > entry.size) return null
                                digest.update(buffer, 0, count)
                                output.write(buffer, 0, count)
                            }
                            if (total != entry.size) return null
                        }
                    }
                    val actual = digest.digest().joinToString("") { "%02x".format(it) }
                    if (actual != expected) return null
                    val target = File(cache, "demo-$expected.mp4")
                    if (temp.renameTo(target)) target else null
                } finally {
                    temp.delete()
                }
            }
        }.getOrNull()
    }

    companion object {
        const val FILE_NAME = "swonal-form-demos-v1.zip"
        private const val MAX_BYTES = 16L * 1024 * 1024
        private val RECORD = Regex("([a-f0-9]{64})  ([a-z0-9-]+)\\.mp4")
    }
}
