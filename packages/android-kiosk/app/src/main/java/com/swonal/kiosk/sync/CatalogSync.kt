package com.swonal.kiosk.sync

import com.swonal.kiosk.db.CatalogResult
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.catalogFingerprint
import com.swonal.kiosk.db.importPrograms
import com.swonal.kiosk.db.packageMissing
import com.swonal.kiosk.model.SwonalJson
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody

internal suspend fun SwonalDatabase.syncCatalog(
    fingerprint: String,
    client: OkHttpClient,
    request: (String) -> Request.Builder,
    enabled: () -> Boolean
): Boolean = withContext(Dispatchers.IO) {
    val target = programLibrary.file ?: return@withContext false
    if (!enabled() || !programLibrary.importing.tryLock()) return@withContext false
    try {
        val local = programLibrary.programIds()
        if (catalogFingerprint(local) == fingerprint) return@withContext false
        val remote = client.newCall(request("/api/sync/program-catalog").get().build()).execute().use {
            check(it.isSuccessful)
            SwonalJson.decodeFromString<List<String>>(requireNotNull(it.body).string())
        }
        // A concurrent import can change the manifest. Retry with a fresh pull on the next tick.
        check(catalogFingerprint(remote) == fingerprint)
        val missingThere = local.toSet() - remote.toSet()
        val missingHere = remote.toSet() - local.toSet()
        if (missingThere.isNotEmpty()) {
            val archive = File.createTempFile("sync-upload-", ".zip", target.parentFile)
            try {
                val sha = programLibrary.packageMissing(missingThere, archive)
                check(enabled())
                val upload = request("/api/sync/program-catalog")
                    .header("X-Catalog-SHA256", sha)
                    .post(archive.asRequestBody("application/octet-stream".toMediaType())).build()
                client.newCall(upload).execute().use {
                    check(it.isSuccessful)
                    SwonalJson.decodeFromString<CatalogResult>(requireNotNull(it.body).string())
                }
            } finally {
                archive.delete()
            }
        }
        if (missingHere.isEmpty()) return@withContext false
        check(enabled())
        val download = request("/api/sync/program-catalog/export")
            .post(SwonalJson.encodeToString(missingHere.toList()).toRequestBody("application/json".toMediaType()))
            .build()
        client.newCall(download).execute().use { response ->
            check(response.isSuccessful)
            val body = requireNotNull(response.body)
            val digest = requireNotNull(response.header("X-Catalog-SHA256"))
            importPrograms(body.byteStream(), body.contentLength(), expectedSha256 = digest, unlocked = enabled) { enabled() }
        }
        true
    } finally {
        programLibrary.importing.unlock()
    }
}
