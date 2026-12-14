package com.swonal.kiosk.achievements

/**
 * One emoji per award, shown in the award's round badge (the Awards tab's cards, "Next up", the trophy
 * case, the award panel) and in the award celebration. Icons are decorative: screens hide them from
 * TalkBack, and no spoken text contains them.
 *
 * The Tonal runs Android 6 (API 23), whose emoji font stops before the later Unicode versions: an emoji
 * added after Unicode 8 draws as an empty box, and one whose default presentation is text (⚖, 🏋, 🗺)
 * can draw as a monochrome glyph. So every icon here is a single code point from Unicode 6.0 with
 * default emoji presentation, no variation selector; `AwardIconsTest` pins that with a hard-coded
 * allowed set.
 */
object AwardIcons {

    /** [id]'s icon. */
    fun of(id: AwardId): String = when (id) {
        AwardId.TOTAL_WEIGHT -> "🗻" // 🗻 U+1F5FB mount fuji
        AwardId.WORKOUTS -> "📅" // 📅 U+1F4C5 calendar
        AwardId.WEEKLY_STREAK -> "🔥" // 🔥 U+1F525 fire, as the streak flame
        AwardId.PRS_SET -> "🏆" // 🏆 U+1F3C6 trophy
        AwardId.EXERCISES_TRIED -> "🌎" // 🌎 U+1F30E earth globe americas
        AwardId.REPS -> "🔁" // 🔁 U+1F501 repeat button
        AwardId.HEAVY_HITTER -> "🔨" // 🔨 U+1F528 hammer
        AwardId.PR_HAUL -> "🌟" // 🌟 U+1F31F glowing star
        AwardId.BIG_DAY -> "🚀" // 🚀 U+1F680 rocket
        AwardId.WORK_IN -> "👥" // 👥 U+1F465 busts in silhouette
        AwardId.FULL_BODY_WEEK -> "🎯" // 🎯 U+1F3AF direct hit
        AwardId.COMEBACK -> "🌅" // 🌅 U+1F305 sunrise
        AwardId.STRONG_WEEK -> "💪" // 💪 U+1F4AA flexed biceps
        AwardId.MODE_EXPLORER -> "🔭" // 🔭 U+1F52D telescope
        AwardId.NEW_HIGH -> "📈" // 📈 U+1F4C8 chart increasing
        AwardId.LEVEL_UP -> "🆙" // 🆙 U+1F199 UP! button
        AwardId.ANNIVERSARY -> "🎂" // 🎂 U+1F382 birthday cake
    }
}
