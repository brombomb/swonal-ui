package com.swonal.kiosk.ui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.swonal.kiosk.R
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.history.strengthReportFor
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.User
import com.swonal.kiosk.net.KioskUiState
import com.swonal.kiosk.theme.SwonalFonts
import com.swonal.kiosk.theme.SwonalPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The dumbbell + overall Strength Score on the active lifter's profile pill (docs/history-design.md,
 * Strength Score), read with [strengthReportFor] like the History Strength tab, so the two agree.
 * Report-only: it never changes a weight. Shown only when the lifter has a score; a failed read hides it.
 *
 * Mirrors [StreakFlame]: the badge is added to the pill after the pills are built ([onPillsRebuilt]) and
 * whenever a new score arrives ([show]), never in the pill builder. It always sits after the name and
 * before the flame ("Sam [dumbbell] 512 [flame] 3"), whichever of the two reads lands first: it goes just
 * before the flame when the flame is on the pill, else at the end, and the flame always appends itself.
 */
object StrengthBadge {

    /**
     * What the score depends on. The read uses only the lifter; [setsLogged] (which also moves after
     * History edits, deletes, Undo and sync pulls) and [exercises] (an edited move reclassifies) only
     * trigger a fresh read.
     */
    internal data class Key(val lifterId: String, val setsLogged: Long, val exercises: List<Exercise>)

    /** An overall Strength Score to show for [lifterId]. */
    internal data class Shown(val lifterId: String, val score: Int)

    private const val BADGE_VIEW_TAG = "strength_score"
    private const val ICON_DP = 14
    private const val ICON_GAP_DP = 3
    private const val MARGIN_START_DP = 8
    private const val TEXT_SP = 12f

    internal fun keyOf(activeUser: User?, setsLogged: Long, exercises: List<Exercise>): Key? =
        activeUser?.let { Key(it.id, setsLogged, exercises) }

    internal fun label(score: Int): String = score.toString()

    internal fun description(score: Int): String = "Strength Score $score"

    /** The badge's text and dumbbell tint: the theme's primary text (high contrast on the active pill, light and dark). */
    internal fun badgeColor(palette: SwonalPalette): Int = palette.textPrimary

    /**
     * Where the badge goes on a pill of [childCount] children, with the badge at [badgeIndex] and the
     * streak flame at [flameIndex] (-1: not on this pill). Null keeps a badge that already sits before
     * the flame (or at any place when there is no flame). Otherwise it is the index to add the badge at
     * once it is off the pill: just before the flame, or at the end without one. A badge found after
     * the flame (defensive; never expected) is moved; taking it out leaves the flame's index unchanged.
     */
    internal fun placement(childCount: Int, badgeIndex: Int, flameIndex: Int): Int? {
        val flame = flameIndex.takeIf { it in 0 until childCount } ?: -1
        if (badgeIndex >= 0 && (flame < 0 || badgeIndex < flame)) return null
        val withoutBadge = if (badgeIndex >= 0) childCount - 1 else childCount
        return if (flame >= 0) flame else withoutBadge
    }

    /**
     * The keys from the active lifter, logged-set count and exercise list. Only the lifter's id counts
     * (other profile edits don't re-read); the exercise list counts as a whole.
     */
    internal fun keys(lifter: Flow<User?>, setsLogged: Flow<Long>, exercises: Flow<List<Exercise>>): Flow<Key?> =
        combine(
            lifter.distinctUntilChanged { a, b -> a?.id == b?.id },
            setsLogged,
            exercises.distinctUntilChanged()
        ) { user, n, list -> keyOf(user, n, list) }.distinctUntilChanged()

    /**
     * The score for each new key, by the same rules as [StreakFlame.keyStreaks]: another lifter (or none)
     * clears it at once, before the new read returns; a refresh for the same lifter keeps the score until
     * the new value arrives. A new key cancels the running read without waiting for it (a SQLite read
     * doesn't stop until it finishes, and the clear for another lifter must not wait behind it), so a
     * burst of sets leaves one read that counts; collected on one thread (the main thread), a cancelled
     * read never shows. No score or a failed read hides the badge (never a false number). A closed
     * database ends the read as a cancellation, so the badge already shown stays as it was.
     * [initiallyShownFor] is the lifter whose badge is already on screen (from before a stop), so a
     * restart refreshes it in place instead of blinking it off and on.
     */
    internal fun keyScores(
        keys: Flow<Key?>,
        initiallyShownFor: String? = null,
        lookup: suspend (Key) -> Int?
    ): Flow<Shown?> = channelFlow {
        var shownFor: String? = initiallyShownFor
        var running: Job? = null
        keys.collect { key ->
            running?.cancel()
            if (key == null || key.lifterId != shownFor) {
                shownFor = null
                send(null)
            }
            if (key == null) return@collect
            running = launch {
                val score = try {
                    lookup(key)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                ensureActive()
                shownFor = key.lifterId
                send(score?.let { Shown(key.lifterId, it) })
            }
        }
    }.distinctUntilChanged()

    /**
     * The active lifter's score to show on [container]'s pills; collect right away, in the activity's
     * STARTED scope. No dialog re-check is needed (unlike [StreakFlame]'s switch): every input the read
     * depends on is already in the key, and a restart after a stop reads again.
     */
    internal fun scores(
        container: ViewGroup,
        db: SwonalDatabase,
        uiState: StateFlow<KioskUiState>,
        setsLogged: StateFlow<Long>
    ): Flow<Shown?> {
        val keys = keys(uiState.map { it.activeUser }, setsLogged, uiState.map { it.exercises })
        return keyScores(keys, initiallyShownFor = stateOf(container).shown?.lifterId) { key -> read(db, key) }
    }

    /**
     * The overall score for [key]'s lifter, or null when they have none or the read failed. Started on IO;
     * [strengthReportFor] scores on Default once the database lock is released.
     */
    internal suspend fun read(db: SwonalDatabase, key: Key): Int? =
        withContext(Dispatchers.IO) { db.strengthReportFor(key.lifterId)?.current?.overall }

    /** What the pills were last built for, and the score to show; kept on the pills container. */
    private class PillsState {
        var userIds: List<String> = emptyList()
        var activeId: String? = null
        var shown: Shown? = null
    }

    // The tag key must be an app resource id; the dumbbell's drawable id is used as a tag key nowhere else.
    private fun stateOf(container: ViewGroup): PillsState =
        container.getTag(R.drawable.ic_dumbbell) as? PillsState
            ?: PillsState().also { container.setTag(R.drawable.ic_dumbbell, it) }

    /**
     * Call right after the pills in [container] were rebuilt from [ui]. Either order with
     * [StreakFlame.onPillsRebuilt] gives name → score → flame.
     */
    internal fun onPillsRebuilt(container: ViewGroup, ui: KioskUiState, palette: SwonalPalette) {
        val state = stateOf(container)
        state.userIds = ui.users.map { it.id }
        state.activeId = ui.activeUser?.id
        render(container, state, palette)
    }

    /**
     * Shows [shown] on the active lifter's pill (null: no badge). Called on the main thread by the
     * activity's STARTED-scoped collector, so the activity and its views are alive.
     */
    internal fun show(container: ViewGroup, shown: Shown?, palette: SwonalPalette) {
        val state = stateOf(container)
        state.shown = shown
        render(container, state, palette)
    }

    private fun render(container: ViewGroup, state: PillsState, palette: SwonalPalette) {
        val existing = container.findViewWithTag<TextView>(BADGE_VIEW_TAG)
        // Before the first rebuild activeId is null, so nothing shows; nor for any other lifter.
        val shown = state.shown?.takeIf { it.lifterId == state.activeId }
        val pill = StreakFlame.activePillIndex(container.childCount, state.userIds, state.activeId)
            ?.let { container.getChildAt(it) as? LinearLayout }
        if (shown == null || pill == null) {
            (existing?.parent as? ViewGroup)?.removeView(existing)
            return
        }
        val badgeIndex = if (existing != null && existing.parent === pill) pill.indexOfChild(existing) else -1
        val at = placement(pill.childCount, badgeIndex, flameIndexIn(pill))
        val badge = if (at == null && existing != null) {
            existing
        } else {
            // New, on another pill, or after the flame: (re)added at its place.
            (existing?.parent as? ViewGroup)?.removeView(existing)
            (existing ?: newBadgeView(pill.context)).also { pill.addView(it, at ?: pill.childCount) }
        }
        val text = label(shown.score)
        if (badge.text?.toString() != text) badge.text = text
        badge.contentDescription = description(shown.score)
        val color = badgeColor(palette)
        badge.setTextColor(color)
        badge.compoundDrawablesRelative[0]?.setTint(color)
    }

    /** The streak flame's index among [pill]'s children, or -1 when it isn't on that pill. */
    private fun flameIndexIn(pill: ViewGroup): Int {
        for (i in 0 until pill.childCount) {
            if (pill.getChildAt(i).tag == StreakFlame.FLAME_VIEW_TAG) return i
        }
        return -1
    }

    private fun newBadgeView(context: Context): TextView {
        val d = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val icon = ContextCompat.getDrawable(context, R.drawable.ic_dumbbell)?.mutate()?.apply {
            setBounds(0, 0, dp(ICON_DP), dp(ICON_DP))
        }
        return TextView(context).apply {
            tag = BADGE_VIEW_TAG
            textSize = TEXT_SP
            typeface = SwonalFonts.interBold(context)
            maxLines = 1
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
            setCompoundDrawablesRelative(icon, null, null, null)
            compoundDrawablePadding = dp(ICON_GAP_DP)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(MARGIN_START_DP) }
        }
    }
}
