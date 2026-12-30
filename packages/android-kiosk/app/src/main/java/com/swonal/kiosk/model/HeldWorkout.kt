package com.swonal.kiosk.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

/**
 * A routine put aside by stepping away, to be picked up at the same set: its session stays open and holds the sets
 * done, and nothing of it runs meanwhile, so the next lifter starts clean.
 */
@Serializable
data class HeldWorkout(
    val sessionId: String,
    val templateId: String? = null,
    val name: String,
    /** The steps as they were, so a routine edited meanwhile doesn't move the place. */
    val steps: List<RoutineStep>,
    val stepIdx: Int,
    /** Whose set comes next. */
    val lifterId: String,
    /** Everyone taking turns, in order; empty for one lifter. */
    val turnIds: List<String> = emptyList()
) {
    fun isFor(userId: String?): Boolean = userId != null && (userId == lifterId || userId in turnIds)

    companion object {
        private val listOf = ListSerializer(serializer())

        fun toJson(all: List<HeldWorkout>): String = SwonalJson.encodeToString(listOf, all)

        /** What was saved; nothing from text that can't be read. */
        fun fromJson(text: String?): List<HeldWorkout> =
            text?.let { runCatching { SwonalJson.decodeFromString(listOf, it) }.getOrNull() }.orEmpty()
                .filter { it.stepIdx in it.steps.indices }

        /** [new] joins; an older one of the same lifter gives way (returned second). */
        fun add(all: List<HeldWorkout>, new: HeldWorkout): Pair<List<HeldWorkout>, List<HeldWorkout>> {
            val (same, others) = all.partition { it.sessionId == new.sessionId || it.lifterId == new.lifterId }
            return others + new to same.filter { it.sessionId != new.sessionId }
        }
    }
}
