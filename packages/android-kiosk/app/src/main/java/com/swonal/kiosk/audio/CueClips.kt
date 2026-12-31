package com.swonal.kiosk.audio

import android.util.Log
import com.swonal.kiosk.engine.LocalAiCoachEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import com.swonal.kiosk.model.SwonalJson
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Who reads "Spoken Cues": the Tonal's own speech engine, or clips recorded ahead by the home server's voices. */
enum class CueVoice(val wire: String, val label: String) {
    BUILT_IN("built-in", "Built-in"),
    FEMALE("female", "Female"),
    MALE("male", "Male");

    fun next(): CueVoice = entries[(ordinal + 1) % entries.size]

    companion object {
        fun of(wire: String?): CueVoice = entries.firstOrNull { it.wire == wire } ?: BUILT_IN
    }
}

/** One line to record: [text] read by [voice]. */
data class CueLine(val voice: CueVoice, val text: String)

/**
 * Cues recorded ahead of the workout: fetched once from a speech server on the home network (the OpenAI speech
 * call, `POST /v1/audio/speech`) and kept in [dir]. During a workout clips are only read from there.
 *
 * packages/cue-voice also takes the whole list (`POST /v1/clips/prepare`) and records it by itself, so it goes on
 * with this Tonal off; the finished clips are then only collected. Any other speech server is asked clip by clip.
 */
class CueClips(
    private val dir: File,
    private val client: OkHttpClient,
    private val maxBytes: Long = 200L * 1024 * 1024
) {
    /** The clips for [parts] in order, or null unless every one is here. */
    fun ready(voice: CueVoice, parts: List<String>): List<File>? {
        if (voice == CueVoice.BUILT_IN || parts.isEmpty()) return null
        return parts.map { fileOf(voice, it) }.takeIf { files -> files.all { it.isFile } }
    }

    /**
     * Gets the clips of [lines] that aren't here yet, the first ones first, and drops old ones no line needs.
     * Returns how many are still missing: try again later.
     */
    suspend fun fetch(server: HttpUrl, lines: List<CueLine>): Int = withContext(Dispatchers.IO) {
        val wanted = lines.filter { it.voice != CueVoice.BUILT_IN && canBeRead(it.text) }.distinct().associateWith { fileOf(it.voice, it.text) }
        val now = System.currentTimeMillis()
        val (here, missing) = wanted.entries.partition { it.value.isFile }
        here.forEach { it.value.setLastModified(now) }
        try {
            if (missing.isEmpty()) return@withContext 0
            val listed = missing.take(MAX_LIST)
            val ready = try {
                runInterruptible { prepare(server, listed.map { it.key }) }
            } catch (e: IOException) {
                ensureActive()
                runCatching { Log.w("CueClips", "No clips: $e") }
                return@withContext missing.size
            }
            var failedInARow = 0
            val toGet = if (ready == null) missing else listed.filterIndexed { i, _ -> ready[i] }
            for ((line, file) in toGet) {
                ensureActive()
                try {
                    runInterruptible { download(server, line, file) }
                    failedInARow = 0
                } catch (e: IOException) {
                    ensureActive()
                    runCatching { Log.w("CueClips", "No clip: $e") }
                    if (++failedInARow == 2) break // not reachable: the others would fail too
                }
            }
            missing.count { !it.value.isFile }
        } finally {
            trim(wanted.values.toSet())
        }
    }

    /** Hands the server [lines] to record by itself. Which of them are ready, or null: it can't, ask clip by clip. */
    private fun prepare(server: HttpUrl, lines: List<CueLine>): List<Boolean>? {
        val list = buildJsonObject { put("clips", buildJsonArray { lines.forEach { add(request(it)) } }) }
        val url = server.newBuilder().addPathSegments("v1/clips/prepare").build()
        client.newCall(Request.Builder().url(url).post(list.toString().toRequestBody(JSON)).build()).execute().use { res ->
            if (!res.isSuccessful) return null
            val source = res.body?.source() ?: return null
            if (source.request(MAX_ANSWER_BYTES + 1)) return null
            val answer = source.readUtf8()
            return runCatching { SwonalJson.parseToJsonElement(answer).jsonObject["ready"]!!.jsonArray.map { it.jsonPrimitive.boolean } }
                .getOrNull()?.takeIf { it.size == lines.size }
        }
    }

    private fun request(line: CueLine): JsonObject = buildJsonObject {
        put("model", "kokoro")
        put("input", spoken(line.text))
        put("voice", line.voice.wire)
        put("response_format", "wav")
        put("speed", speedOf(line.text))
    }

    private fun download(server: HttpUrl, line: CueLine, file: File): Boolean {
        val body = request(line).toString().toRequestBody(JSON)
        val url = server.newBuilder().addPathSegments("v1/audio/speech").build()
        client.newCall(Request.Builder().url(url).post(body).build()).execute().use { res ->
            val source = res.body?.source()
            if (!res.isSuccessful || source == null) return false
            if (source.request(MAX_CLIP_BYTES + 1)) return false
            val bytes = source.readByteArray()
            if (bytes.size <= WAV_HEADER_BYTES || String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF") return false
            dir.mkdirs()
            val part = File(dir, file.name + ".part")
            part.writeBytes(bytes)
            if (!part.renameTo(file)) throw IOException("could not keep ${file.name}")
            return true
        }
    }

    /** Over [maxBytes], drops the clips unused the longest, never one in [keep]. */
    private fun trim(keep: Set<File>) {
        val clips = dir.listFiles { f -> f.name.endsWith(".wav") }.orEmpty().sortedBy { it.lastModified() }
        var total = clips.sumOf { it.length() }
        for (clip in clips) {
            if (total <= maxBytes) return
            if (clip in keep) continue
            total -= clip.length()
            clip.delete()
        }
    }

    private fun fileOf(voice: CueVoice, text: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest("${voice.wire}|${speedOf(text)}|${spoken(text)}".toByteArray())
        return File(dir, digest.joinToString("") { "%02x".format(it) } + ".wav")
    }

    /** One line the server refuses would cost the whole list. */
    private fun canBeRead(text: String) = spoken(text).trim().length in 1..MAX_TEXT

    // No weight-off phrase as written: Voice may be listening and would turn it into a weight off
    private fun spoken(text: String) = LocalAiCoachEngine.spokenCoachText(text)

    /** How fast a line is read; 1 is the voices' own pace. Short cues are quick, a longer line needs time to be followed. */
    private fun speedOf(text: String) = if (spoken(text).trim().length > SHORT_LINE) LONG_SPEED else SHORT_SPEED

    private companion object {
        const val SHORT_SPEED = 1.28
        const val LONG_SPEED = 1.1
        /** Characters: about one short sentence, 4 seconds. */
        const val SHORT_LINE = 60
        const val MAX_CLIP_BYTES = 10L * 1024 * 1024
        const val WAV_HEADER_BYTES = 44
        const val MAX_LIST = 1000
        const val MAX_TEXT = 2000
        const val MAX_ANSWER_BYTES = 64L * 1024
        val JSON = "application/json".toMediaType()
    }
}
