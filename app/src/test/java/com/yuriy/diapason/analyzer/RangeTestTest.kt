package com.yuriy.diapason.analyzer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow

/** [RangeTest] — step timing, and each measurement taken from the exercise made for it. */
class RangeTestTest {

    private fun hz(midi: Float) = (440.0 * 2.0.pow((midi - 69) / 12.0)).toFloat()
    private fun midi(hz: Float) = (12 * ln(hz / 440.0) / ln(2.0) + 69).toFloat()

    /** ~3 accepted samples a second, as in production. */
    private val samplesPerSecond = 3

    private class Take {
        val pitches = mutableListOf<Float>()
        val timesMs = mutableListOf<Long>()
        fun add(seconds: Float, hz: Float) {
            pitches += hz
            timesMs += (seconds * 1000).toLong()
        }
    }

    /** A3 held, a leaping song between A3 and E4, a slide up to E5 wobbling at the A4 break, a slide down to A2. */
    private fun fullTest(): Take {
        val take = Take()
        val note = RangeTest.Step.ComfortableNote
        val song = RangeTest.Step.Song
        val up = RangeTest.Step.SlideUp
        val down = RangeTest.Step.SlideDown
        fun times(step: RangeTest.Step) = (0 until step.seconds * samplesPerSecond).map {
            it to RangeTest.stepStartSeconds(step) + it.toFloat() / samplesPerSecond
        }
        times(note).forEach { (_, t) -> take.add(t, hz(57f)) }
        // Leaps of a third or fourth, as real melodies have — the up-and-down a whole-session
        // passaggio estimate mistakes for a break.
        val melody = listOf(57f, 61f, 57f, 62f, 59f, 64f, 60f, 64f)
        times(song).forEach { (i, t) -> take.add(t, hz(melody[i % melody.size])) }
        val upCount = up.seconds * samplesPerSecond
        times(up).forEach { (i, t) ->
            val base = 57f + 19f * i / (upCount - 1) // A3 → E5
            // Around the break (A4) the voice flips back and forth.
            val m = if (abs(base - 69f) < 2f) 69f + if (i % 2 == 0) 1.5f else -1.5f else base
            take.add(t, hz(m))
        }
        val downCount = down.seconds * samplesPerSecond
        times(down).forEach { (i, t) -> take.add(t, hz(76f - 31f * i / (downCount - 1))) } // E5 → A2
        return take
    }

    @Test
    fun `steps run back to back and the test lasts their total`() {
        assertEquals(RangeTest.STEPS.sumOf { it.seconds }, RangeTest.TOTAL_SECONDS)
        assertEquals(RangeTest.Step.ComfortableNote, RangeTest.stepAt(0f))
        assertEquals(RangeTest.Step.Song, RangeTest.stepAt(RangeTest.Step.ComfortableNote.seconds.toFloat()))
        assertEquals(RangeTest.Step.SlideDown, RangeTest.stepAt(RangeTest.TOTAL_SECONDS - 0.1f))
        assertEquals(RangeTest.Step.SlideDown, RangeTest.stepAt(RangeTest.TOTAL_SECONDS + 5f))
        assertEquals(RangeTest.Step.ComfortableNote.seconds, RangeTest.secondsLeftInStep(0f))
        assertEquals(0, RangeTest.secondsLeftInStep(RangeTest.TOTAL_SECONDS + 5f))
    }

    @Test
    fun `the Analyze screen's four short exercises under a minute claim stays true`() {
        // range_test_summary states both in words in every language; change it with these.
        assertEquals(4, RangeTest.STEPS.size)
        assertTrue(RangeTest.TOTAL_SECONDS < 60)
    }

    @Test
    fun `extremes come from the slides`() {
        val take = fullTest()
        val profile = RangeTest.profileOf(take.pitches, take.timesMs, RangeTest.TOTAL_SECONDS.toFloat())
        assertEquals(45f, midi(profile.detectedMinHz), 1f)
        assertEquals(76f, midi(profile.detectedMaxHz), 1f)
    }

    @Test
    fun `the comfortable range comes from the note and the song, not the slides`() {
        val take = fullTest()
        val profile = RangeTest.profileOf(take.pitches, take.timesMs, RangeTest.TOTAL_SECONDS.toFloat())
        assertTrue(midi(profile.comfortableLowHz) >= 56.5f)
        assertTrue(midi(profile.comfortableHighHz) <= 64.5f)
        // Taken from everything, the slides would stretch it.
        val (allLow, allHigh) = FachClassifier.estimateComfortableRange(take.pitches)
        assertTrue(midi(allHigh) - midi(allLow) > midi(profile.comfortableHighHz) - midi(profile.comfortableLowHz))
    }

    @Test
    fun `the passaggio comes from the slides, where the voice breaks`() {
        val take = fullTest()
        val profile = RangeTest.profileOf(take.pitches, take.timesMs, RangeTest.TOTAL_SECONDS.toFloat())
        assertEquals(69f, midi(profile.estimatedPassaggioHz), 2f)
        // From everything, the song's leaps would win.
        assertTrue(abs(midi(FachClassifier.estimatePassaggio(take.pitches)) - 69f) > 2f)
    }

    @Test
    fun `a test stopped during the song falls back to all samples for the passaggio`() {
        val full = fullTest()
        val cutoffMs = RangeTest.stepStartSeconds(RangeTest.Step.SlideUp) * 1000L
        val kept = full.timesMs.indices.filter { full.timesMs[it] < cutoffMs }
        val pitches = kept.map { full.pitches[it] }
        val profile = RangeTest.profileOf(pitches, kept.map { full.timesMs[it] }, 20f)
        assertEquals(FachClassifier.estimatePassaggio(pitches), profile.estimatedPassaggioHz, 0.01f)
        assertEquals(pitches.size, profile.sampleCount)
    }

    @Test
    fun `too little from the note and the song falls back to all samples for the comfortable range`() {
        val full = fullTest()
        // Silent through the first two steps: only the slides were heard.
        val kept = full.timesMs.indices.filter {
            full.timesMs[it] >= RangeTest.stepStartSeconds(RangeTest.Step.SlideUp) * 1000L
        }
        val pitches = kept.map { full.pitches[it] }
        val profile = RangeTest.profileOf(pitches, kept.map { full.timesMs[it] }, RangeTest.TOTAL_SECONDS.toFloat())
        val expected = FachClassifier.estimateComfortableRange(pitches)
        assertEquals(expected.first, profile.comfortableLowHz, 0.01f)
        assertEquals(expected.second, profile.comfortableHighHz, 0.01f)
    }

    // ── Next step: moving on without ending the take ──────────────────────────

    private val note = RangeTest.Step.ComfortableNote
    private val song = RangeTest.Step.Song
    private val slideUp = RangeTest.Step.SlideUp
    private val slideDown = RangeTest.Step.SlideDown
    private val enough = RecordingGate.MIN_SAMPLES

    @Test
    fun `an untouched run follows the plain timetable`() {
        val run = RangeTestRun()
        for (t in listOf(0f, 7.9f, 8f, 22.9f, 23f, 33f, 42.9f)) {
            assertEquals("at $t", RangeTest.stepAt(t), run.stepAt(t))
            assertEquals("at $t", RangeTest.secondsLeftInStep(t), run.secondsLeftInStep(t))
        }
        assertEquals(false, run.isOver(RangeTest.TOTAL_SECONDS - 0.1f))
        assertEquals(true, run.isOver(RangeTest.TOTAL_SECONDS.toFloat()))
        assertEquals(0, run.stepsCutShort)
    }

    @Test
    fun `next step starts the following exercise with its full time`() {
        val run = RangeTestRun()

        run.advance(5f)

        assertEquals(song, run.stepAt(5f))
        assertEquals(song.seconds, run.secondsLeftInStep(5f))
        assertEquals(song, run.stepAt(5f + song.seconds - 0.1f))
        assertEquals(slideUp, run.stepAt(5f + song.seconds))
        assertEquals(1, run.stepsCutShort)
    }

    @Test
    fun `a run with every step cut short ends after the last one`() {
        val run = RangeTestRun()
        run.advance(4f)
        run.advance(8f)
        run.advance(12f)
        assertEquals(slideDown, run.stepAt(12f))
        assertEquals(false, run.isOver(12f))

        run.advance(16f)

        assertEquals(true, run.isOver(16f))
        assertEquals(4, run.stepsCutShort)
    }

    @Test
    fun `ending early counts the running step and every later one as cut short`() {
        val run = RangeTestRun()

        run.endEarly(12f) // in the song

        assertEquals(song, run.stepAt(12f))
        assertEquals(3, run.stepsCutShort)
    }

    @Test
    fun `ending early adds to the steps already skipped with next step`() {
        val run = RangeTestRun()
        run.advance(5f) // note cut short; the song runs 5–20 s

        run.endEarly(25f) // in slide up

        assertEquals(slideUp, run.stepAt(25f))
        assertEquals(3, run.stepsCutShort)
    }

    @Test
    fun `ending at or after the end cuts nothing`() {
        val run = RangeTestRun()

        run.endEarly(RangeTest.TOTAL_SECONDS.toFloat())

        assertEquals(0, run.stepsCutShort)
    }

    @Test
    fun `next step is unavailable in a step's first seconds`() {
        val run = RangeTestRun()
        assertEquals(false, run.canAdvance(RangeTestRun.MIN_SECONDS_IN_STEP - 0.1f, enough))
        assertEquals(true, run.canAdvance(RangeTestRun.MIN_SECONDS_IN_STEP.toFloat(), enough))

        run.advance(4f)

        assertEquals("a double tap must not skip the next step too", false, run.canAdvance(4.1f, enough))
        assertEquals(true, run.canAdvance(4f + RangeTestRun.MIN_SECONDS_IN_STEP, enough))
    }

    @Test
    fun `earlier steps can be left below the sample gate, the last one cannot`() {
        val run = RangeTestRun()
        assertEquals(true, run.canAdvance(4f, 0))

        run.advance(4f)
        run.advance(8f)
        run.advance(12f)

        assertEquals(false, run.canAdvance(16f, enough - 1))
        assertEquals(true, run.canAdvance(16f, enough))
    }

    @Test
    fun `samples count in the step they were sung in after next step`() {
        // 4 s of note and 5 s of song, then a slide from 9 s: the plain timetable would call
        // all of that slide the song, which runs from 8 s to 23 s.
        val run = RangeTestRun()
        val take = Take()
        fun sing(from: Float, to: Float, midiNote: Float) {
            var t = from
            while (t < to) {
                take.add(t, hz(midiNote))
                t += 1f / samplesPerSecond
            }
        }
        sing(0f, 4f, 57f)
        run.advance(4f)
        sing(4f, 9f, 60f)
        run.advance(9f)
        sing(9f, 9f + slideUp.seconds, 76f)

        val profile = run.profileOf(take.pitches, take.timesMs, 19f)

        assertTrue(
            "the slide must not count towards the comfortable range",
            midi(profile.comfortableHighHz) < 62f,
        )
        assertEquals(take.pitches.size, profile.sampleCount)
    }

    @Test
    fun `without next step the run's profile is the plain profile`() {
        val take = fullTest()
        val duration = RangeTest.TOTAL_SECONDS.toFloat()
        assertEquals(
            RangeTest.profileOf(take.pitches, take.timesMs, duration),
            RangeTestRun().profileOf(take.pitches, take.timesMs, duration),
        )
    }
}
