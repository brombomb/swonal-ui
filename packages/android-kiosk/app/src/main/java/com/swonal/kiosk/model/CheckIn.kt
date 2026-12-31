package com.swonal.kiosk.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** How a lifter said they felt before a workout, saved with it (workout_sessions `check_in_json`). Null = not answered. */
@Serializable
data class CheckIn(val sleep: String? = null, val soreness: String? = null, val back: String? = null) {
    val done: Boolean get() = Question.values().all { answer(it) != null }

    fun next(): Question? = Question.values().firstOrNull { answer(it) == null }

    fun answer(q: Question): String? = when (q) {
        Question.SLEEP -> sleep
        Question.SORENESS -> soreness
        Question.BACK -> back
    }

    fun with(q: Question, answer: String): CheckIn = when (q) {
        Question.SLEEP -> copy(sleep = answer)
        Question.SORENESS -> copy(soreness = answer)
        Question.BACK -> copy(back = answer)
    }

    /** [stored] with what it lacks from this one. */
    fun addedTo(stored: CheckIn?): CheckIn =
        if (stored == null) this else CheckIn(stored.sleep ?: sleep, stored.soreness ?: soreness, stored.back ?: back)

    fun toJson(): String = SwonalJson.encodeToString(this)

    /** [answers]: as saved, and as shown. The server takes the same ones (`checkIn.ts`). */
    enum class Question(val ask: String, val answers: List<Pair<String, String>>) {
        SLEEP("How did you sleep?", listOf("bad" to "Badly", "ok" to "OK", "good" to "Well")),
        SORENESS("How sore are you?", listOf("none" to "Not sore", "some" to "A bit", "very" to "Very")),
        BACK("How's your back?", listOf("loose" to "Fine", "a bit tight" to "A bit tight", "tight" to "Tight"))
    }

    companion object {
        fun parse(json: String?): CheckIn? =
            json?.takeIf { it.length <= 500 }?.let { runCatching { SwonalJson.decodeFromString<CheckIn>(it) }.getOrNull() }
                ?.takeIf { c -> Question.values().any { c.answer(it) != null } && Question.values().all { q -> c.answer(q).let { a -> a == null || q.answers.any { it.first == a } } } }
    }
}
