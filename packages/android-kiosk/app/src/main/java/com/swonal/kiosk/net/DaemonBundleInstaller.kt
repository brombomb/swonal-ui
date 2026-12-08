package com.swonal.kiosk.net

import android.util.Log
import com.swonal.kiosk.util.RootShell
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream

/**
 * Safely extracts a release `swonal-tonal-daemon.tar.gz` bundle and deploys its code files into
 * `/data/swonal/packages/tonal-daemon/` without touching the user's `config.yaml`.
 *
 * Pure Java/Kotlin (Android 6.0 / API 23 compatible) so we do not depend on toybox `tar -z`.
 */
object DaemonBundleInstaller {
    private const val TAG = "DaemonBundleInstaller"
    private const val TAR_BLOCK_SIZE = 512
    private const val MAX_EXTRACTED_BYTES = 16L * 1024L * 1024L
    private const val DAEMON_DIR = "/data/swonal/packages/tonal-daemon"
    private const val BOOT_SCRIPT = "/data/adb/service.d/98-swonal-daemon.sh"

    private val ALLOWED_ROOT_FILES = setOf(
        "pyproject.toml",
        "requirements-termux-py38.txt",
        "start-daemon.sh",
        "supervise-daemon.sh"
    )
    private val ALLOWED_PREFIXES = listOf("src/", "swolectl/")

    sealed class DeployResult {
        data object StagedNeedsRestart : DeployResult()
        data object SkippedNotInstalled : DeployResult()
        data class Failed(val message: String) : DeployResult()
    }

    /**
     * Validates a tar entry path against the strict `tonal-daemon` allowlist.
     * Returns the normalized relative path, or `null` if rejected.
     */
    internal fun normalizeAllowedEntryPath(rawPath: String): String? {
        if (rawPath.isBlank() || rawPath.contains('\u0000') || rawPath.contains('\\')) return null
        var path = rawPath.trim()
        while (path.startsWith("./")) {
            path = path.substring(2)
        }
        path = path.trimEnd('/')
        if (path.isEmpty() || path.startsWith("/")) return null
        val segments = path.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
        if (path == "src" || path == "swolectl") return path
        if (path in ALLOWED_ROOT_FILES) return path
        if (ALLOWED_PREFIXES.any { path.startsWith(it) }) return path
        return null
    }

    /**
     * Extracts allowed regular files from a `.tar.gz` archive into [destDir].
     * Returns the number of regular files extracted.
     */
    @Throws(IOException::class)
    internal fun extractTarGz(tarGzFile: File, destDir: File): Int {
        if (destDir.exists()) {
            destDir.deleteRecursively()
        }
        if (!destDir.mkdirs()) {
            throw IOException("Could not create daemon staging directory")
        }
        val canonicalDest = destDir.canonicalFile
        var extractedFiles = 0
        var totalBytes = 0L

        GZIPInputStream(BufferedInputStream(FileInputStream(tarGzFile))).use { gzip ->
            val header = ByteArray(TAR_BLOCK_SIZE)
            while (true) {
                val read = readFully(gzip, header)
                if (read == 0) break
                if (read < TAR_BLOCK_SIZE) {
                    throw IOException("Truncated tar header in daemon bundle")
                }
                if (isZeroBlock(header)) break

                val name = readCString(header, 0, 100)
                val prefix = readCString(header, 345, 155)
                val fullName = if (prefix.isNotEmpty()) "$prefix/$name" else name
                val size = parseOctal(header, 124, 12)
                if (size < 0L || size > MAX_EXTRACTED_BYTES) {
                    throw IOException("Invalid entry size in daemon bundle: $size")
                }
                val typeFlag = header[156].toInt().toChar()

                val isRegular = typeFlag == '\u0000' || typeFlag == '0'
                val isDir = typeFlag == '5'
                val normalized = if (isRegular || isDir) normalizeAllowedEntryPath(fullName) else null

                if (isDir && normalized != null) {
                    val dir = File(canonicalDest, normalized).canonicalFile
                    if (isWithinDir(dir, canonicalDest)) {
                        dir.mkdirs()
                    }
                    skipEntryData(gzip, size)
                    continue
                }

                if (isRegular && normalized != null) {
                    totalBytes += size
                    if (totalBytes > MAX_EXTRACTED_BYTES) {
                        throw IOException("Daemon bundle exceeds maximum extracted size")
                    }
                    val outFile = File(canonicalDest, normalized).canonicalFile
                    if (!isWithinDir(outFile, canonicalDest)) {
                        throw IOException("Blocked path traversal in daemon bundle: $fullName")
                    }
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { out ->
                        copyExact(gzip, out, size)
                    }
                    skipPadding(gzip, size)
                    extractedFiles++
                } else {
                    skipEntryData(gzip, size)
                }
            }
        }
        return extractedFiles
    }

    /**
     * Extracts [tarGzFile] into [stageDir] and deploys it to `/data/swonal/packages/tonal-daemon`
     * via root while preserving `config.yaml`. Does NOT restart the daemon yet so the caller can
     * keep the motor maintenance lock active until `pm install -r` completes.
     */
    suspend fun deployBundle(tarGzFile: File, stageDir: File): DeployResult {
        val existsRes = RootShell.run("[ -d \"$DAEMON_DIR\" ]")
        if (!existsRes.isSuccess) {
            return DeployResult.SkippedNotInstalled
        }

        return try {
            val count = extractTarGz(tarGzFile, stageDir)
            val mainPy = File(stageDir, "src/main.py")
            val bridgePy = File(stageDir, "src/motor_bridge.py")
            if (count == 0 || !mainPy.isFile || !bridgePy.isFile) {
                return DeployResult.Failed("Daemon bundle missing required source files")
            }

            val stagePath = stageDir.absolutePath
            val cmd = buildString {
                append("mkdir -p \"$DAEMON_DIR/src\" \"$DAEMON_DIR/swolectl\" /data/adb/service.d && ")
                append("cp -R \"$stagePath/src/.\" \"$DAEMON_DIR/src/\" && ")
                append("([ ! -d \"$stagePath/swolectl\" ] || cp -R \"$stagePath/swolectl/.\" \"$DAEMON_DIR/swolectl/\") && ")
                for (f in ALLOWED_ROOT_FILES) {
                    append("([ ! -f \"$stagePath/$f\" ] || cp \"$stagePath/$f\" \"$DAEMON_DIR/$f\") && ")
                }
                append("([ ! -f \"$stagePath/start-daemon.sh\" ] || (cp \"$stagePath/start-daemon.sh\" \"$BOOT_SCRIPT\" && chown 0:0 \"$BOOT_SCRIPT\" && chmod 0700 \"$BOOT_SCRIPT\")) && ")
                append("chown -R 0:0 \"$DAEMON_DIR\" && ")
                append("chmod -R go-w \"$DAEMON_DIR\" && ")
                append("([ ! -f \"$DAEMON_DIR/config.yaml\" ] || chmod 0600 \"$DAEMON_DIR/config.yaml\")")
            }
            val copyRes = RootShell.run(cmd)
            if (!copyRes.isSuccess) {
                val err = copyRes.stderr.ifBlank { copyRes.stdout }.ifBlank { "exit ${copyRes.exitCode}" }
                Log.e(TAG, "Root deploy of tonal-daemon failed: $err")
                DeployResult.Failed("Daemon deploy failed: $err")
            } else {
                DeployResult.StagedNeedsRestart
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to extract/deploy daemon bundle", e)
            DeployResult.Failed(e.message ?: "Failed to extract daemon bundle")
        } finally {
            runCatching { stageDir.deleteRecursively() }
        }
    }

    /** Shell snippet appended after `pm install -r` succeeds to restart the updated daemon. */
    const val POST_INSTALL_RESTART_SNIPPET: String =
        "([ ! -f \"$BOOT_SCRIPT\" ] || nohup sh \"$BOOT_SCRIPT\" >/dev/null 2>&1 &)"

    private fun isWithinDir(target: File, root: File): Boolean {
        val rootPath = root.path
        val targetPath = target.path
        return targetPath == rootPath || targetPath.startsWith("$rootPath${File.separator}")
    }

    private fun isZeroBlock(block: ByteArray): Boolean {
        for (b in block) {
            if (b.toInt() != 0) return false
        }
        return true
    }

    private fun readCString(buf: ByteArray, offset: Int, maxLen: Int): String {
        var end = offset
        val limit = (offset + maxLen).coerceAtMost(buf.size)
        while (end < limit && buf[end].toInt() != 0) {
            end++
        }
        return String(buf, offset, end - offset, Charsets.UTF_8)
    }

    private fun parseOctal(buf: ByteArray, offset: Int, length: Int): Long {
        var result = 0L
        val limit = (offset + length).coerceAtMost(buf.size)
        var i = offset
        while (i < limit && (buf[i].toInt() == ' '.code || buf[i].toInt() == 0)) {
            i++
        }
        while (i < limit) {
            val b = buf[i].toInt()
            if (b == 0 || b == ' '.code) break
            if (b < '0'.code || b > '7'.code) return -1L
            result = (result shl 3) + (b - '0'.code)
            i++
        }
        return result
    }

    private fun readFully(input: InputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val n = input.read(buf, total, buf.size - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private fun copyExact(input: InputStream, out: FileOutputStream, size: Long) {
        val buf = ByteArray(8192)
        var remaining = size
        while (remaining > 0L) {
            val toRead = if (remaining < buf.size) remaining.toInt() else buf.size
            val n = input.read(buf, 0, toRead)
            if (n <= 0) throw IOException("Unexpected EOF while extracting daemon bundle")
            out.write(buf, 0, n)
            remaining -= n
        }
    }

    private fun skipEntryData(input: InputStream, size: Long) {
        val pad = paddingBytes(size)
        skipExact(input, size + pad)
    }

    private fun skipPadding(input: InputStream, size: Long) {
        skipExact(input, paddingBytes(size))
    }

    private fun paddingBytes(size: Long): Long {
        val rem = size % TAR_BLOCK_SIZE
        return if (rem == 0L) 0L else (TAR_BLOCK_SIZE - rem)
    }

    private fun skipExact(input: InputStream, bytes: Long) {
        val scratch = ByteArray(4096)
        var remaining = bytes
        while (remaining > 0L) {
            val toRead = if (remaining < scratch.size) remaining.toInt() else scratch.size
            val n = input.read(scratch, 0, toRead)
            if (n <= 0) break
            remaining -= n
        }
    }
}
