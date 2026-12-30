package com.swonal.kiosk.sync

import com.swonal.kiosk.db.CatalogArchiveTooLarge
import com.swonal.kiosk.db.CatalogResult
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.catalogFingerprint
import com.swonal.kiosk.db.importPrograms
import com.swonal.kiosk.db.recoverPendingCatalogImport
import com.swonal.kiosk.db.packageMissing
import com.swonal.kiosk.model.SwonalJson
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody

// Cancel the underlying socket even while execute() or a streaming body is blocked.
private suspend fun <T> Call.useResponse(block: suspend (Response) -> T): T = coroutineScope {
    val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
        try { awaitCancellation() } finally { this@useResponse.cancel() }
    }
    try {
        execute().use { block(it) }
    } catch (e: IOException) {
        // OkHttp reports an explicitly cancelled blocking call as I/O failure.
        currentCoroutineContext().ensureActive()
        throw e
    } finally {
        watcher.cancel()
    }
}

internal suspend fun SwonalDatabase.syncCatalog(
    fingerprint: String,
    client: OkHttpClient,
    request: (String) -> Request.Builder,
    enabled: () -> Boolean,
    onPartitionCommitted: suspend () -> Unit = {}
): Boolean = withContext(Dispatchers.IO) {
    val target = programLibrary.file ?: return@withContext false
    if (!enabled() || !programLibrary.importing.tryLock()) return@withContext false
    try {
        recoverPendingCatalogImport()
        val local = programLibrary.programIds()
        if (catalogFingerprint(local) == fingerprint) return@withContext false
        val remote = client.newCall(request("/api/sync/program-catalog").get().build()).useResponse {
            check(it.isSuccessful)
            SwonalJson.decodeFromString<List<String>>(requireNotNull(it.body).string())
        }
        // A concurrent import can change the manifest. Retry with a fresh pull on the next tick.
        check(catalogFingerprint(remote) == fingerprint)
        val missingThere = local.toSet() - remote.toSet()
        val missingHere = remote.toSet() - local.toSet()
        suspend fun upload(ids: List<String>) {
            val archive = File.createTempFile("sync-upload-", ".zip", target.parentFile)
            try {
                val sha = try {
                    programLibrary.packageMissing(ids.toSet(), archive)
                } catch (_: CatalogArchiveTooLarge) {
                    archive.delete()
                    if (ids.size > 1) {
                        val middle = ids.size / 2
                        upload(ids.take(middle))
                        upload(ids.drop(middle))
                        return
                    }
                    // A single valid program can accumulate optional clips across imports.
                    programLibrary.packageMissing(ids.toSet(), archive, includeMedia = false)
                }
                check(enabled())
                val upload = request("/api/sync/program-catalog")
                    .header("X-Catalog-SHA256", sha)
                    .post(archive.asRequestBody("application/octet-stream".toMediaType())).build()
                client.newCall(upload).useResponse {
                    check(it.isSuccessful)
                    SwonalJson.decodeFromString<CatalogResult>(requireNotNull(it.body).string())
                }
            } finally {
                archive.delete()
            }
        }
        suspend fun download(ids: List<String>) {
            check(enabled())
            val request = request("/api/sync/program-catalog/export")
                .post(SwonalJson.encodeToString(ids).toRequestBody("application/json".toMediaType()))
                .build()
            val split = client.newCall(request).useResponse { response ->
                if (ids.size > 1 && response.code in listOf(400, 413)) return@useResponse true
                check(response.isSuccessful)
                val body = requireNotNull(response.body)
                val digest = requireNotNull(response.header("X-Catalog-SHA256"))
                val declaredLength = body.contentLength()
                if (declaredLength >= 0L) {
                    importPrograms(body.byteStream(), declaredLength, expectedSha256 = digest, unlocked = enabled) { enabled() }
                } else {
                    // Chunked or transparently gzipped responses report contentLength() == -1:
                    // buffer up to ProgramImport.MAX_BYTES into a temp file to measure exact size.
                    val staged = File.createTempFile("catalog-sync-dl-", ".tmp", requireNotNull(programLibrary.file).parentFile)
                    try {
                        var total = 0L
                        body.byteStream().use { input ->
                            staged.outputStream().use { out ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    total += n
                                    require(total <= com.swonal.kiosk.db.ProgramImport.MAX_BYTES)
                                    out.write(buf, 0, n)
                                }
                            }
                        }
                        staged.inputStream().use { input ->
                            importPrograms(input, total, expectedSha256 = digest, unlocked = enabled) { enabled() }
                        }
                    } finally {
                        staged.delete()
                    }
                }
                false
            }
            if (split) {
                val middle = ids.size / 2
                download(ids.take(middle))
                download(ids.drop(middle))
            } else {
                // This partition is already durable even if a later download fails.
                onPartitionCommitted()
            }
        }
        if (missingThere.isNotEmpty()) upload(missingThere.toList())
        if (missingHere.isEmpty()) return@withContext false
        download(missingHere.toList())
        true
    } finally {
        programLibrary.importing.unlock()
    }
}
