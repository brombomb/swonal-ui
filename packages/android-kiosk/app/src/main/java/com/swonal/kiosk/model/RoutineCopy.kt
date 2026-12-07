package com.swonal.kiosk.model

/** Copying a routine to a lifter from the Workout Library (the routine's own lifter gets a duplicate). */
object RoutineCopy {
    /** Added to a copy made for the routine's own lifter, so the two can be told apart in their list. */
    const val DUPLICATE_SUFFIX = " (copy)"

    /** The longest routine name a sync server accepts (server-app `SyncTemplateSchema.name`). */
    const val MAX_NAME_LENGTH = 120

    /**
     * The copy's name: unchanged for another lifter, [DUPLICATE_SUFFIX] added for the routine's own
     * lifter. A duplicate's name is shortened to fit [MAX_NAME_LENGTH] with the suffix, so it can't
     * make a sync push fail.
     */
    fun copyName(name: String, sameLifter: Boolean): String {
        if (!sameLifter) return name
        val room = MAX_NAME_LENGTH - DUPLICATE_SUFFIX.length
        if (name.length <= room) return name + DUPLICATE_SUFFIX
        // Never end on half of a surrogate pair (an emoji, say).
        val base = name.take(room).let { if (it.last().isHighSurrogate()) it.dropLast(1) else it }
        return base + DUPLICATE_SUFFIX
    }

    /** One lifter a routine can be copied to; [duplicate] = the routine's own lifter. */
    data class Target(val userId: String, val name: String, val duplicate: Boolean)

    /** Every other lifter in [users] order, then the routine's own lifter ([ownerId]) last if listed. */
    fun targets(users: List<User>, ownerId: String): List<Target> {
        val others = users.filter { it.id != ownerId }.map { Target(it.id, it.name, duplicate = false) }
        val owner = users.firstOrNull { it.id == ownerId }?.let { Target(it.id, it.name, duplicate = true) }
        return if (owner != null) others + owner else others
    }
}
