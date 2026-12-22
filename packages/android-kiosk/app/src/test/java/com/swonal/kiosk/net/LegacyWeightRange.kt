package com.swonal.kiosk.net

import com.swonal.kiosk.model.DaemonHealth
import com.swonal.kiosk.model.WeightLimits

/**
 * The kiosk's motor range rule before per-model limits (tonal-dsx.178): the daemon's reported ends within 5-200 lb,
 * 5-200 lb without them. For repository tests written against that range, whose scenarios (Work-In, step holds,
 * PR celebrations, coach targets...) use loads up to 200 lb and are about other things. Tests of the real rule
 * ([WeightLimits.fromDaemon], a Tonal 1's 100 lb, a Tonal 2's 125) don't use it: see WeightLimitsTest and
 * LoweredLoadNoticeTest.
 */
internal fun legacyWeightLimits(health: DaemonHealth): WeightLimits {
    val lo = health.minimumResistanceLb?.takeIf { it.isFinite() && it > 0.0 }?.coerceAtLeast(5.0) ?: 5.0
    val hi = health.maximumResistanceLb?.takeIf { it.isFinite() && it > 0.0 }?.coerceAtMost(200.0) ?: 200.0
    return if (lo <= hi) WeightLimits(lo, hi) else WeightLimits.DEFAULT
}

/** Puts [this] on [legacyWeightLimits]: now (5-200 lb) and for every `/health` it reads. */
internal fun SwonalRepository.useLegacyWeightRangeForTest() {
    weightLimitsFromHealthForTest = ::legacyWeightLimits
    setWeightLimitsForTest(WeightLimits.DEFAULT)
}

/** Back on the real rule ([WeightLimits.fromDaemon]), starting from a Tonal 1's range. */
internal fun SwonalRepository.useMachineWeightRangeForTest() {
    weightLimitsFromHealthForTest = null
    setWeightLimitsForTest(WeightLimits.MACHINE_DEFAULT)
}
