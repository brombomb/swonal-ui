package com.swonal.kiosk.layout

import com.swonal.kiosk.model.ArmDemoSwap
import com.swonal.kiosk.model.ArmPositions
import com.swonal.kiosk.model.ArmsAsk
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.ExerciseFields
import com.swonal.kiosk.model.OffTonal
import com.swonal.kiosk.model.SidesLabel

/** What a widget's `when` can ask for, by the name the file uses. [shows] is for the guide's table. */
enum class WhenCondition(val id: String, val shows: String) {
    ARMS_OFF(
        "arms-off",
        "The arms aren't known to be in place for this move, as in the `setup` moment. Also with no live reading. " +
            "Not on a move done off the Tonal"
    ),
    ARMS_MOVING("arms-moving", "An arm reads unlocked. Not without a live reading"),
    EVEN_LIFT(
        "even-lift",
        "The move works both arms together: not alternating, not one side at a time, not off the Tonal. " +
            "Also when no exercise is picked"
    );

    val bit: Int get() = 1 shl ordinal

    companion object {
        fun fromId(id: String): WhenCondition? = values().firstOrNull { it.id == id }
    }
}

/**
 * Which of a screen's widgets with a `when` are to be seen. It only says what is drawn. It runs on every telemetry
 * frame, so it allocates nothing.
 */
class WhenRules(rules: Map<LayoutWidget, Set<WhenCondition>>) {
    /** The widgets with a rule; bit `i` of [shown] is for the `i`th of them. */
    val widgets: List<LayoutWidget> = rules.keys.toList()
    private val needs = IntArray(widgets.size) { i -> rules.getValue(widgets[i]).fold(0) { all, c -> all or c.bit } }

    /** The same rule as for `setup`, in its own instance: a tap on the demo is no reading of the arms. */
    private val arms = ArmDemoSwap()

    /** [armsAsk]: what the arm diagram asks, from a live reading. [armUnlocked] and [evenLift]: [armUnlocked], [isEvenLift]. */
    fun shown(lifterId: String?, exerciseId: String?, armsAsk: ArmsAsk, armUnlocked: Boolean, evenLift: Boolean, nowMs: Long): Int {
        val armsInPlace = arms.showsDemo(lifterId, exerciseId, armsAsk, demoAvailable = true, weightOn = false, nowMs = nowMs)
        var holds = 0
        if (!armsInPlace) holds = holds or WhenCondition.ARMS_OFF.bit
        if (armUnlocked) holds = holds or WhenCondition.ARMS_MOVING.bit
        if (evenLift) holds = holds or WhenCondition.EVEN_LIFT.bit
        var shown = 0
        for (i in needs.indices) if (holds and needs[i] != 0) shown = shown or (1 shl i)
        return shown
    }

    /** The screen went out of sight: the arms have to read right for a while again. */
    fun restartWait() = arms.restartWait()

    companion object {
        /** Whether a live reading has an arm unlocked; [live] false: unknown, so no. */
        fun armUnlocked(live: Boolean, arms: ArmPositions): Boolean = live && (
            arms.height.leftUnlocked || arms.height.rightUnlocked || arms.rotation.leftUnlocked ||
                arms.rotation.rightUnlocked || arms.angle.leftUnlocked || arms.angle.rightUnlocked
            )

        /** Whether a left/right balance can mean something: with no exercise picked it may. */
        fun isEvenLift(exercise: Exercise?): Boolean = exercise == null ||
            (!OffTonal.isOffTonal(exercise) && SidesLabel.sidesOf(exercise) == ExerciseFields.SIDES_TOGETHER)
    }
}
