package com.swonal.kiosk.model

/**
 * The one-time note a lifter gets when Smart Bar moves start showing the bar total ([BarWeight]): their bar sets
 * from before now read doubled, which is what they lifted, and weights typed from memory need doubling.
 *
 * Shown to a lifter the first time a bar move is the current exercise (picked, or reached in a routine), only if
 * they have a logged set on a bar move, never while the kiosk is locked; OK ([dismiss]) remembers it per lifter
 * and it never shows to them again. A move that isn't a bar move, or a lifter with no bar sets, never gets it.
 * The kiosk shows it over the exercise heading, never over the dial, WEIGHT OFF or the safety banners.
 */
class BarTotalNotice(
    private val isSeen: (userId: String) -> Boolean,
    private val markSeen: (userId: String) -> Unit,
    private val loggedExerciseIds: suspend (userId: String) -> Set<String>
) {
    /** The lifter to show the note to now ([userId] on [exercise], a bar move), or null. */
    suspend fun lifterToNotify(userId: String?, exercise: Exercise?, exercises: List<Exercise>, locked: Boolean): String? {
        if (locked || userId.isNullOrBlank() || !BarWeight.isBarMove(exercise) || isSeen(userId)) return null
        val logged = loggedExerciseIds(userId)
        return userId.takeIf { logged.any { id -> BarWeight.isBarMove(id, exercises) } }
    }

    /** OK tapped: [userId] never sees it again. */
    fun dismiss(userId: String) = markSeen(userId)

    companion object {
        /** The note in the lifter's [unit]: a 40 lb (20 kg) per-arm example and its total. */
        fun text(unit: String): String {
            val (perArm, total, u) = if (Units.isKg(unit)) Triple(20, 40, "kg") else Triple(40, 80, "lb")
            return "Bar moves now show the total on the bar, like stock Tonal. Your past bar sets show doubled " +
                "($perArm → $total $u total) and pull the same as before. Typing weights from memory? " +
                "Double your old swonal numbers."
        }
    }
}
