package com.yuriy.diapason.analyzer

/**
 * The voice type Results names: one family, held across recordings the way a teacher keeps
 * calling a student a mezzo after one recording that sat high — until several recordings
 * in a row say otherwise.
 *
 * @property familyRes the family ([FachDefinition.categoryRes]).
 * @property agreeing how many of the [recent] recordings have it as their best family.
 * @property recent the recordings the hold looked at last: up to [VoiceTypeHold.RECENT_TAKES].
 * @property previousFamilyRes the family it held before, when the latest recording changed it.
 */
data class HeldVoiceType(
    val familyRes: Int,
    val agreeing: Int,
    val recent: Int,
    val previousFamilyRes: Int? = null,
)

/**
 * Holds the voice type steady across recordings (KNOWN_ISSUES #17).
 *
 * Three attempts at making the measurement itself repeatable — a voice-group switch, a
 * 5-session median, the guided range test — left the family changing on ~55 % of
 * consecutive range tests. The measurement moves 2–5 semitones between runs of the same
 * singer, which is the spacing between neighbouring families, so no single recording can
 * settle it. This rule changes the label only when [TO_CHANGE] of the last [RECENT_TAKES]
 * recordings agree on another family and outnumber the one held: replayed on 3,424
 * consecutive 2.7.1–2.7.3 range tests, the label changed on 7.1 % of them (2 of 5: 11.8 %,
 * 4 of 5: 3.1 %).
 *
 * That makes the answer steadier, not more correct: the first take matched a singer's own
 * later most-common family only ~53 % of the time. Results says how many recent recordings
 * agree, so the singer can see how firm it is.
 */
object VoiceTypeHold {

    const val RECENT_TAKES = 5
    const val TO_CHANGE = 3

    /**
     * Replays [takes] (in any order) recorded within [VoiceProfileAggregator.WINDOW_DAYS]
     * before [nowMs], oldest first, each classified within [group]. Older recordings never
     * count, as for the combined profile. Null when none are in the window.
     */
    fun hold(takes: List<TimedProfile>, nowMs: Long, group: VoiceGroup?): HeldVoiceType? {
        val windowStartMs = nowMs - VoiceProfileAggregator.WINDOW_DAYS * 24 * 60 * 60 * 1000
        val families = takes
            .filter { it.timestampMs >= windowStartMs }
            .sortedBy { it.timestampMs }
            .mapNotNull { FachClassifier.classify(it.profile, group).firstOrNull()?.fach?.categoryRes }
        return holdFamilies(families)
    }

    /** The rule itself, over each recording's best family, oldest first. */
    fun holdFamilies(families: List<Int>): HeldVoiceType? {
        if (families.isEmpty()) return null
        var held = families.first()
        var previous: Int? = null
        for (i in 1 until families.size) {
            val counts = recentWindow(families, i).groupingBy { it }.eachCount()
            val (candidate, count) = counts.maxBy { it.value }
            val changes = candidate != held && count >= TO_CHANGE && count > (counts[held] ?: 0)
            previous = if (changes) held else null
            if (changes) held = candidate
        }
        val last = recentWindow(families, families.lastIndex)
        return HeldVoiceType(
            familyRes = held,
            agreeing = last.count { it == held },
            recent = last.size,
            previousFamilyRes = previous,
        )
    }

    private fun recentWindow(families: List<Int>, endIndex: Int): List<Int> =
        families.subList(maxOf(0, endIndex - RECENT_TAKES + 1), endIndex + 1)
}
