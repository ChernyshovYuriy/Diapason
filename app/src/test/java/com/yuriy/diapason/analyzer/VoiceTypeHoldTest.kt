package com.yuriy.diapason.analyzer

import com.yuriy.diapason.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [VoiceTypeHold]: the voice type changes only when 3 of the last 5 recordings agree on
 * another family and outnumber the one held (KNOWN_ISSUES #17).
 */
class VoiceTypeHoldTest {

    private val S = R.string.fach_category_soprano
    private val M = R.string.fach_category_mezzo_soprano
    private val C = R.string.fach_category_contralto

    private fun hold(vararg families: Int) = VoiceTypeHold.holdFamilies(families.toList())!!

    // ── holdFamilies ──────────────────────────────────────────────────────────

    @Test
    fun `no recordings hold nothing`() {
        assertNull(VoiceTypeHold.holdFamilies(emptyList()))
    }

    @Test
    fun `the first recording sets the voice type`() {
        val held = hold(M)
        assertEquals(M, held.familyRes)
        assertEquals(1, held.agreeing)
        assertEquals(1, held.recent)
        assertNull(held.previousFamilyRes)
    }

    @Test
    fun `one or two recordings elsewhere don't change it`() {
        assertEquals(M, hold(M, S).familyRes)
        assertEquals(M, hold(M, S, S).familyRes)
        assertEquals(M, hold(M, S, C, S).familyRes)
    }

    @Test
    fun `three in a row elsewhere change it`() {
        val held = hold(M, S, S, S)
        assertEquals(S, held.familyRes)
        assertEquals(M, held.previousFamilyRes)
        assertEquals(3, held.agreeing)
        assertEquals(4, held.recent)
    }

    @Test
    fun `three of the last five need not be consecutive`() {
        assertEquals(S, hold(M, S, M, S, S).familyRes)
    }

    @Test
    fun `the change is reported only on the recording that made it`() {
        val held = hold(M, S, S, S, S)
        assertEquals(S, held.familyRes)
        assertNull(held.previousFamilyRes)
    }

    @Test
    fun `only the last five recordings count`() {
        // Three sopranos long ago, then five recordings with at most two of any other family.
        val held = hold(S, S, S, M, C, M, C, S)
        assertEquals(S, held.familyRes)
        assertEquals(5, held.recent)
        assertEquals(1, held.agreeing)
    }

    @Test
    fun `a split window keeps what was held`() {
        // Last five: S, S, C, C, M — nobody reaches three.
        assertEquals(M, hold(M, S, S, C, C, M).familyRes)
    }

    @Test
    fun `agreeing counts the held family in the last five`() {
        // Last five: S, M, C, M, M.
        val held = hold(M, M, S, M, C, M, M)
        assertEquals(M, held.familyRes)
        assertEquals(5, held.recent)
        assertEquals(3, held.agreeing)
    }

    // ── hold (profiles in time) ───────────────────────────────────────────────

    private val now = 1_800_000_000_000L
    private val day = 24L * 60 * 60 * 1000

    private fun perfect(fach: FachDefinition) = VoiceProfile(
        fach.rangeMinHz, fach.rangeMaxHz, fach.tessituraMinHz, fach.tessituraMaxHz, fach.passaggioHz, 60, 30f,
    )

    private val lyricSoprano = ALL_FACH.first { it.nameRes == R.string.fach_name_lyric_soprano }
    private val lyricMezzo = ALL_FACH.first { it.nameRes == R.string.fach_name_lyric_mezzo_soprano }

    @Test
    fun `takes are replayed oldest first whatever order they come in`() {
        val takes = listOf(
            TimedProfile(now - 4 * day, perfect(lyricMezzo)),
            TimedProfile(now - 3 * day, perfect(lyricSoprano)),
            TimedProfile(now - 2 * day, perfect(lyricSoprano)),
            TimedProfile(now - 1 * day, perfect(lyricSoprano)),
        )
        val held = VoiceTypeHold.hold(takes.shuffled(), now, VoiceGroup.FEMALE)!!
        assertEquals(S, held.familyRes)
        assertEquals(M, held.previousFamilyRes)
    }

    @Test
    fun `recordings older than the window never count`() {
        val takes = listOf(
            TimedProfile(now - 40 * day, perfect(lyricMezzo)),
            TimedProfile(now - 39 * day, perfect(lyricMezzo)),
            TimedProfile(now - 1 * day, perfect(lyricSoprano)),
        )
        val held = VoiceTypeHold.hold(takes, now, VoiceGroup.FEMALE)!!
        assertEquals(S, held.familyRes)
        assertEquals(1, held.recent)
    }

    @Test
    fun `nothing in the window holds nothing`() {
        val takes = listOf(TimedProfile(now - 40 * day, perfect(lyricMezzo)))
        assertNull(VoiceTypeHold.hold(takes, now, VoiceGroup.FEMALE))
    }
}
