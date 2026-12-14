package com.swonal.kiosk.util

/** [android.util.AtomicFile]'s write half on Android 6, on real files: the backup is `<base>.bak`. */
internal class Api23AtomicWriter(private val base: java.io.File) : PendingPowerRecord.AtomicWriter {
    private val backup = java.io.File(base.path + ".bak")
    override fun startWrite(): java.io.FileOutputStream {
        if (base.exists()) {
            if (!backup.exists()) base.renameTo(backup) else base.delete()
        }
        return java.io.FileOutputStream(base)
    }
    override fun finishWrite(out: java.io.FileOutputStream) {
        runCatching { out.fd.sync() } // Android 6 ignores a failure here
        out.close()
        backup.delete()
    }
    override fun failWrite(out: java.io.FileOutputStream) {
        out.close()
        base.delete()
        backup.renameTo(base)
    }
}

/**
 * A record file on real files, written through [PendingPowerRecord.writeAtomically] with [sync]
 * (throw to model failing storage). [deleteFails] leaves the record on disk on a delete.
 */
internal class SyncedRecordFile(dir: java.io.File, var sync: (java.io.FileDescriptor) -> Unit) : PendingPowerRecord.RecordFile {
    override val base = java.io.File(dir, "pending_power_record")
    private val backup = java.io.File(base.path + ".bak")
    var syncs = 0
    var deleteFails = false
    override fun read(): ByteArray? = when {
        backup.exists() -> backup.readBytes()
        base.exists() -> base.readBytes()
        else -> null
    }
    override fun write(bytes: ByteArray): Boolean =
        PendingPowerRecord.writeAtomically(Api23AtomicWriter(base), bytes) { fd -> syncs++; sync(fd) }
    override fun delete() {
        if (deleteFails) return
        base.delete()
        backup.delete()
    }
}
