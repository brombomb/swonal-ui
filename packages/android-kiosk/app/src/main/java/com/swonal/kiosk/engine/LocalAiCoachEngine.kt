package com.swonal.kiosk.engine

import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.model.BarWeight
import com.swonal.kiosk.model.CoachAskResponse
import com.swonal.kiosk.model.CoachConfig
import com.swonal.kiosk.model.CoachProviderOption
import com.swonal.kiosk.model.CoachSuggestedAction
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.WeightLimits
import com.swonal.kiosk.net.SwonalTlsConfig
import com.swonal.kiosk.util.SecretCipher
import com.swonal.kiosk.util.UrlSecurity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.floor

@Serializable
data class StoredAiCoachConfig(
    val provider: String = "local",
    val model: String = LocalAiCoachEngine.DEFAULT_LOCAL_MODEL,
    val apiKeyEnc: String? = null,
    val baseUrl: String? = null
)

@Serializable
data class CoachTestResult(
    val ok: Boolean,
    val provider: String,
    val model: String,
    val latencyMs: Long,
    val reply: String? = null,
    val error: String? = null
)

@Serializable
data class ExtendedCoachSuggestedAction(
    val type: String,
    val deltaLb: Double? = null,
    val targetLb: Double? = null,
    val mode: String? = null,
    val exerciseQuery: String? = null,
    val enabled: Boolean? = null,
    val label: String = "",
    /**
     * A spoken weight step larger than the most a coach step may change, or a spoken weight outside
     * the range the motor allows, brought inside it.
     */
    val capped: Boolean = false
)

/**
 * Serverless on-device AI Coach:
 * - Deterministic voice-command parser (weights, modes, next/prev exercise, rest, engage/disengage)
 * - Offline heuristic strength coach using local PRs, sessions, and VBT drop
 * - Direct BYOK HTTPS/LAN execution (OpenAI, Anthropic, Google Gemini, Ollama) with TLS root CAs for API 23
 */
class LocalAiCoachEngine(
    private val db: SwonalDatabase,
    private val cipher: SecretCipher,
    tlsConfig: SwonalTlsConfig? = null,
    httpClientOverride: OkHttpClient? = null
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val client: OkHttpClient = httpClientOverride ?: OkHttpClient.Builder().apply {
        connectTimeout(5, TimeUnit.SECONDS)
        readTimeout(10, TimeUnit.SECONDS)
        writeTimeout(10, TimeUnit.SECONDS)
        callTimeout(11, TimeUnit.SECONDS)
        dns(UrlSecurity.createSafeDns(allowLoopback = false))
        followRedirects(false)
        followSslRedirects(false)
        if (tlsConfig != null) {
            sslSocketFactory(tlsConfig.sslSocketFactory, tlsConfig.trustManager)
        }
    }.build()

    private val ollamaClient: OkHttpClient = httpClientOverride ?: client.newBuilder()
        .dns(UrlSecurity.createSafeDns(allowLoopback = true))
        .build()

    private suspend fun loadStored(): StoredAiCoachConfig {
        val raw = db.getSetting(SETTING_AI_COACH) ?: return StoredAiCoachConfig()
        return runCatching { SwonalJson.decodeFromString<StoredAiCoachConfig>(raw) }
            .getOrDefault(StoredAiCoachConfig())
    }

    private fun decryptKey(stored: StoredAiCoachConfig): String {
        val enc = stored.apiKeyEnc?.takeIf { it.isNotBlank() } ?: return ""
        return cipher.decrypt(enc).orEmpty()
    }

    suspend fun getPublicConfig(): CoachConfig {
        val st = loadStored()
        val key = decryptKey(st)
        val effBase = st.baseUrl?.takeIf { it.isNotBlank() }
            ?: if (st.provider == "ollama") "http://localhost:11434" else null
        return CoachConfig(
            provider = st.provider,
            model = st.model.ifBlank { defaultModelFor(st.provider) },
            hasApiKey = key.isNotBlank(),
            keyHint = if (key.isNotBlank()) "••••${key.takeLast(4)}" else null,
            baseUrl = effBase,
            supportedProviders = SUPPORTED_PROVIDERS
        )
    }

    suspend fun setConfig(
        provider: String? = null,
        model: String? = null,
        apiKey: String? = null,
        baseUrl: String? = null,
        clearApiKey: Boolean = false
    ): CoachConfig {
        val cur = loadStored()
        val nextProvider = provider?.trim()?.lowercase(Locale.US)
            ?.takeIf { it in setOf("local", "openai", "anthropic", "gemini", "ollama") }
            ?: cur.provider
        val providerChanged = nextProvider != cur.provider
        val nextModel = when {
            !model.isNullOrBlank() -> model.trim().take(120)
            providerChanged || cur.model.isBlank() -> defaultModelFor(nextProvider)
            else -> cur.model
        }
        val nextKeyEnc = when {
            clearApiKey -> null
            !apiKey.isNullOrBlank() -> cipher.encrypt(apiKey.trim())
            else -> cur.apiKeyEnc
        }
        val nextBase = when {
            baseUrl != null -> sanitizeHttpBaseUrl(baseUrl, allowLoopback = nextProvider == "ollama")
            providerChanged && nextProvider != "ollama" && !cur.baseUrl.isNullOrBlank() ->
                runCatching { sanitizeHttpBaseUrl(cur.baseUrl, allowLoopback = false) }.getOrNull()
            else -> cur.baseUrl
        }
        val updated = StoredAiCoachConfig(nextProvider, nextModel, nextKeyEnc, nextBase?.takeIf { it.isNotBlank() })
        db.setSetting(SETTING_AI_COACH, SwonalJson.encodeToString(updated))
        return getPublicConfig()
    }

    suspend fun testConnection(): CoachTestResult {
        val st = loadStored()
        val start = System.currentTimeMillis()
        if (st.provider == "local") {
            return CoachTestResult(
                ok = true,
                provider = "local",
                model = st.model.ifBlank { DEFAULT_LOCAL_MODEL },
                latencyMs = System.currentTimeMillis() - start,
                reply = "Built-in Local Heuristic Coach is ready offline (PR lookups, VBT fatigue cues, and voice commands active)."
            )
        }
        val res = callExternalProvider(
            st,
            "You are Swonal Coach. Reply in one short sentence confirming connection.",
            "Connection self-test from Swonal Settings.",
            "Respond with \"Swonal Coach ready.\""
        )
        val latency = System.currentTimeMillis() - start
        return if (res.first != null) {
            CoachTestResult(ok = true, provider = st.provider, model = st.model, latencyMs = latency, reply = res.first)
        } else {
            CoachTestResult(ok = false, provider = st.provider, model = st.model, latencyMs = latency, error = res.second ?: "Unknown AI provider error")
        }
    }

    suspend fun ask(
        userId: String,
        prompt: String,
        exerciseName: String? = null,
        currentWeightLb: Double? = null,
        repCount: Int? = null,
        meanVelocity: Double? = null,
        velocityDropPct: Double? = null,
        weightLimits: WeightLimits = WeightLimits.DEFAULT,
        barTotal: Boolean = false
    ): CoachAskResponse {
        val out = askDetailed(userId, prompt, exerciseName, currentWeightLb, repCount, meanVelocity, velocityDropPct, weightLimits, barTotal)
        return CoachAskResponse(
            provider = out.provider,
            model = out.model,
            reply = out.reply,
            suggestedAction = out.suggestedAction?.let {
                CoachSuggestedAction(type = it.type, deltaLb = it.deltaLb, weightLb = it.targetLb, label = it.label)
            }
        )
    }

    suspend fun askFullJson(
        userId: String,
        prompt: String,
        exerciseName: String? = null,
        currentWeightLb: Double? = null,
        repCount: Int? = null,
        meanVelocity: Double? = null,
        velocityDropPct: Double? = null,
        weightLimits: WeightLimits = WeightLimits.DEFAULT,
        barTotal: Boolean = false
    ): JsonObject {
        val out = askDetailed(userId, prompt, exerciseName, currentWeightLb, repCount, meanVelocity, velocityDropPct, weightLimits, barTotal)
        return buildJsonObject {
            put("provider", out.provider)
            put("model", out.model)
            put("reply", out.reply)
            if (out.fallbackReason != null) put("fallbackReason", out.fallbackReason)
            if (out.suggestedAction != null) {
                val a = out.suggestedAction
                put("suggestedAction", buildJsonObject {
                    put("type", a.type)
                    a.deltaLb?.let { put("deltaLb", it) }
                    a.targetLb?.let { put("targetLb", it) }
                    a.mode?.let { put("mode", it) }
                    a.exerciseQuery?.let { put("exerciseQuery", it) }
                    a.enabled?.let { put("enabled", it) }
                    put("label", a.label)
                })
            } else {
                put("suggestedAction", kotlinx.serialization.json.JsonNull)
            }
        }
    }

    data class DetailedAskResult(
        val provider: String,
        val model: String,
        val reply: String,
        val fallbackReason: String?,
        val suggestedAction: ExtendedCoachSuggestedAction?
    )

    /**
     * The coach's answer to [prompt]. Its suggested action is what the lifter's words ask for
     * ([detectVoiceCommand]; a weight target kept inside [weightLimits]), whichever provider answers.
     * The built-in coach's reply to a command never says it was done: it says what tapping the
     * suggestion does or which kiosk control to tap (the kiosk applies a weight step, a weight target
     * or a rest skip only on a tap of the suggestion, and drops every other command), in words
     * [detectVoiceCommand] doesn't read as a command, so Voice hearing the reply asks for nothing.
     *
     * On a Smart Bar move ([barTotal], [BarWeight]) the lifter sees bar totals: a spoken weight is a total
     * ([barTotalCommand]), and the replies and the coach's context say totals. The suggested action's numbers
     * stay per arm, as everything the kiosk sends.
     */
    private suspend fun askDetailed(
        userId: String,
        prompt: String,
        exerciseName: String?,
        currentWeightLb: Double?,
        repCount: Int?,
        meanVelocity: Double?,
        velocityDropPct: Double?,
        weightLimits: WeightLimits,
        barTotal: Boolean = false
    ): DetailedAskResult {
        val st = loadStored()
        val user = db.getUserById(userId)
        val unit = if (Units.isKg(user?.weightUnit ?: "LB")) "KG" else "LB"
        val prs = db.listPrs(userId).take(6)
        val recentSessions = db.listSessions(userId, limit = 3)
        val action = detectVoiceCommand(prompt, defaultUnit = unit, barTotal = barTotal)?.let { cmd ->
            val target = cmd.targetLb
            if (barTotal) {
                barTotalCommand(cmd, unit, weightLimits)
            } else if (cmd.type == "set_weight_target" && target != null) {
                val inRange = weightLimits.clamp(target)
                cmd.copy(targetLb = inRange, label = weightTargetLabel(inRange, unit), capped = cmd.capped || inRange != target)
            } else {
                cmd
            }
        }

        val contextSummary = listOfNotNull(
            "Lifter: ${user?.name ?: "Athlete"} ($unit).",
            exerciseName?.let { "Active exercise: $it." },
            currentWeightLb?.let {
                if (barTotal) {
                    "Current target weight: ${BarWeight.compact(it, unit, true)} $unit total on the bar " +
                        "(${Units.formatCompactWeight(it, unit)} $unit per arm)."
                } else {
                    "Current target weight: ${Units.formatCompactWeight(it, unit)} $unit."
                }
            },
            repCount?.let { "Current set reps: $it." },
            if (meanVelocity != null && meanVelocity > 0) "Velocity: ${String.format(Locale.US, "%.1f", meanVelocity)} cm/s." else null,
            if (velocityDropPct != null && velocityDropPct > 0) "Live velocity drop: ${String.format(Locale.US, "%.0f", velocityDropPct)}%." else null,
            if (prs.isNotEmpty()) {
                "Top PRs: " + prs.joinToString("; ") { p ->
                    "${p.exercise?.name ?: p.exerciseId}: ${Units.formatCompactWeight(p.oneRepMaxEst, unit)} $unit 1RM"
                } + "."
            } else "No PRs logged yet.",
            if (recentSessions.isNotEmpty()) {
                "Recent sessions: " + recentSessions.joinToString("; ") { s ->
                    "${s.template?.name ?: "Free Lift"} (${Units.formatCompactWeight(s.totalVolume, unit, exact = true)} $unit vol)"
                } + "."
            } else null
        ).joinToString(" ")

        val systemPrompt =
            "You are Swonal Coach, a concise, motivating strength coach on a smart cable gym screen. Keep replies under 3 short sentences so they sound great spoken aloud between sets. Always match the user unit."

        var fallbackReason: String? = null
        if (st.provider != "local") {
            val (extReply, extErr) = callExternalProvider(st, systemPrompt, contextSummary, prompt)
            if (extReply != null) {
                return DetailedAskResult(
                    provider = st.provider,
                    model = st.model.ifBlank { defaultModelFor(st.provider) },
                    reply = extReply,
                    fallbackReason = null,
                    suggestedAction = action
                )
            }
            fallbackReason = extErr ?: "${st.provider} did not return a response"
        }

        // Built-in Offline Local Heuristic Coach
        if (action != null) {
            val reply = when (action.type) {
                "set_weight_delta" -> {
                    val d = action.deltaLb ?: 0.0
                    val tap = "Tap the button for ${coachWeightText(abs(d), unit, barTotal = barTotal)} ${if (d > 0) "more" else "less"}."
                    // On a bar move the cap is on what was said, the total ([barTotalCommand]): "20 LB TOTAL".
                    val cap = coachWeightText(MAX_VOICE_DELTA_LB / BarWeight.factor(barTotal), unit, barTotal = barTotal)
                    if (action.capped) "Coach steps are capped at $cap. $tap" else tap
                }
                "set_weight_target" -> action.targetLb?.let { lb ->
                    val tap = "Tap to set ${coachWeightText(lb, unit, exact = false, barTotal = barTotal)}."
                    val range = if (barTotal) weightLimits.barTotalRangeLabel(unit) else weightLimits.rangeLabel(unit)
                    if (action.capped) "The dial allows $range. $tap" else tap
                } ?: COACH_DIAL_CHANGE_REPLY
                // The button's name only: "eccentric mode" would read as the command again.
                "set_mode" -> "Tap ${modeButtonName(action.mode)} in the mode row."
                // Each names the dial status its tap needs ([COACH_DIAL_ENGAGE_REPLY]). No weight-off or
                // weight-on phrase: Voice would act on it, or ask again.
                "set_weight_enabled" -> if (action.enabled == true) COACH_DIAL_ENGAGE_REPLY else COACH_DIAL_RELEASE_REPLY
                "toggle_weight" -> COACH_DIAL_TOGGLE_REPLY
                // In a routine these buttons read Next Step / Prev Step.
                "next_exercise" -> "Tap Next to move on."
                "prev_exercise" -> "Tap Prev to go back."
                // The lifter's words, unless Voice hearing them back would read a command in them.
                "select_exercise" -> "Tap Routines & Exercises to pick ${action.exerciseQuery}."
                    .takeIf { detectVoiceCommand(it, unit) == null && !isDisengageCommand(it) }
                    ?: "Tap Routines & Exercises to pick it."
                "complete_set" -> "Tap Complete to log the set."
                "skip_rest" -> "Tap the button to end your rest."
                // Not the label: Voice hearing it back could read the command again.
                else -> "Use the kiosk controls for that."
            }
            return DetailedAskResult("local", DEFAULT_LOCAL_MODEL, reply, fallbackReason, action)
        }

        val q = prompt.lowercase(Locale.US)
        if (q.contains("pr") || q.contains("record") || q.contains("best")) {
            val top = prs.firstOrNull()
            val msg = if (top != null) {
                "${user?.name ?: "Your"} top recorded PR is ${top.exercise?.name ?: "this lift"} at ${Units.formatCompactWeight(top.oneRepMaxEst, unit)} $unit estimated 1RM."
            } else {
                "You haven't logged a PR yet—complete a working set to set your baseline."
            }
            return DetailedAskResult("local", DEFAULT_LOCAL_MODEL, msg, fallbackReason, null)
        }

        if (velocityDropPct != null && velocityDropPct >= 25.0) {
            return DetailedAskResult(
                "local",
                DEFAULT_LOCAL_MODEL,
                "Velocity dropped ${String.format(Locale.US, "%.0f", velocityDropPct)}% on ${exerciseName ?: "this set"}—rack the weight or switch to Spotter mode to protect form.",
                fallbackReason,
                null
            )
        }

        val lastVol = recentSessions.firstOrNull()?.totalVolume ?: 0.0
        val defaultReply = "${user?.name ?: "Athlete"}, you're set at ${coachWeightText(currentWeightLb ?: 45.0, unit, exact = false, barTotal = barTotal)}" +
            "${exerciseName?.let { " on $it" } ?: ""}. Last session volume was ${Units.formatCompactWeight(lastVol, unit, exact = true)} $unit—keep eccentric tempo smooth and brace your core."
        return DetailedAskResult("local", DEFAULT_LOCAL_MODEL, defaultReply, fallbackReason, null)
    }

    private suspend fun callExternalProvider(
        st: StoredAiCoachConfig,
        systemPrompt: String,
        contextSummary: String,
        userPrompt: String
    ): Pair<String?, String?> = withContext(Dispatchers.IO) {
        val key = decryptKey(st)
        val model = st.model.ifBlank { defaultModelFor(st.provider) }
        val base = st.baseUrl?.trim()?.removeSuffix("/") ?: ""
        runCatching {
            when (st.provider) {
                "openai" -> {
                    if (key.isBlank()) return@withContext null to "OpenAI API key is required"
                    val url = if (base.isNotBlank()) "$base/chat/completions" else "https://api.openai.com/v1/chat/completions"
                    val body = buildJsonObject {
                        put("model", model)
                        put("max_tokens", 180)
                        put("messages", buildJsonArray {
                            add(buildJsonObject { put("role", "system"); put("content", "$systemPrompt\nContext: $contextSummary") })
                            add(buildJsonObject { put("role", "user"); put("content", userPrompt) })
                        })
                    }
                    val req = Request.Builder()
                        .url(url)
                        .header("Authorization", "Bearer $key")
                        .post(SwonalJson.encodeToString(body).toRequestBody(jsonMediaType))
                        .build()
                    client.newCall(req).execute().use { resp ->
                        val raw = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) return@use null to "OpenAI HTTP ${resp.code}: ${raw.take(160)}"
                        val el = SwonalJson.parseToJsonElement(raw).jsonObject
                        val text = el["choices"]?.jsonArray?.firstOrNull()?.jsonObject
                            ?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull?.trim()
                        if (!text.isNullOrBlank()) text to null else null to "OpenAI returned an empty reply"
                    }
                }
                "anthropic" -> {
                    if (key.isBlank()) return@withContext null to "Anthropic API key is required"
                    val url = if (base.isNotBlank()) "$base/v1/messages" else "https://api.anthropic.com/v1/messages"
                    val body = buildJsonObject {
                        put("model", model)
                        put("max_tokens", 180)
                        put("system", "$systemPrompt\nContext: $contextSummary")
                        put("messages", buildJsonArray {
                            add(buildJsonObject { put("role", "user"); put("content", userPrompt) })
                        })
                    }
                    val req = Request.Builder()
                        .url(url)
                        .header("x-api-key", key)
                        .header("anthropic-version", "2023-06-01")
                        .post(SwonalJson.encodeToString(body).toRequestBody(jsonMediaType))
                        .build()
                    client.newCall(req).execute().use { resp ->
                        val raw = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) return@use null to "Anthropic HTTP ${resp.code}: ${raw.take(160)}"
                        val el = SwonalJson.parseToJsonElement(raw).jsonObject
                        val text = el["content"]?.jsonArray?.firstOrNull()?.jsonObject
                            ?.get("text")?.jsonPrimitive?.contentOrNull?.trim()
                        if (!text.isNullOrBlank()) text to null else null to "Anthropic returned an empty reply"
                    }
                }
                "gemini" -> {
                    if (key.isBlank()) return@withContext null to "Gemini API key is required"
                    val url = if (base.isNotBlank()) {
                        "$base/v1beta/models/${java.net.URLEncoder.encode(model, "UTF-8")}:generateContent"
                    } else {
                        "https://generativelanguage.googleapis.com/v1beta/models/${java.net.URLEncoder.encode(model, "UTF-8")}:generateContent"
                    }
                    val body = buildJsonObject {
                        put("contents", buildJsonArray {
                            add(buildJsonObject {
                                put("parts", buildJsonArray {
                                    add(buildJsonObject { put("text", "$systemPrompt\nContext: $contextSummary\nUser: $userPrompt") })
                                })
                            })
                        })
                    }
                    val req = Request.Builder()
                        .url(url)
                        .header("x-goog-api-key", key)
                        .post(SwonalJson.encodeToString(body).toRequestBody(jsonMediaType))
                        .build()
                    client.newCall(req).execute().use { resp ->
                        val raw = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) return@use null to "Gemini HTTP ${resp.code}: ${raw.take(160)}"
                        val el = SwonalJson.parseToJsonElement(raw).jsonObject
                        val text = el["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
                            ?.get("content")?.jsonObject?.get("parts")?.jsonArray?.firstOrNull()
                            ?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull?.trim()
                        if (!text.isNullOrBlank()) text to null else null to "Gemini returned an empty reply"
                    }
                }
                "ollama" -> {
                    val url = (base.ifBlank { "http://localhost:11434" }) + "/api/chat"
                    val body = buildJsonObject {
                        put("model", model)
                        put("stream", false)
                        put("messages", buildJsonArray {
                            add(buildJsonObject { put("role", "system"); put("content", "$systemPrompt\nContext: $contextSummary") })
                            add(buildJsonObject { put("role", "user"); put("content", userPrompt) })
                        })
                    }
                    val req = Request.Builder()
                        .url(url)
                        .post(SwonalJson.encodeToString(body).toRequestBody(jsonMediaType))
                        .build()
                    ollamaClient.newCall(req).execute().use { resp ->
                        val raw = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) return@use null to "Ollama HTTP ${resp.code}: ${raw.take(160)}"
                        val el = SwonalJson.parseToJsonElement(raw).jsonObject
                        val text = el["message"]?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull?.trim()
                        if (!text.isNullOrBlank()) text to null else null to "Ollama returned an empty reply"
                    }
                }
                else -> null to null
            }
        }.getOrElse { err ->
            null to (err.message ?: err.javaClass.simpleName)
        }
    }

    private fun sanitizeHttpBaseUrl(raw: String, allowLoopback: Boolean = false): String =
        UrlSecurity.sanitizeExternalUrl(raw, allowLoopback = allowLoopback)

    companion object {
        const val SETTING_AI_COACH = "ai_coach_config_json"
        const val DEFAULT_LOCAL_MODEL = "swonal-local-coach-v1"

        private val NUMBER_WORDS = mapOf(
            "one" to 1.0, "two" to 2.0, "three" to 3.0, "four" to 4.0, "five" to 5.0,
            "six" to 6.0, "seven" to 7.0, "eight" to 8.0, "nine" to 9.0, "ten" to 10.0,
            "eleven" to 11.0, "twelve" to 12.0, "fifteen" to 15.0, "twenty" to 20.0,
            "twenty five" to 25.0, "twenty-five" to 25.0, "thirty" to 30.0,
            "thirty five" to 35.0, "thirty-five" to 35.0, "forty" to 40.0,
            "forty five" to 45.0, "forty-five" to 45.0, "fifty" to 50.0,
            "fifty five" to 55.0, "fifty-five" to 55.0, "sixty" to 60.0,
            "sixty five" to 65.0, "sixty-five" to 65.0, "seventy" to 70.0,
            "seventy five" to 75.0, "seventy-five" to 75.0, "eighty" to 80.0,
            "eighty five" to 85.0, "eighty-five" to 85.0, "ninety" to 90.0,
            "ninety five" to 95.0, "ninety-five" to 95.0, "hundred" to 100.0, "one hundred" to 100.0
        )

        private const val NUMBER_TOKEN =
            "(?:\\d+(?:\\.\\d+)?|twenty[-\\s]five|thirty[-\\s]five|forty[-\\s]five|fifty[-\\s]five|sixty[-\\s]five|seventy[-\\s]five|eighty[-\\s]five|ninety[-\\s]five|one\\s+hundred|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|fifteen|twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety|hundred)"

        private val ADD_REGEX = Regex(
            "(?:add|increase(?:\\s+weight)?(?:\\s+by)?|plus|up(?:\\s+by)?|bump(?:\\s+up)?(?:\\s+by)?|heavier(?:\\s+by)?|raise(?:\\s+weight)?(?:\\s+by)?)\\s+($NUMBER_TOKEN)\\s*(lb|lbs|pound|pounds|kg|kilos)?\\b",
            RegexOption.IGNORE_CASE
        )
        private val DROP_REGEX = Regex(
            "(?:drop|decrease(?:\\s+weight)?(?:\\s+by)?|lower(?:\\s+weight)?(?:\\s+by)?|reduce(?:\\s+weight)?(?:\\s+by)?|minus|subtract|down(?:\\s+by)?|lighter(?:\\s+by)?|remove)\\s+($NUMBER_TOKEN)\\s*(lb|lbs|pound|pounds|kg|kilos)?\\b",
            RegexOption.IGNORE_CASE
        )
        private val TARGET_REGEX = Regex(
            "(?:set\\s+(?:the\\s+)?weight\\s+(?:to\\s+)?|change\\s+(?:the\\s+)?weight\\s+to\\s+|make\\s+(?:it|the\\s+weight)\\s+|weight\\s+to\\s+)($NUMBER_TOKEN)\\s*(lb|lbs|pound|pounds|kg|kilos)?\\b",
            RegexOption.IGNORE_CASE
        )
        /**
         * Phrases asking for the weight off: [isDisengageCommand], [detectVoiceCommand]'s `set_weight_enabled`
         * false, and what [spokenCoachText] keeps out of coach playback.
         */
        private val DISENGAGE_PHRASES = listOf(
            "weight off", "turn weight off", "turn off weight", "stop weight", "rack weight", "rack it",
            "kill weight", "drop load", "emergency stop", "disable weight", "load off"
        )
        /** [DISENGAGE_PHRASES] in lowercased command text ([normalizeCommandText]), words split by whitespace. */
        private val DISENGAGE_REGEX = Regex(
            "\\b(?:" + DISENGAGE_PHRASES.joinToString("|") { it.split(' ').joinToString("\\s+") } + ")\\b"
        )
        private val TRAILING_PUNCTUATION_REGEX = Regex("[.!?]+$")
        /**
         * [DISENGAGE_PHRASES] in reply text ([spokenCoachText]), as a listener hears them: in any case; with
         * any run of characters other than letters and digits, or none, between the words ("Weight-off",
         * "weight. Off", "WeightOff", a no-break space); and with no letter right before or after the phrase
         * (so "_rack it_" and "5weight off" match, "bodyweight off" doesn't). This rewrites more than commands
         * on purpose ("Take the load off" too): replacing too much only changes what is said.
         */
        private val SPOKEN_DISENGAGE_REGEX = Regex(
            "(?<!\\p{L})(?:" +
                DISENGAGE_PHRASES.joinToString("|") { it.split(' ').joinToString("[^\\p{L}\\p{N}]*") } +
                ")(?!\\p{L})",
            RegexOption.IGNORE_CASE
        )
        /**
         * Soft hyphen (U+00AD) and the zero-width space, non-joiner, word joiner and no-break space (U+200B,
         * U+200C, U+2060, U+FEFF): text-to-speech doesn't say them, so inside a word they could hide a phrase.
         */
        private val SILENT_CHARACTER_REGEX = Regex("[\\u00AD\\u200B\\u200C\\u2060\\uFEFF]")
        /**
         * Said in place of a weight-off phrase; it refers to the motor, not to letting go of the handles.
         * No phrase ends with its first word ("motor") or starts with its last ("off"), so it can't join a
         * neighbouring word into a phrase. Keep that true if it changes: "weight release", say, would make
         * "stop weight release" from "Stop, rack it".
         */
        private const val SPOKEN_DISENGAGE_REPLACEMENT = "motor off"

        /*
         * What a tap on the load dial does depends on what it shows ([dialTapAction]): with the weight off
         * ("TARGET" under the number), a tap on the number opens the keypad and anywhere else engages; with the
         * weight on ("APPLIED"), any tap releases; with no motor status ("STATUS UNKNOWN", "--"), any tap is
         * WEIGHT OFF. So each reply below names the label its tap needs, as the dial prints it, and none
         * suggests an engage while the status is unknown. The labels, not the pill's words: "weight" next to
         * "on" or "off", even as "the weight is off", is one dropped word from a phrase Voice acts on.
         */
        /** Engage: only from a dial reading TARGET, away from the number (which opens the keypad). */
        const val COACH_DIAL_ENGAGE_REPLY =
            "When the kiosk's dial reads TARGET under the number, tap it away from the number to engage."
        /** Release: a tap on a dial reading APPLIED, or STATUS UNKNOWN, where any tap is WEIGHT OFF. */
        const val COACH_DIAL_RELEASE_REPLY =
            "When the kiosk's dial reads APPLIED or STATUS UNKNOWN under the number, tap it to release."
        const val COACH_DIAL_TOGGLE_REPLY =
            "When the kiosk's dial reads TARGET under the number, tap it away from the number to engage; when it reads APPLIED, tap it to release."
        /**
         * A weight change: the weight step buttons or the number (the keypad), both only while the dial reads
         * TARGET: the steppers, and the EXTRA LOAD buttons beside them, change the load live while it reads
         * APPLIED, and a tap just off the number engages. No button labels ("+5" read aloud would be heard as
         * a weight step). Reached only for a weight target with no weight.
         */
        const val COACH_DIAL_CHANGE_REPLY =
            "When the kiosk's dial reads TARGET under the number, change the weight with the weight step buttons or by tapping the number."
        /** The most one coach weight step changes the load, either way (the kiosk's cap too). */
        const val MAX_VOICE_DELTA_LB = 20.0
        private val SELECT_EX_REGEX = Regex(
            "^(?:switch\\s+(?:exercise\\s+|workout\\s+|movement\\s+)?to|change\\s+(?:exercise\\s+|workout\\s+|movement\\s+)?to|select\\s+exercise|load\\s+exercise|start\\s+exercise|do)\\s+(.+)$",
            RegexOption.IGNORE_CASE
        )

        val SUPPORTED_PROVIDERS = listOf(
            CoachProviderOption("local", "Built-In Local Coach (No Key)"),
            CoachProviderOption("openai", "OpenAI (BYOK)"),
            CoachProviderOption("anthropic", "Anthropic Claude (BYOK)"),
            CoachProviderOption("gemini", "Google Gemini (BYOK)"),
            CoachProviderOption("ollama", "Ollama (Local LLM)")
        )

        fun defaultModelFor(provider: String): String = when (provider.lowercase(Locale.US)) {
            "openai" -> "gpt-4o-mini"
            "anthropic" -> "claude-3-5-haiku-latest"
            "gemini" -> "gemini-2.5-flash"
            "ollama" -> "llama3.2"
            else -> DEFAULT_LOCAL_MODEL
        }

        private fun parseSpokenNumber(token: String): Double? {
            val cleaned = token.trim().lowercase(Locale.US)
            if (cleaned.isEmpty()) return null
            NUMBER_WORDS[cleaned]?.let { return it }
            val num = cleaned.toDoubleOrNull() ?: return null
            return if (num > 0.0) num else null
        }

        private fun resolveSpokenUnit(rawSuffix: String?, defaultUnit: String): String {
            val s = rawSuffix?.trim()?.lowercase(Locale.US).orEmpty()
            return when {
                s == "kg" || s == "kilos" -> "KG"
                s == "lb" || s == "lbs" || s == "pound" || s == "pounds" -> "LB"
                else -> if (Units.isKg(defaultUnit)) "KG" else "LB"
            }
        }

        private fun roundHalfLb(lb: Double): Double =
            kotlin.math.round(lb * 2.0) / 2.0

        /**
         * [spokenVal] in [unit] as pounds, to the nearest half pound; a bar total ([barTotal]) down to a whole
         * pound, so the half the motor gets is never more than half of what was said.
         */
        private fun spokenLb(spokenVal: Double, unit: String, barTotal: Boolean = false): Double {
            val lb = if (unit == "KG") spokenVal * Units.KG_TO_LB else spokenVal
            return if (barTotal) floor(lb + 1e-6) else roundHalfLb(lb)
        }

        private fun toCanonicalDeltaLb(spokenVal: Double, unit: String, barTotal: Boolean = false): Double =
            spokenLb(spokenVal, unit, barTotal).coerceIn(0.5, MAX_VOICE_DELTA_LB)

        /**
         * [weightLb] as the coach shows it to a lifter who uses [unit]: "5 LB", or kg. A step ([exact])
         * shows kg to the tenth ("2.3 KG"), so a half-pound step never reads as 0 kg; a weight
         * (`exact = false`) is rounded as the dial and its range show it.
         */
        fun coachWeightText(weightLb: Double, unit: String, exact: Boolean = true, barTotal: Boolean = false): String =
            "${BarWeight.compact(weightLb, unit, barTotal, exact)} ${BarWeight.unitLabel(unit, barTotal)}"

        /**
         * [cmd] ([detectVoiceCommand], which reads a spoken weight as the weight to send) heard on a Smart Bar
         * move, where the lifter sees and says bar totals: its weight becomes per arm, rounded down so twice it
         * never exceeds what was said ([BarWeight.perArmFromShown]; a step's size the same way, at least 0.5 lb),
         * and its label says the total. The coach's step cap still applies to what was said. Other commands as
         * they are.
         */
        fun barTotalCommand(
            cmd: ExtendedCoachSuggestedAction,
            unit: String,
            limits: WeightLimits = WeightLimits.DEFAULT
        ): ExtendedCoachSuggestedAction {
            val delta = cmd.deltaLb
            val target = cmd.targetLb
            return when {
                cmd.type == "set_weight_delta" && delta != null -> {
                    val perArm = (floor(abs(delta) + 1e-6) / BarWeight.FACTOR).coerceAtLeast(0.5)
                    val signed = if (delta < 0) -perArm else perArm
                    val text = coachWeightText(perArm, unit, barTotal = true).lowercase(Locale.US)
                    cmd.copy(deltaLb = signed, label = if (signed > 0) "Add +$text" else "Drop -$text")
                }
                cmd.type == "set_weight_target" && target != null -> {
                    val perArm = BarWeight.perArmFromShown(target, "LB", bar = true, limits = limits)
                    cmd.copy(
                        targetLb = perArm,
                        label = "Set Weight to ${coachWeightText(perArm, unit, exact = false, barTotal = true).lowercase(Locale.US)}",
                        capped = cmd.capped || BarWeight.shownLb(perArm, true) != floor(target + 1e-6)
                    )
                }
                else -> cmd
            }
        }

        private fun weightTargetLabel(targetLb: Double, unit: String): String =
            "Set Weight to ${coachWeightText(targetLb, unit, exact = false).lowercase(Locale.US)}"

        /** The kiosk's mode-row button for [mode] ([detectVoiceCommand]'s `set_mode`). */
        private fun modeButtonName(mode: String?): String = when (mode) {
            "ECCENTRIC" -> "Eccentric"
            "CHAINS" -> "Chains"
            "SPOTTER" -> "Spotter"
            "BURNOUT" -> "Burnout"
            "SMART_FLEX" -> "Smart Flex"
            else -> "Standard"
        }

        /** A spoken target within 5-200 lb, or within the bar totals 10-400 lb ([barTotal]), halved later. */
        private fun toCanonicalTargetLb(spokenVal: Double, unit: String, barTotal: Boolean = false): Double {
            val f = BarWeight.factor(barTotal)
            return spokenLb(spokenVal, unit, barTotal).coerceIn(Units.MIN_WEIGHT_LB * f, Units.MAX_WEIGHT_LB * f)
        }

        /** [prompt] trimmed and lowercased, without trailing sentence punctuation, as the command regexes expect. */
        private fun normalizeCommandText(prompt: String): String =
            prompt.trim().lowercase(Locale.US).replace(TRAILING_PUNCTUATION_REGEX, "")

        /**
         * Whether [prompt] asks for the weight off anywhere in it ("weight off", "emergency stop", "rack it",
         * "kill weight", ...), also next to another command ("next set rack it"), for which
         * [detectVoiceCommand] may return the other command.
         */
        fun isDisengageCommand(prompt: String): Boolean = DISENGAGE_REGEX.containsMatchIn(normalizeCommandText(prompt))

        /**
         * [reply] as the kiosk says it aloud: each listed weight-off phrase ([DISENGAGE_PHRASES]) that isn't
         * part of a longer word, in any case and with any non-letter, non-digit characters (or none) between
         * its words, becomes "motor off", so coach playback doesn't say a listed phrase as written. This works
         * on the text only: a recognizer may still hear a listed phrase in other speech (a near-homophone, or
         * "bodyweight off"), which can only request a release. Other requests ("add 5 pounds") are spoken as
         * written. Soft hyphens and the zero-width characters in [SILENT_CHARACTER_REGEX] are dropped first.
         * Only what is spoken changes; the reply shown stays as it is, and nothing holds back or delays a
         * lifter's own "weight off".
         */
        fun spokenCoachText(reply: String): String =
            SPOKEN_DISENGAGE_REGEX.replace(SILENT_CHARACTER_REGEX.replace(reply, ""), SPOKEN_DISENGAGE_REPLACEMENT)

        /**
         * The command in [prompt]. A weight is read in pounds as said; with [barTotal] (a Smart Bar move) a
         * target may go up to the bar total's range, for [barTotalCommand] to halve.
         */
        fun detectVoiceCommand(prompt: String, defaultUnit: String = "LB", barTotal: Boolean = false): ExtendedCoachSuggestedAction? {
            val q = normalizeCommandText(prompt)
            ADD_REGEX.find(q)?.let { m ->
                val rawNum = parseSpokenNumber(m.groupValues[1]) ?: return@let
                val unit = resolveSpokenUnit(m.groupValues.getOrNull(2), defaultUnit)
                val deltaLb = toCanonicalDeltaLb(rawNum, unit, barTotal)
                return ExtendedCoachSuggestedAction(
                    "set_weight_delta",
                    deltaLb = deltaLb,
                    label = "Add +${coachWeightText(deltaLb, defaultUnit).lowercase(Locale.US)}",
                    capped = spokenLb(rawNum, unit, barTotal) > MAX_VOICE_DELTA_LB
                )
            }
            DROP_REGEX.find(q)?.let { m ->
                val rawNum = parseSpokenNumber(m.groupValues[1]) ?: return@let
                val unit = resolveSpokenUnit(m.groupValues.getOrNull(2), defaultUnit)
                val deltaLb = -toCanonicalDeltaLb(rawNum, unit, barTotal)
                return ExtendedCoachSuggestedAction(
                    "set_weight_delta",
                    deltaLb = deltaLb,
                    label = "Drop -${coachWeightText(-deltaLb, defaultUnit).lowercase(Locale.US)}",
                    capped = spokenLb(rawNum, unit, barTotal) > MAX_VOICE_DELTA_LB
                )
            }
            TARGET_REGEX.find(q)?.let { m ->
                val rawNum = parseSpokenNumber(m.groupValues[1]) ?: return@let
                val unit = resolveSpokenUnit(m.groupValues.getOrNull(2), defaultUnit)
                val targetLb = toCanonicalTargetLb(rawNum, unit, barTotal)
                return ExtendedCoachSuggestedAction(
                    "set_weight_target",
                    targetLb = targetLb,
                    label = weightTargetLabel(targetLb, defaultUnit),
                    capped = targetLb != spokenLb(rawNum, unit, barTotal)
                )
            }

            if (Regex("\\b(?:eccentric\\s+mode|switch\\s+to\\s+eccentric|turn\\s+on\\s+eccentric|enable\\s+eccentric)\\b").containsMatchIn(q)) {
                return ExtendedCoachSuggestedAction("set_mode", mode = "ECCENTRIC", label = "Switch to Eccentric Mode")
            }
            if (Regex("\\b(?:chains?\\s+mode|switch\\s+to\\s+chains?|turn\\s+on\\s+chains?|enable\\s+chains?)\\b").containsMatchIn(q)) {
                return ExtendedCoachSuggestedAction("set_mode", mode = "CHAINS", label = "Switch to Chains Mode")
            }
            if (Regex("\\b(?:spotter\\s+mode|switch\\s+to\\s+spotter|turn\\s+on\\s+spotter|enable\\s+spotter)\\b").containsMatchIn(q)) {
                return ExtendedCoachSuggestedAction("set_mode", mode = "SPOTTER", label = "Switch to Spotter Mode")
            }
            if (Regex("\\b(?:burnout\\s+mode|switch\\s+to\\s+burnout|turn\\s+on\\s+burnout|enable\\s+burnout)\\b").containsMatchIn(q)) {
                return ExtendedCoachSuggestedAction("set_mode", mode = "BURNOUT", label = "Switch to Burnout Mode")
            }
            if (Regex("\\b(?:smart\\s*flex\\s+mode|switch\\s+to\\s+smart\\s*flex|turn\\s+on\\s+smart\\s*flex|enable\\s+smart\\s*flex)\\b").containsMatchIn(q)) {
                return ExtendedCoachSuggestedAction("set_mode", mode = "SMART_FLEX", label = "Switch to Smart Flex Mode")
            }
            if (Regex("\\b(?:standard\\s+mode|normal\\s+mode|switch\\s+to\\s+standard|switch\\s+to\\s+normal|turn\\s+on\\s+standard)\\b").containsMatchIn(q)) {
                return ExtendedCoachSuggestedAction("set_mode", mode = "STANDARD", label = "Switch to Standard Mode")
            }
            if (Regex("\\b(?:next\\s+exercise|next\\s+workout|next\\s+movement|skip\\s+exercise|skip\\s+movement)\\b").containsMatchIn(q)) {
                return ExtendedCoachSuggestedAction("next_exercise", label = "Next Exercise")
            }
            if (Regex("\\b(?:prev(?:ious)?\\s+exercise|prev(?:ious)?\\s+workout|prev(?:ious)?\\s+movement|last\\s+exercise|go\\s+back\\s+an?\\s+exercise)\\b").containsMatchIn(q)) {
                return ExtendedCoachSuggestedAction("prev_exercise", label = "Previous Exercise")
            }

            SELECT_EX_REGEX.find(prompt.trim().replace(Regex("[.!?]+$"), ""))?.groupValues?.getOrNull(1)?.trim()?.let { cand ->
                val lower = cand.lowercase(Locale.US)
                val isModeOrWeight = Regex("\\b(?:standard|normal|eccentric|chains?|spotter|burnout|smart\\s*flex)\\b").containsMatchIn(lower) ||
                    Regex("^\\d+\\s*(?:lb|lbs|pound|pounds|kg)?$").matches(lower)
                if (cand.length >= 2 && !isModeOrWeight) {
                    return ExtendedCoachSuggestedAction("select_exercise", exerciseQuery = cand, label = "Switch to $cand")
                }
            }

            if (q.contains("skip rest") || q.contains("end rest") || q.contains("start set now") || q.contains("next set")) {
                return ExtendedCoachSuggestedAction("skip_rest", label = "Skip Rest Timer")
            }
            if (Regex("\\b(?:complete\\s+set|log\\s+set|finish\\s+set|done\\s+with\\s+set|end\\s+set)\\b").containsMatchIn(q)) {
                return ExtendedCoachSuggestedAction("complete_set", label = "Complete & Log Set")
            }
            if (Regex("\\btoggle\\s+weight\\b").containsMatchIn(q)) {
                return ExtendedCoachSuggestedAction("toggle_weight", label = "Toggle Weight")
            }
            if (DISENGAGE_REGEX.containsMatchIn(q)) {
                return ExtendedCoachSuggestedAction("set_weight_enabled", enabled = false, label = "Turn Weight Off")
            }
            if (Regex("\\b(?:weight\\s+on|turn\\s+weight\\s+on|turn\\s+on\\s+weight|start\\s+weight|engage\\s+weight|enable\\s+weight|load\\s+on)\\b").containsMatchIn(q)) {
                return ExtendedCoachSuggestedAction("set_weight_enabled", enabled = true, label = "Turn Weight On")
            }
            return null
        }
    }
}
