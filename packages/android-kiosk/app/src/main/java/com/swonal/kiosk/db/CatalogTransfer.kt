package com.swonal.kiosk.db

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.swonal.kiosk.util.CryptoCompat
import java.io.File
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

// Program IDs are immutable on import. Both SQLite readers return them in binary order.
internal fun catalogFingerprint(ids: List<String>): String {
    require(ids.size <= 5000 && ids.all { it.length in 1..128 && '\u0000' !in it })
    return CryptoCompat.sha256Hex(ids.joinToString("\u0000").toByteArray())
}

// Build a clean package containing only the missing programs and their dependencies.
// The private lifter database and the original upload are never transferred.
internal class CatalogArchiveTooLarge : IllegalArgumentException("Catalog archive exceeds transfer limits")

internal fun ProgramLibrary.packageMissing(ids: Set<String>, archive: File, includeMedia: Boolean = true): String {
    val source = requireNotNull(file)
    require(!recoveryPending && source.isFile && ids.isNotEmpty())
    val subset = File.createTempFile("sync-programs-", ".db", source.parentFile)
    try {
        val keys = BundledSQLiteDriver().open(subset.path).use { db ->
            db.execSQL("PRAGMA trusted_schema=OFF")
            ProgramImport.rules.schema.forEach { db.execSQL(it) }
            db.execSQL("PRAGMA user_version=3")
            db.prepare("ATTACH DATABASE ? AS incoming").useStmt { it.bindText(1, source.path); it.step() }
            db.execSQL("BEGIN")
            db.execSQL("CREATE TEMP TABLE new_programs (id TEXT PRIMARY KEY)")
            db.prepare("INSERT INTO new_programs VALUES (?)").useStmt { stmt ->
                for (id in ids) {
                    stmt.bindText(1, id)
                    stmt.step()
                    stmt.reset()
                }
            }
            // The first merge statement normally chooses all previously unseen IDs.
            ProgramImport.rules.merge.drop(1).forEach { db.execSQL(it) }
            db.execSQL("COMMIT")
            db.animationKeys()
        }
        require(subset.length() >= 512)
        if (subset.length() > ProgramImport.MAX_BYTES) throw CatalogArchiveTooLarge()
        val digest = MessageDigest.getInstance("SHA-256")
        ZipOutputStream(DigestOutputStream(archive.outputStream().buffered(), digest)).use { zip ->
            zip.putNextEntry(ZipEntry("program-library.db"))
            subset.inputStream().use { it.copyTo(zip, 65536) }
            zip.closeEntry()
            var size = subset.length()
            var count = 0
            for (key in keys.takeIf { includeMedia }.orEmpty()) {
                if (key.length > 128 || !animationKey.matches(key)) continue
                val file = mediaDir?.resolve("program-$key.mp4") ?: continue
                if (!file.isFile) continue
                if (file.length() !in 32..MAX_CLIP) continue
                size += file.length()
                if (++count > MAX_ANIMATIONS || size > ProgramImport.MAX_BYTES) throw CatalogArchiveTooLarge()
                zip.putNextEntry(ZipEntry("animations/$key.mp4"))
                file.inputStream().use { it.copyTo(zip, 65536) }
                zip.closeEntry()
            }
        }
        require(archive.length() >= 512)
        if (archive.length() > ProgramImport.MAX_BYTES) throw CatalogArchiveTooLarge()
        return digest.digest().joinToString("") { "%02x".format(it) }
    } finally {
        subset.delete()
    }
}
