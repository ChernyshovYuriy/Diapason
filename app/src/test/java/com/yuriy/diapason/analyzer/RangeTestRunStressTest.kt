package com.yuriy.diapason.analyzer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.random.Random

/**
 * Seeded fuzzing of the range test's timetable ([RangeTestRun]) and per-step profile
 * ([RangeTest.profileOf]): thousands of sessions with random Next-step presses, early ends,
 * sample timing and pitches, checked against invariants that must hold for every input —
 * not against expected voice types. A failure names its seed, so it replays exactly.
 */
class RangeTestRunStressTest {

    private val runs = 3_000
    private val totalMs = RangeTest.TOTAL_SECONDS * 1000L

    /** One fuzzed session: samples every 40–400 ms, with Next pressed whenever allowed at random. */
    private class Session(
        val run: RangeTestRun,
        val pitches: List<Float>,
        val timesMs: List<Long>,
        val endMs: Long,
        /** Each sample's step at the moment it was sung, before any later press. */
        val stepWhenSung: List<RangeTest.Step>,
    )

    private fun fuzzSession(rnd: Random): Session {
        val run = RangeTestRun()
        val pitches = mutableListOf<Float>()
        val times = mutableListOf<Long>()
        val stepWhenSung = mutableListOf<RangeTest.Step>()
        val endEarlyAtMs = if (rnd.nextInt(3) == 0) rnd.nextLong(1_000, totalMs) else null
        val pitchStyle = rnd.nextInt(5)
        var t = 0L
        var count = 0
        while (true) {
            t += rnd.nextLong(40, 400)
            val seconds = t / 1000f
            if (run.isOver(seconds)) break
            if (endEarlyAtMs != null && t >= endEarlyAtMs) {
                run.endEarly(seconds)
                break
            }
            if (rnd.nextInt(4) != 0) { // a sample now (silence otherwise)
                times += t
                stepWhenSung += run.stepOfSample(t) // exact ms; later presses must not move it
                pitches += when (pitchStyle) {
                    0 -> 220f                                              // one held pitch
                    1 -> if (count % 2 == 0) 196f else 392f                // octave flip-flop
                    2 -> 60f + (t % 7_000) / 7_000f * 2_140f               // full-range ramps
                    3 -> if (rnd.nextInt(30) == 0) 2_200f else 150f + rnd.nextFloat() * 50f // rare spikes
                    else -> 60f + rnd.nextFloat() * 2_140f                 // noise across the band
                }
                count++
            }
            if (rnd.nextInt(12) == 0 && run.canAdvance(seconds, count)) run.advance(seconds)
        }
        return Session(run, pitches, times, t, stepWhenSung)
    }

    private fun forEachSeed(check: (seed: Int, Session) -> Unit) {
        for (seed in 0 until runs) {
            val session = fuzzSession(Random(seed))
            try {
                check(seed, session)
            } catch (e: Throwable) {
                throw AssertionError("seed $seed: ${e.message}", e)
            }
        }
    }

    @Test
    fun `the timetable only moves forward`() = forEachSeed { _, s ->
        var lastIndex = 0
        var wasOver = false
        var ms = 0L
        while (ms <= s.endMs + 5_000) {
            val seconds = ms / 1000f
            val index = RangeTest.STEPS.indexOf(s.run.stepAt(seconds))
            assertTrue("step went back at $ms ms", index >= lastIndex)
            val over = s.run.isOver(seconds)
            assertTrue("over, then not over, at $ms ms", !wasOver || over)
            val left = s.run.secondsLeftInStep(seconds)
            assertTrue("seconds left $left out of range", left in 0..s.run.stepAt(seconds).seconds)
            lastIndex = index
            wasOver = over
            ms += 50
        }
    }

    @Test
    fun `steps cut short never exceed the steps there are`() = forEachSeed { _, s ->
        assertTrue("cut short ${s.run.stepsCutShort}", s.run.stepsCutShort in 0..RangeTest.STEPS.size)
    }

    @Test
    fun `every take with enough samples gives a sane profile`() = forEachSeed { _, s ->
        if (s.pitches.size < MIN_ACCEPTED_SAMPLES) return@forEachSeed
        val p = s.run.profileOf(s.pitches, s.timesMs, s.endMs / 1000f)
        val lo = s.pitches.min()
        val hi = s.pitches.max()
        val values = listOf(p.detectedMinHz, p.detectedMaxHz, p.comfortableLowHz, p.comfortableHighHz, p.estimatedPassaggioHz)
        values.forEach { assertTrue("not finite/positive: $p", it.isFinite() && it > 0f) }
        assertTrue("extremes inverted: $p", p.detectedMinHz <= p.detectedMaxHz)
        assertTrue("comfortable inverted: $p", p.comfortableLowHz <= p.comfortableHighHz)
        values.forEach { assertTrue("$it outside what was sung ($lo–$hi): $p", it in lo..hi) }
        assertEquals(s.pitches.size, p.sampleCount)
    }

    @Test
    fun `a sample's step never changes after it was sung`() = forEachSeed { _, s ->
        // Next only moves the future: the finished run must put every sample in the step that
        // was on screen when it was sung — the step profileOf measures it as.
        s.timesMs.forEachIndexed { i, ms ->
            assertEquals("sample at $ms ms moved step", s.stepWhenSung[i], s.run.stepOfSample(ms))
        }
    }

    @Test
    fun `presses the screen never allows still can't break the timetable`() {
        // Next pressed with no guard at all: double taps, after the end, at the same instant.
        for (seed in 0 until runs) {
            val rnd = Random(seed)
            val run = RangeTestRun()
            var t = 0f
            repeat(rnd.nextInt(1, 12)) {
                t += rnd.nextFloat() * 6f
                run.advance(t)
                if (rnd.nextBoolean()) run.advance(t)
            }
            if (rnd.nextBoolean()) run.endEarly(t)
            try {
                run.stepAt(t); run.secondsLeftInStep(t); run.secondsIntoStep(t); run.isOver(t)
                val n = 50
                val times = (0 until n).map { (it * t * 1000 / n).toLong() }
                run.profileOf(List(n) { 100f + it }, times, t)
            } catch (e: Throwable) {
                fail("seed $seed: ${e.message}")
            }
        }
    }

    @Test
    fun `degenerate takes still give a sane profile`() {
        val n = MIN_ACCEPTED_SAMPLES
        val cases = mapOf(
            "all at time 0" to List(n) { 0L },
            "all after the end" to List(n) { totalMs + it },
            "all in the last millisecond" to List(n) { totalMs - 1 },
            "only in the slides" to List(n) { (RangeTest.stepStartSeconds(RangeTest.Step.SlideUp) * 1000L) + it * 100 },
            "only in the note" to List(n) { it * 10L },
        )
        for ((name, times) in cases) {
            for (pitches in listOf(List(n) { 440f }, List(n) { if (it % 2 == 0) 60f else 2_200f })) {
                val p = RangeTestRun().profileOf(pitches, times, 1f)
                assertTrue("$name: $p", p.detectedMinHz <= p.detectedMaxHz && p.comfortableLowHz <= p.comfortableHighHz)
                assertTrue("$name: $p", p.estimatedPassaggioHz in pitches.min()..pitches.max())
            }
        }
    }
}
