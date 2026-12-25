package com.swonal.kiosk.ui.dialogs

import com.swonal.kiosk.model.Units

/**
 * Quick weight choices shared by the main screen's [WeightKeypadDialog] and the routine builder's
 * [RoutineStepKeypadDialog], so the two keypads offer the same numbers.
 */
object KeypadPresets {
    private const val MODEL_TONAL2 = "tonal2"

    // Per cable, each list up to near its machine's own limit (100 lb on a Tonal 1, 125 lb on a Tonal 2).
    // Same numbers as the web client's quickWeights (utils/units.ts).
    private val TONAL1_LB = listOf(10, 25, 35, 50, 75, 100)
    private val TONAL1_KG = listOf(5, 10, 15, 25, 35, 45)
    private val TONAL2_LB = listOf(10, 25, 50, 75, 100, 125)
    private val TONAL2_KG = listOf(5, 10, 20, 30, 45, 55)

    /**
     * The quick weights for [unit] ("KG" in any case is kg; anything else is lb) on [machineModel], the
     * daemon's `/health` machine_model: a Tonal 1's unless it is "tonal2". With [barTotal] (a Smart Bar move,
     * [com.swonal.kiosk.model.BarWeight]) they are bar totals: twice the per-cable numbers.
     */
    fun weights(unit: String, machineModel: String?, barTotal: Boolean = false): List<Int> {
        val kg = Units.isKg(unit)
        val perCable = if (machineModel == MODEL_TONAL2) {
            if (kg) TONAL2_KG else TONAL2_LB
        } else {
            if (kg) TONAL1_KG else TONAL1_LB
        }
        return if (barTotal) perCable.map { it * 2 } else perCable
    }
}
