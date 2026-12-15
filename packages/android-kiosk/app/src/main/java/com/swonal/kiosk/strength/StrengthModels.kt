package com.swonal.kiosk.strength

import com.swonal.kiosk.db.history.HistoryRules

/*
 * The Strength Score contract: the types the scoring engine reads and returns. The score is a
 * report-only, just-for-fun number computed from logged sets; it never changes any weight.
 */

/** The three parts of the Strength Score, in display order. */
enum class StrengthRegion(val label: String) { UPPER("Upper body"), LOWER("Lower body"), CORE("Core") }

/**
 * Muscle groups, in region order (deliberately not History's MUSCLE_GROUP_ORDER, which puts Core before
 * the legs); each belongs to one region. Labels are History's display groups.
 */
enum class StrengthGroup(val region: StrengthRegion, val label: String) {
    CHEST(StrengthRegion.UPPER, "Chest"), BACK(StrengthRegion.UPPER, "Back"),
    SHOULDERS(StrengthRegion.UPPER, "Shoulders"), ARMS(StrengthRegion.UPPER, "Arms"),
    LEGS_SQUAT(StrengthRegion.LOWER, HistoryRules.LEGS_SQUAT), LEGS_HINGE(StrengthRegion.LOWER, HistoryRules.LEGS_HINGE),
    CORE(StrengthRegion.CORE, "Core")
}

/** Why a move the lifter did doesn't count. */
enum class NotScoredReason { BODYWEIGHT, OFF_TONAL, TIMED, OTHER_GROUP, NO_WEIGHT, UNKNOWN_EXERCISE }

/**
 * Engine input: the heaviest weight (lb, as logged) the lifter lifted for exactly [reps] completed reps
 * (raw, not capped or halved) of one exercise in one workout.
 */
data class StrengthSetRow(val sessionId: String, val startedMs: Long, val exerciseId: String, val reps: Int, val weightLb: Double)

/** Engine input: what the engine needs to know about an exercise row (as stored now). */
data class StrengthExercise(
    val id: String, val name: String?, val catalogKey: String?, val muscleGroup: String?,
    val accessory: String?, val place: String?, val sides: String?, val tracking: String?
)

/** A score; [regions] and [groups] hold only trained parts, in enum order. */
data class StrengthScore(val overall: Int, val regions: Map<StrengthRegion, Int>, val groups: Map<StrengthGroup, Int>)

/**
 * The score right after one workout that had a counted set (above 0 lb) of a scored move. [trained] holds the
 * groups that workout had a counted set of; the score's other parts are held from earlier workouts.
 */
data class StrengthPoint(val sessionId: String, val startedMs: Long, val score: StrengthScore, val trained: Set<StrengthGroup>)

/** One exercise the lifter did: its current points, or why it doesn't count. */
data class StrengthMoveScore(
    val exerciseId: String, val name: String?, val group: StrengthGroup?, val notScored: NotScoredReason?,
    /** Rounded move points; null when not scored. */ val points: Int?,
    /** Best estimated 1RM over its last workouts (lb), the value [points] comes from; null when not scored. */ val strengthLb: Double?,
    /** Workouts with a row of it (scored moves: with a counted row). */ val workouts: Int
)

/** Everything the UI shows. [current] is null when nothing the lifter did is scored. */
data class StrengthReport(val current: StrengthScore?, val history: List<StrengthPoint>, val moves: List<StrengthMoveScore>)
