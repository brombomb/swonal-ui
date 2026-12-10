package com.swonal.kiosk.net

import com.swonal.kiosk.model.ExercisePref
import com.swonal.kiosk.model.ExerciseSettingsPolicy

/**
 * Every lifter's remembered settings, in memory: the Free Lift row per exercise, the AUTO weight row per
 * exercise and rep goal ([ExercisePref.routineScope], Auto-Adjust Weights) and the attachment each lifter last
 * used per exercise ([ExerciseSettingsPolicy.rememberedAccessories]).
 *
 * The repository's loads (an exercise pick, a lifter switch, the launch restore, a Work-In partner) read it
 * synchronously, under the repository's telemetry lock, where they send the motor its settings and cannot wait
 * for the database. A lift is noted here at once ([note]), in the same locked block that queues its save, so a
 * pick right after a release already sees it, before the save lands.
 *
 * Notes are ordered by lift like the saves ([NewestReleaseTracker]): an older lift's note never replaces a newer
 * one's. A reload from the database ([reload]) never undoes a note made after the read began: each note is
 * stamped with a version, and only keys noted after [version] was read win over what was loaded.
 *
 * Not thread-safe by itself: the repository guards it with its telemetry lock.
 */
class RememberedSettingsCache {
    private val order = NewestReleaseTracker()
    private var version = 0L
    private val freeLift = HashMap<String, ExercisePref>()
    private val attachments = HashMap<String, String>()
    private val freeLiftNotedAt = HashMap<String, Long>()
    private val attachmentNotedAt = HashMap<String, Long>()
    /** AUTO weight rows, by lifter, exercise and rep-goal scope ([routineKey]). */
    private val routineAuto = HashMap<String, ExercisePref>()
    private val routineAutoNotedAt = HashMap<String, Long>()
    /** Per lifter: the version and exercise of their newest Free Lift note. */
    private val newestFreeLiftNote = HashMap<String, Pair<Long, String>>()
    /** Keys (scope and lifter/exercise) whose last save failed ([markUnsaved]): the database row is older than the note. */
    private val unsaved = HashSet<String>()
    /** Whether a [reload] has landed this run ([isRead]). */
    private var read = false

    private fun unsavedKey(userId: String, exerciseId: String, scope: String) = scope + "|" + key(userId, exerciseId)

    private fun key(userId: String, exerciseId: String) = ExerciseSettingsPolicy.rememberedAccessoryKey(userId, exerciseId)

    private fun routineKey(userId: String, exerciseId: String, scope: String) = key(userId, exerciseId) + "|" + scope

    private fun isRoutineScope(scope: String) = scope.startsWith(ExercisePref.routineScope(0).dropLast(1))

    /** The version now: read before a reload's database read, and handed to [reload]. */
    fun version(): Long = version

    /**
     * Whether the saved rows have been read in ([reload]) this run. Until then a row missing here may still be
     * saved: only a note made this run ([note]) is known.
     */
    fun isRead(): Boolean = read

    /**
     * Notes [lift] (its Free Lift row, if it was a Free Lift lift, and its attachment), unless a newer lift was
     * already noted in that scope. Returns whether anything changed.
     */
    fun note(lift: RememberedLift): Boolean {
        var changed = false
        lift.freeLiftPref()?.let { pref ->
            if (order.isCurrent(lift.lifterId, lift.exerciseId, ExercisePref.SCOPE_FREE_LIFT, lift.liftId, lift.logged)) {
                order.record(lift.lifterId, lift.exerciseId, ExercisePref.SCOPE_FREE_LIFT, lift.liftId, lift.logged)
                val k = key(lift.lifterId, lift.exerciseId)
                val v = ++version
                freeLift[k] = pref
                freeLiftNotedAt[k] = v
                newestFreeLiftNote[lift.lifterId] = v to lift.exerciseId
                changed = true
            }
        }
        lift.autoStepOutcome()?.pref?.let { pref ->
            if (order.isCurrent(lift.lifterId, lift.exerciseId, pref.scope, lift.liftId, lift.logged)) {
                order.record(lift.lifterId, lift.exerciseId, pref.scope, lift.liftId, lift.logged)
                val k = routineKey(lift.lifterId, lift.exerciseId, pref.scope)
                routineAuto[k] = pref
                routineAutoNotedAt[k] = ++version
            }
        }
        lift.attachmentPref()?.let { pref ->
            if (order.isCurrent(lift.lifterId, lift.exerciseId, ExercisePref.SCOPE_ATTACHMENT, lift.liftId, lift.logged)) {
                order.record(lift.lifterId, lift.exerciseId, ExercisePref.SCOPE_ATTACHMENT, lift.liftId, lift.logged)
                val k = key(lift.lifterId, lift.exerciseId)
                attachmentNotedAt[k] = ++version
                if (attachments[k] != pref.accessory) {
                    attachments[k] = pref.accessory
                    changed = true
                }
            }
        }
        return changed
    }

    /**
     * The save of [userId]'s [scope] memory on [exerciseId] failed: the database still holds an older row (or
     * none), so a [reload] keeps what is noted here for it until a later save of that scope lands ([markSaved]).
     */
    fun markUnsaved(userId: String, exerciseId: String, scope: String) {
        unsaved.add(unsavedKey(userId, exerciseId, scope))
    }

    /**
     * The save of lift [liftId] ([logged] when it holds the logged reps) of [userId]'s [scope] memory on
     * [exerciseId] landed. The database is the source again for that key only if that lift is still the newest
     * noted in [scope]: an older lift's save (a late logged correction landing after a newer lift's save failed)
     * leaves the database behind the note, so the key stays unsaved.
     */
    fun markSaved(userId: String, exerciseId: String, scope: String, liftId: Long, logged: Boolean) {
        if (order.isCurrent(userId, exerciseId, scope, liftId, logged)) unsaved.remove(unsavedKey(userId, exerciseId, scope))
    }

    /** [userId]'s remembered Free Lift settings on [exerciseId], or null. */
    fun freeLift(userId: String, exerciseId: String): ExercisePref? = freeLift[key(userId, exerciseId)]

    /** [userId]'s remembered AUTO weight row on [exerciseId] at rep goal [targetReps], or null. */
    fun routineAuto(userId: String, exerciseId: String, targetReps: Int): ExercisePref? =
        routineAuto[routineKey(userId, exerciseId, ExercisePref.routineScope(targetReps))]

    /** Each lifter's remembered attachment per exercise, for [KioskUiState.rememberedAccessories]. */
    fun attachments(): Map<String, String> = HashMap(attachments)

    /**
     * The exercise of [userId]'s newest Free Lift note if it was made after [sinceVersion] or its save failed
     * ([markUnsaved]: the database's latest row is older than it), or null.
     */
    fun freeLiftNotedSince(userId: String, sinceVersion: Long): String? =
        newestFreeLiftNote[userId]?.takeIf { (v, exerciseId) ->
            v > sinceVersion || unsavedKey(userId, exerciseId, ExercisePref.SCOPE_FREE_LIFT) in unsaved
        }?.second

    /**
     * Replaces what was loaded with [prefs] (every saved row, read once [versionAtRead] was taken and the saves
     * queued before it had run), keeping only the keys noted since [versionAtRead]: those are newer than the read.
     * A key whose save failed ([markUnsaved]) keeps its note too: the row read is older than it.
     *
     * Reloads can overlap (each refresh runs one) and land in any order. So a note's version is kept after a
     * reload has covered it: an older reload that lands later still sees the note as newer than its own read
     * and keeps it. Each lifter and exercise holds one entry, so this stays small.
     */
    fun reload(prefs: List<ExercisePref>, versionAtRead: Long) {
        val loadedFree = HashMap<String, ExercisePref>()
        for (p in prefs) if (p.scope == ExercisePref.SCOPE_FREE_LIFT) loadedFree[key(p.userId, p.exerciseId)] = p
        val loadedAttachments = ExerciseSettingsPolicy.rememberedAccessories(prefs)
        for ((k, v) in freeLiftNotedAt) {
            if (v > versionAtRead || ExercisePref.SCOPE_FREE_LIFT + "|" + k in unsaved) freeLift[k]?.let { loadedFree[k] = it }
        }
        val loadedRoutine = HashMap<String, ExercisePref>()
        for (p in prefs) if (isRoutineScope(p.scope)) loadedRoutine[routineKey(p.userId, p.exerciseId, p.scope)] = p
        for ((k, v) in routineAutoNotedAt) {
            routineAuto[k]?.let { p ->
                if (v > versionAtRead || unsavedKey(p.userId, p.exerciseId, p.scope) in unsaved) loadedRoutine[k] = p
            }
        }
        routineAuto.clear()
        routineAuto.putAll(loadedRoutine)
        val mergedAttachments = HashMap(loadedAttachments)
        for ((k, v) in attachmentNotedAt) {
            if (v > versionAtRead || ExercisePref.SCOPE_ATTACHMENT + "|" + k in unsaved) attachments[k]?.let { mergedAttachments[k] = it }
        }
        freeLift.clear()
        freeLift.putAll(loadedFree)
        attachments.clear()
        attachments.putAll(mergedAttachments)
        read = true
    }

    companion object {
        /** How many times an AUTO step's weight waiting for a read ([isRead]) has the repository read again. */
        const val READ_RETRIES = 4

        /** The wait before the first of those reads; it doubles before each next one. */
        const val READ_RETRY_MS = 500L
    }
}
