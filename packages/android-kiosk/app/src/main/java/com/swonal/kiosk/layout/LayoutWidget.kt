package com.swonal.kiosk.layout

import com.swonal.kiosk.model.WorkoutCard

/** The parts of the workout screen a layout file can fill, by the name the file uses. */
enum class LayoutArea(val id: String) {
    /** One bar across the top: up to [ScreenLayoutCodec.MAX_BAR_ITEMS] widgets side by side. */
    TOP("top"),

    /** Rows above the dial. */
    UPPER("upper"),

    /** Widgets under each other, left of the dial. */
    LEFT("left"),

    /** Widgets under each other, right of the dial. */
    RIGHT("right"),

    /** One widget that draws on both sides of the dial. */
    EDGES("edges"),

    /** Rows below the dial. */
    LOWER("lower"),

    /** Rows at the bottom of the screen. */
    BOTTOM("bottom");

    companion object {
        /** `back` is an area in the file too, but holds a [BackLayer] instead of widgets. */
        const val BACK = "back"

        fun fromId(id: String): LayoutArea? = values().firstOrNull { it.id == id }
    }
}

/** What is going on in the workout; a layout may fill its areas differently at each. */
enum class LayoutMoment(val id: String) {
    /**
     * Weight off, and the arms aren't known to be where this move wants them. A file without this moment has [READY]'s
     * screen here ([LayoutScreens.at]).
     */
    SETUP("setup"),

    /** Weight off, the arms right, nothing counted yet. */
    READY("ready"),

    /** Weight on, or the app can't tell. */
    LIFTING("lifting"),

    /** Weight off, with reps waiting to be logged (also timed and off-Tonal moves). */
    SET("set"),

    /** The rest timer is running or has just run out. */
    REST("rest");

    companion object {
        val WEIGHT_OFF: Set<LayoutMoment> = setOf(SETUP, READY, SET, REST)

        fun fromId(id: String): LayoutMoment? = values().firstOrNull { it.id == id }
    }
}

/** What a layout must do with a widget. */
sealed class LayoutLevel {
    /** Must be on the screen itself, not behind a panel's button, at each of [moments]. */
    data class OnScreen(val moments: Set<LayoutMoment>) : LayoutLevel()

    /** Must be on the screen or in a panel (one tap away) at each of [moments]. */
    data class Reachable(val moments: Set<LayoutMoment> = LayoutMoment.WEIGHT_OFF) : LayoutLevel()

    object Optional : LayoutLevel()
}

/**
 * One way a widget can be drawn. [minWidthDp] x [minHeightDp] is the smallest size it can still be read
 * and tapped at (without its card's padding, taken from today's screen on a 1080x1920 display at 213 dpi), and [areas] is where it can go. In [LayoutArea.EDGES], [minWidthDp] is the width of each side.
 * A version that isn't one box, or is itself a button for more, can't go [inPanel].
 */
data class WidgetVersion(
    val id: String,
    val minWidthDp: Int,
    val minHeightDp: Int,
    val areas: Set<LayoutArea>,
    val inPanel: Boolean = true
)

private val BAR = setOf(LayoutArea.TOP)
private val ROWS = setOf(LayoutArea.UPPER, LayoutArea.LOWER, LayoutArea.BOTTOM)
private val SIDES = setOf(LayoutArea.LEFT, LayoutArea.RIGHT)

/** A version that goes in the rows above and below the dial. */
private fun rows(id: String, minWidthDp: Int, minHeightDp: Int) = listOf(WidgetVersion(id, minWidthDp, minHeightDp, ROWS))

/**
 * Every widget a layout can place: the whole allow-list. The weight control isn't one (a layout only names
 * how it looks and where it sits, [WeightControl], so no file can leave it out or cover it), and neither are the warnings,
 * which the app draws itself in every layout.
 *
 * [views] are the ids the widget owns in `activity_kiosk.xml`; the first is its main view. Unit tests hold
 * them to that file, to [WorkoutCard] and to [WorkoutCard.SAFETY_SPINE_VIEWS]. [card] is the lifter's own
 * show/hide setting for the widget, which stays on top of any layout. The first of [versions] is what a
 * file gets by naming only the widget. The tables in `docs/LAYOUTS.md` are generated from this list.
 */
enum class LayoutWidget(
    val id: String,
    val shows: String,
    val level: LayoutLevel,
    val versions: List<WidgetVersion>,
    val views: List<String>,
    val card: WorkoutCard? = null
) {
    // Required
    EXERCISE(
        "exercise", "Exercise name, set number, target",
        LayoutLevel.OnScreen(setOf(LayoutMoment.SETUP, LayoutMoment.READY, LayoutMoment.LIFTING, LayoutMoment.SET)),
        rows("full", 300, 110),
        listOf("tvExerciseTitle", "tvRoutinePill", "tvMuscleGroup", "tvSidesTag", "tvExerciseSubtitle")
    ),
    REPS(
        "reps", "Reps done, and −1/+1 to correct them after the set",
        LayoutLevel.OnScreen(setOf(LayoutMoment.LIFTING, LayoutMoment.SET)),
        rows("row", 360, 68),
        listOf("tvCompletedReps", "tvRepsLabel", "tvLighterReps", "btnRepMinus", "btnRepPlus", "tvTargetReps")
    ),
    LOG_SET(
        "log-set", "Complete & Log Set, and stopping the automatic log",
        LayoutLevel.OnScreen(setOf(LayoutMoment.SET)),
        rows("button", 244, 52),
        listOf("btnCompleteSet", "btnCancelAutoComplete")
    ),
    REST(
        "rest", "Rest countdown, +15 s, skip",
        LayoutLevel.OnScreen(setOf(LayoutMoment.REST)),
        rows("bar", 360, 56),
        listOf("restTimerOverlay")
    ),
    WEIGHT_STEPS(
        "weight-steps", "−5, −1, +1, +5",
        // Also while lifting, so a lifter can always go lighter.
        LayoutLevel.Reachable(LayoutMoment.values().toSet()),
        rows("row", 440, 54),
        listOf("btnStepMinusLarge", "btnStepMinusSmall", "tvWeightCenterInfo", "btnStepPlusSmall", "btnStepPlusLarge")
    ),
    MODES(
        "modes", "Standard, Eccentric, Chains, Smart Flex, Spotter, Burnout, and the mode's percentage",
        LayoutLevel.Reachable(),
        // row: six buttons of 72 dp with the "+" and the gaps, under the description and percentage lines.
        rows("buttons", 300, 218) + rows("row", 490, 114),
        listOf(
            "btnModeStandard", "btnModeEccentric", "btnModeChains", "btnModeSmartFlex", "btnModeSpotter", "btnModeBurnout",
            "tvModeDescription", "tvModeHeader", "tvAssistHeader", "modifierControlRow", "experimentalModesRow"
        )
    ),
    ATTACHMENT(
        "attachment", "Bar, Handles, Rope, Straps",
        LayoutLevel.Reachable(),
        rows("buttons", 280, 48),
        listOf("btnAccBar", "btnAccHandles", "btnAccRope", "btnAccStraps")
    ),
    NAVIGATE(
        "navigate", "Previous, next, routines and exercises, and today's routine",
        LayoutLevel.Reachable(),
        rows("row", 320, 40),
        listOf("btnWorkoutLibrary", "btnPrevExercise", "btnNextExercise", "btnTodayRoutine", "btnFreeLiftSide")
    ),
    FINISH(
        "finish", "Finish the workout",
        LayoutLevel.Reachable(),
        listOf(WidgetVersion("button", 96, 52, ROWS + SIDES)),
        listOf("btnFinishWorkout")
    ),
    LIFTER(
        "lifter", "Who's lifting, switching, and taking turns",
        LayoutLevel.Reachable(),
        listOf(WidgetVersion("bar", 220, 48, BAR)),
        listOf("profilePillsContainer", "btnPartnerMode")
    ),
    STATUS(
        "status", "Whether the Tonal is connected",
        LayoutLevel.Reachable(),
        listOf(WidgetVersion("dot", 40, 48, BAR)),
        listOf("btnHardwareStatus")
    ),
    MENU(
        "menu", "Calendar, phone, friends, history, settings",
        LayoutLevel.Reachable(),
        listOf(WidgetVersion("bar", 330, 48, BAR)),
        listOf("btnCalendar", "btnCompanionQr", "btnSwocial", "btnHistory", "btnQuickPrefs")
    ),

    // Optional
    DEMO(
        "demo", "Exercise video or picture",
        LayoutLevel.Optional,
        rows("card", 330, 200),
        listOf("formDemoCard", "btnCloseFormDemo", "tvCenteredStepStatus", "btnRestoreFormDemo")
    ),
    CABLE_BARS(
        "cable-bars", "How far each cable is pulled",
        LayoutLevel.Optional,
        listOf(WidgetVersion("bars", 100, 220, setOf(LayoutArea.EDGES), inPanel = false)),
        listOf("leftCableBar", "rightCableBar")
    ),
    ARM_SETUP(
        "arm-setup", "Where the arms should be",
        LayoutLevel.Optional,
        rows("diagram", 280, 102),
        listOf("btnArmSync", "armSetupDiagram")
    ),
    LAST_TIME(
        "last-time", "What you did last time",
        LayoutLevel.Optional,
        rows("line", 240, 20),
        listOf("tvLastTime"),
        WorkoutCard.LAST_TIME
    ),
    RECORDS(
        "records", "Personal record, and \"ready for more weight\"",
        LayoutLevel.Optional,
        rows("line", 240, 34),
        listOf("prBadgePill", "prCelebrationPill", "overloadReadyPill"),
        WorkoutCard.PR_LINE
    ),
    SYMMETRY(
        "symmetry", "Left/right balance",
        LayoutLevel.Optional,
        rows("bar", 300, 65),
        listOf("symmetryColumn"),
        WorkoutCard.SYMMETRY
    ),
    SPEED(
        "speed", "Lifting speed and fatigue",
        LayoutLevel.Optional,
        rows("card", 300, 65),
        listOf("velocityColumn"),
        WorkoutCard.VELOCITY
    ),
    QUESTION(
        "question", "How you feel before a routine, and how hard an exercise was: one question at a time, for the coach",
        LayoutLevel.Optional,
        rows("card", 360, 100),
        listOf("coachQuestion")
    ),
    UP_NEXT(
        "up-next", "The next exercise",
        LayoutLevel.Optional,
        rows("card", 240, 50) + rows("compact", 240, 32),
        listOf("upNextCard"),
        WorkoutCard.UP_NEXT
    ),
    PROGRESS(
        "progress", "Blocks, rounds and sets done and left",
        LayoutLevel.Optional,
        // full: the header, the bar and one row of chips; compact: one line. As RoutineProgressStripView draws them.
        rows("full", 360, 150) + rows("compact", 360, 36),
        listOf("routineProgressStrip"),
        WorkoutCard.PROGRESS
    ),
    PROGRAM(
        "program", "Where you are in a program",
        LayoutLevel.Optional,
        rows("strip", 360, 56),
        listOf("programStrip")
    ),
    HEART_RATE(
        "heart-rate", "Heart rate from a wearable",
        LayoutLevel.Optional,
        rows("button", 240, 48),
        listOf("btnHeartRatePill")
    ),
    MUSIC(
        "music", "What's playing, and controls",
        LayoutLevel.Optional,
        rows("bar", 480, 48),
        listOf("musicPlayerRow", "musicErrorRow")
    ),
    AUDIO(
        "audio", "Volume and Voice",
        LayoutLevel.Optional,
        rows("bar", 480, 48) + WidgetVersion("button", 48, 48, BAR, inPanel = false),
        listOf("deviceVolumeRow", "btnAudioControls"),
        WorkoutCard.AUDIO
    ),
    COACH(
        "coach", "AI coach",
        LayoutLevel.Optional,
        rows("bar", 360, 48),
        listOf("inlineCoachRow"),
        WorkoutCard.COACH
    );

    val defaultVersion: WidgetVersion get() = versions.first()

    fun version(id: String): WidgetVersion? = versions.firstOrNull { it.id == id }

    companion object {
        fun fromId(id: String): LayoutWidget? = values().firstOrNull { it.id == id }
    }
}

/**
 * The looks of the weight control the format names. A layout picks one; it can't bring its own, because the weight
 * control runs the motor. [status] is for the guide's table. [hasSteps]: it has − and + of its own, so a layout
 * needn't place [LayoutWidget.WEIGHT_STEPS].
 */
enum class WeightStyle(val id: String, val shows: String, val status: String, val hasSteps: Boolean = false) {
    CLASSIC("classic", "Today's dial, with the WEIGHT ON/OFF pill", "Today"),
    TAP("tap", "Tap the middle for on/off, drag the ring to set the weight", "Planned (#455)"),
    BUTTONS("buttons", "A small dial with − and + built in", "Planned", hasSteps = true),
    NUMERIC("numeric", "No ring: a big weight number and an ON/OFF control", "Planned"),
    BAR("bar", "A low strip with the weight and ON/OFF", "Planned");

    companion object {
        fun fromId(id: String): WeightStyle? = values().firstOrNull { it.id == id }
    }
}

enum class WeightPlace(val id: String) {
    MIDDLE("middle"),
    LOW("low"),

    /** A strip along the bottom; only for [WeightStyle.BAR]. */
    BAR("bar");

    companion object {
        fun fromId(id: String): WeightPlace? = values().firstOrNull { it.id == id }
    }
}

enum class WeightSurface(val id: String) {
    SOLID("solid"),

    /** What is behind shows through; the weight number and WEIGHT OFF stay opaque. */
    TRANSLUCENT("translucent");

    companion object {
        fun fromId(id: String): WeightSurface? = values().firstOrNull { it.id == id }
    }
}

/** A passive visual drawn behind the weight readout. It never takes touches. */
enum class WeightInside(val id: String) {
    NONE("none"),
    SYMMETRY("symmetry"),
    REP_POWER("rep-power"),
    TEMPO("tempo");

    companion object {
        fun fromId(id: String): WeightInside? = values().firstOrNull { it.id == id }
    }
}
