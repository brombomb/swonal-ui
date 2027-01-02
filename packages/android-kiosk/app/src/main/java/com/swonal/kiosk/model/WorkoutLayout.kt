package com.swonal.kiosk.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * How one optional card on the workout screen is shown. [footprint] orders the modes by how much
 * room they take: a layout may only keep a card at its default size or make it smaller (see
 * [WorkoutCard]), so no setting can take room away from the load dial.
 */
enum class CardMode(val wire: String, val footprint: Int) {
    SHOWN("shown", 2),
    COMPACT("compact", 1),

    /** The card is gone from the screen and opens from a small top-bar button instead. */
    BUTTON("button", 1),
    HIDDEN("hidden", 0);

    companion object {
        fun fromWire(value: String?): CardMode? = values().firstOrNull { it.wire == value }
    }
}

/**
 * The optional cards a lifter can show, shrink or hide. This list is the whole allow-list: the load
 * dial (WEIGHT ON/OFF), cable bars, ±weight buttons, rest timer, safety/queued/boot banners,
 * Complete & Log Set, Finish and the mode buttons have no entry, so no stored layout, sync payload
 * or bug can reach them. [views] names the layout ids each card controls (checked against
 * [SAFETY_SPINE_VIEWS] and `activity_kiosk.xml` by unit tests). The first of [modes] is today's
 * layout and the default.
 */
enum class WorkoutCard(
    val wire: String,
    val title: String,
    val modes: List<CardMode>,
    val views: Set<String>
) {
    LAST_TIME("lastTime", "\"Last time\" line", listOf(CardMode.SHOWN, CardMode.HIDDEN), setOf("tvLastTime")),
    PR_LINE("prLine", "PR & overload line", listOf(CardMode.SHOWN, CardMode.HIDDEN), setOf("prBadgePill", "overloadReadyPill")),
    SYMMETRY("symmetry", "Form symmetry", listOf(CardMode.SHOWN, CardMode.HIDDEN), setOf("symmetryColumn")),
    VELOCITY("velocity", "Velocity (VBT)", listOf(CardMode.SHOWN, CardMode.HIDDEN), setOf("velocityColumn")),
    UP_NEXT("upNext", "Up Next", listOf(CardMode.SHOWN, CardMode.COMPACT, CardMode.HIDDEN), setOf("upNextCard")),
    PROGRESS("routineProgress", "Routine progress", listOf(CardMode.SHOWN, CardMode.COMPACT, CardMode.HIDDEN), setOf("routineProgressStrip")),
    COACH("coach", "AI coach bar", listOf(CardMode.SHOWN, CardMode.HIDDEN), setOf("inlineCoachRow")),
    AUDIO("audio", "Audio bar (volume + Voice)", listOf(CardMode.SHOWN, CardMode.BUTTON, CardMode.HIDDEN), setOf("deviceVolumeRow"));

    val defaultMode: CardMode get() = modes.first()

    fun label(mode: CardMode): String = when (mode) {
        CardMode.SHOWN -> "Shown"
        CardMode.COMPACT -> "Compact"
        CardMode.BUTTON -> "Speaker button"
        CardMode.HIDDEN -> "Hidden"
    }

    companion object {
        fun fromWire(value: String?): WorkoutCard? = values().firstOrNull { it.wire == value }

        /**
         * Layout ids that must stay exactly as they are, whatever the lifter's layout: WEIGHT OFF
         * and everything needed to run or stop a set. No [WorkoutCard] may name one of them.
         */
        val SAFETY_SPINE_VIEWS: Set<String> = setOf(
            "mainColumn",
            "topStatusBar",
            "btnHardwareStatus",
            "queuedWorkoutBanner",
            "warningStack",
            "safetyCutoutBanner",
            "motorUnreachableBanner",
            "bootMotorNoticeBanner",
            "startPointBanner",
            "centerLoadStage",
            "loadDialView",
            "leftCableBar",
            "rightCableBar",
            "btnStepMinusLarge",
            "btnStepMinusSmall",
            "btnStepPlusSmall",
            "btnStepPlusLarge",
            "restTimerOverlay",
            "setControlDeck",
            "btnCompleteSet",
            "btnCancelAutoComplete",
            "btnFinishWorkout",
            "btnModeStandard",
            "btnModeSpotter",
            "btnModeBurnout",
            "btnModeEccentric",
            "btnModeChains",
            "btnModeSmartFlex",
            "modifierControlRow",
            "authLockScrim"
        )
    }
}

/**
 * One lifter's workout-screen layout: a mode per [WorkoutCard]. Only cards set away from their
 * default are kept, so two layouts that look the same are equal, and [DEFAULT] (today's screen)
 * is the empty layout.
 */
class WorkoutLayout private constructor(
    private val modes: Map<WorkoutCard, CardMode>,
    val compactModeIcons: Boolean = false
) {

    fun modeOf(card: WorkoutCard): CardMode = modes[card] ?: card.defaultMode

    fun isShown(card: WorkoutCard): Boolean = modeOf(card) == CardMode.SHOWN
    fun isHidden(card: WorkoutCard): Boolean = modeOf(card) == CardMode.HIDDEN

    val isDefault: Boolean get() = modes.isEmpty() && !compactModeIcons

    /**
     * Whether the screen offers the Voice toggle (in the dock's audio row, or behind the speaker
     * button): Voice is only started while it does. Behind the speaker button the toggle is in the
     * popup, which opens only while the weight is confirmed off, so mid-set Voice may keep running
     * until then (it only sends speech to the coach, which suggests and never acts).
     */
    val offersVoiceToggle: Boolean get() = !isHidden(WorkoutCard.AUDIO)

    /** This layout with [card] set to [mode]; a mode the card doesn't offer is refused. */
    fun with(card: WorkoutCard, mode: CardMode): WorkoutLayout {
        require(mode in card.modes) { "${card.wire} has no ${mode.wire} mode" }
        return of(modes + (card to mode), compactModeIcons)
    }

    /** This layout with compact monotone icon lift modes enabled or disabled. */
    fun withCompactModeIcons(enabled: Boolean): WorkoutLayout = of(modes, enabled)

    /** The next mode in [card]'s list (wrapping round to the default), as the Settings row cycles. */
    fun cycle(card: WorkoutCard): WorkoutLayout {
        val list = card.modes
        val next = list[(list.indexOf(modeOf(card)) + 1) % list.size]
        return with(card, next)
    }

    /** Cards set away from their default, in [WorkoutCard] order. */
    fun changedCards(): List<WorkoutCard> = WorkoutCard.values().filter { it in modes }

    override fun equals(other: Any?): Boolean =
        other is WorkoutLayout && other.modes == modes && other.compactModeIcons == compactModeIcons

    override fun hashCode(): Int = 31 * modes.hashCode() + compactModeIcons.hashCode()

    override fun toString(): String {
        val parts = changedCards().map { "${it.wire}=${modes.getValue(it).wire}" } +
            if (compactModeIcons) listOf("compactModeIcons=true") else emptyList()
        return "WorkoutLayout(" + parts.joinToString() + ")"
    }

    companion object {
        val DEFAULT = WorkoutLayout(emptyMap(), false)

        /** Builds a layout, dropping default modes and any mode a card doesn't offer (it stays default). */
        fun of(modes: Map<WorkoutCard, CardMode>, compactModeIcons: Boolean = false): WorkoutLayout {
            val kept = modes.filter { (card, mode) -> mode != card.defaultMode && mode in card.modes }
            return if (kept.isEmpty() && !compactModeIcons) DEFAULT else WorkoutLayout(kept, compactModeIcons)
        }
    }
}

/**
 * Stored form of a [WorkoutLayout]: `{"v":1,"cards":{"upNext":{"mode":"hidden"}}}`, only non-default
 * cards. [decode] never throws: anything it can't read (corrupt JSON, wrong shape, an unknown
 * version, an oversized value) is today's layout, and an unknown card or mode leaves that card at
 * its default, so an older kiosk reading a newer layout still shows a safe screen.
 */
object WorkoutLayoutCodec {
    const val VERSION = 1

    /**
     * The size cap, as the server's: a value's compact JSON (`JSON.stringify` there, [JsonObject.toString]
     * here) of at most this many characters. A full layout is well under 1 KiB. This kiosk makes and
     * sends values within it, and its embedded API accepts values within it, as the server does.
     */
    const val MAX_CHARS = 4096

    /**
     * What this kiosk accepts from a sync pull and reads: [MAX_CHARS] plus headroom, as the two
     * serializers can count the same value slightly differently, so a value the server accepted is
     * never refused here.
     */
    const val MAX_WIRE_CHARS = MAX_CHARS + 512

    private val json = Json { ignoreUnknownKeys = true }

    fun encode(layout: WorkoutLayout): String = buildJsonObject {
        put("v", VERSION)
        put("cards", buildJsonObject {
            layout.changedCards().forEach { card ->
                put(card.wire, buildJsonObject { put("mode", layout.modeOf(card).wire) })
            }
        })
        if (layout.compactModeIcons) put("compactModeIcons", true)
    }.toString()

    /**
     * [encode], keeping what this version can't read from [keepFrom] (the value stored before the
     * edit): cards it doesn't know, and a known card's mode it doesn't offer while [layout] leaves
     * that card at its default. So a lifter's edit here never drops what a newer kiosk or Companion
     * set. Only from a [VERSION] value; [DEFAULT] (Reset) should be encoded without one.
     */
    fun encode(layout: WorkoutLayout, keepFrom: String?): String {
        val stored = wireObjectOrNull(keepFrom) ?: return encode(layout)
        val base = stored.takeIf { versionOf(it) == VERSION.toLong() }?.get("cards") as? JsonObject
        if (base == null) {
            logDiscard("a version ${versionOf(stored)} layout this kiosk can't read was replaced by a version $VERSION one")
            return encode(layout)
        }
        val changed = layout.changedCards()
        val merged = buildJsonObject {
            put("v", VERSION)
            put("cards", buildJsonObject {
                changed.forEach { card -> put(card.wire, buildJsonObject { put("mode", layout.modeOf(card).wire) }) }
                for ((key, value) in base) {
                    val card = WorkoutCard.fromWire(key)
                    if (card == null || (card !in changed && readableMode(card, value) == null)) put(key, value)
                }
            })
            if (layout.compactModeIcons) put("compactModeIcons", true)
            for ((key, value) in stored) {
                if (key != "v" && key != "cards" && key != "compactModeIcons") put(key, value)
            }
        }.toString()
        if (merged.length <= MAX_CHARS) return merged
        logDiscard("cards this kiosk can't show were dropped: kept, the layout would pass $MAX_CHARS characters")
        return encode(layout)
    }

    private fun logDiscard(what: String) {
        runCatching { android.util.Log.w("WorkoutLayoutCodec", "Workout Screen edit: $what") }
    }

    /**
     * [raw] if it is a Workout Screen value at all, as stored and synced: a JSON object of at most
     * [maxChars] characters with a whole-number `v` of 1 or more and an object `cards`. Its content
     * is kept as it is (a newer version's cards, modes and fields too); [decode] reads what this
     * version knows. Null for anything else.
     */
    fun wireObjectOrNull(raw: String?, maxChars: Int = MAX_WIRE_CHARS): JsonObject? {
        if (raw.isNullOrBlank() || raw.length > maxChars * 2) return null
        val root = runCatching { json.parseToJsonElement(raw) }.getOrNull() as? JsonObject ?: return null
        return root.takeIf { isWireValue(it, maxChars) }
    }

    /** [value] as stored ([wireObjectOrNull]'s rules), or null if it isn't a Workout Screen value. */
    fun normalizeWire(value: kotlinx.serialization.json.JsonElement?, maxChars: Int = MAX_WIRE_CHARS): String? =
        (value as? JsonObject)?.takeIf { isWireValue(it, maxChars) }?.toString()

    /** [raw] as stored ([wireObjectOrNull]'s rules), or null if it isn't a Workout Screen value. */
    fun normalizeWire(raw: String?, maxChars: Int = MAX_WIRE_CHARS): String? = wireObjectOrNull(raw, maxChars)?.toString()

    /**
     * The size is measured on the compact form (whitespace in [raw] doesn't count), as the server does. A
     * lone surrogate (half a UTF-16 pair) is refused, as on the server: there JSON.stringify counts it as 6
     * characters, here as 1, so the two size rules would differ.
     */
    private fun isWireValue(obj: JsonObject, maxChars: Int): Boolean {
        val version = versionOf(obj)
        if (version == null || version < 1 || obj["cards"] !is JsonObject) return false
        val compact = obj.toString()
        return compact.length <= maxChars && !hasLoneSurrogate(compact)
    }

    private fun hasLoneSurrogate(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (Character.isHighSurrogate(ch)) {
                if (i + 1 >= text.length || !Character.isLowSurrogate(text[i + 1])) return true
                i += 2
                continue
            }
            if (Character.isLowSurrogate(ch)) return true
            i++
        }
        return false
    }

    private fun versionOf(obj: JsonObject): Long? = (obj["v"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

    /** The mode this version shows for [card] from a stored entry, or null if it can't read one. */
    private fun readableMode(card: WorkoutCard, entry: kotlinx.serialization.json.JsonElement): CardMode? {
        val modeWire = ((entry as? JsonObject)?.get("mode") as? JsonPrimitive)?.takeIf { it.isString }?.content
        return CardMode.fromWire(modeWire)?.takeIf { it in card.modes }
    }

    fun decode(raw: String?): WorkoutLayout {
        // Read up to [MAX_WIRE_CHARS], the size this kiosk stores from a pull.
        val root = wireObjectOrNull(raw) ?: return WorkoutLayout.DEFAULT
        val version = (root["v"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
        if (version != VERSION) return WorkoutLayout.DEFAULT
        val cards = root["cards"] as? JsonObject ?: return WorkoutLayout.DEFAULT
        val modes = LinkedHashMap<WorkoutCard, CardMode>()
        for ((key, value) in cards) {
            val card = WorkoutCard.fromWire(key) ?: continue
            val modeWire = ((value as? JsonObject)?.get("mode") as? JsonPrimitive)
                ?.takeIf { it.isString }?.content
            val mode = CardMode.fromWire(modeWire) ?: continue
            modes[card] = mode
        }
        val compactModeIcons = (root["compactModeIcons"] as? JsonPrimitive)?.booleanOrNull == true
        return WorkoutLayout.of(modes, compactModeIcons)
    }
}

/**
 * Holds layout changes back while the weight is on: the screen only re-lays itself out with the
 * weight off, so nothing moves under a lifter mid-set. [offer] is called with the lifter's current
 * layout on every state update and on every weight-off; while the weight is engaged (callers pass
 * the kiosk's own check, `frame.weightEnabled || repo.isWeightCurrentlyEngaged()`, which counts stale
 * live telemetry as engaged) it keeps [applied] and remembers the newest wish in [pending].
 */
class WorkoutLayoutGate(initial: WorkoutLayout = WorkoutLayout.DEFAULT) : WeightOffGate<WorkoutLayout>(initial)

/**
 * [WorkoutLayoutGate]'s rule for any shown state of the workout screen: [applied] changes only when
 * [offer] is told the weight is off; with it engaged (or not confirmed off) the newest wish waits
 * in [pending]. MainActivity also holds whether the AI coach bar shows in one, so a coach set up or
 * removed mid-set adds or removes the bar only once the weight is off.
 */
open class WeightOffGate<T>(initial: T) {
    var applied: T = initial
        private set
    var pending: T? = null
        private set

    /** Returns true when [applied] changed and the screen should re-render. */
    fun offer(desired: T, weightEngaged: Boolean): Boolean {
        if (desired == applied) {
            pending = null
            return false
        }
        if (weightEngaged) {
            pending = desired
            return false
        }
        applied = desired
        pending = null
        return true
    }
}
