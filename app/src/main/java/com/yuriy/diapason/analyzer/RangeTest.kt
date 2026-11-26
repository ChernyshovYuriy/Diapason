package com.yuriy.diapason.analyzer

import kotlin.math.roundToLong

/**
 * The guided range test: the same four short exercises every session, each measuring what a
 * voice teacher uses it for.
 *
 * Why it exists: free singing made results incomparable between sessions. Replaying 2.7.0
 * data, even five-session medians moved 2–3 semitones — people simply sang something
 * different each time — and the voice-type reading changed ~40% of the time
 * (KNOWN_ISSUES #17). A teacher never judges range from whatever a student happens to sing;
 * they run a fixed exercise so this week's numbers can be compared with last week's.
 *
 *  1. A comfortable sustained note, near speaking pitch.
 *  2. A song they know in an easy key — where the voice lives: the comfortable range.
 *     20 s until the 2.7.1 data: it lost 18 % of the takes still running, the slides 2–3 %.
 *  3. A slow slide up to the highest *easy* note.
 *  4. A slow slide down to the lowest *clear* note.
 *
 * The passaggio comes from the two slides only: a slow siren is where a voice flips or
 * wobbles at its break, while a melody's constant ups and downs would swamp the
 * estimator's reversal score ([FachClassifier.estimatePassaggio]).
 */
object RangeTest {

    enum class Step(val seconds: Int) {
        ComfortableNote(8),
        Song(15),
        SlideUp(10),
        SlideDown(10),
    }

    val STEPS: List<Step> = Step.entries

    val TOTAL_SECONDS: Int = STEPS.sumOf { it.seconds }

    /** How often a running test checks which step it's in; well under a second so the countdown reads true. */
    const val TICK_MS = 250L

    /** Fewer than this many samples from the comfortable-range steps falls back to all samples. */
    internal const val MIN_COMFORTABLE_SAMPLES = 20

    fun stepStartSeconds(step: Step): Int = STEPS.takeWhile { it != step }.sumOf { it.seconds }

    fun stepEndSeconds(step: Step): Int = stepStartSeconds(step) + step.seconds

    /** The step running at [elapsedSeconds]; the last one once the test is over. */
    fun stepAt(elapsedSeconds: Float): Step =
        STEPS.firstOrNull { elapsedSeconds < stepEndSeconds(it) } ?: STEPS.last()

    /** Whole seconds left in the step running at [elapsedSeconds]. */
    fun secondsLeftInStep(elapsedSeconds: Float): Int =
        (stepEndSeconds(stepAt(elapsedSeconds)) - elapsedSeconds).toInt().coerceAtLeast(0)

    /**
     * Builds the profile from a test's accepted [pitches], each recorded [timesMs] after the
     * start: extremes from everything, the comfortable range from the note and the song,
     * the passaggio from the slides. Each falls back to all samples when its own steps
     * produced too few — someone who stopped early still gets a profile.
     */
    fun profileOf(pitches: List<Float>, timesMs: List<Long>, durationSeconds: Float): VoiceProfile {
        require(pitches.size == timesMs.size) { "one time per pitch" }
        fun samplesOf(vararg steps: Step): List<Float> = pitches.filterIndexed { i, _ ->
            stepAt(timesMs[i] / 1000f) in steps
        }

        val (detectedMin, detectedMax) = FachClassifier.estimateDetectedExtremes(pitches)
        val comfortableSamples = samplesOf(Step.ComfortableNote, Step.Song)
            .takeIf { it.size >= MIN_COMFORTABLE_SAMPLES } ?: pitches
        val (comfortableLow, comfortableHigh) = FachClassifier.estimateComfortableRange(comfortableSamples)
        val slideSamples = samplesOf(Step.SlideUp, Step.SlideDown)
            .takeIf { it.size >= FachClassifier.PASSAGGIO_MIN_SAMPLES } ?: pitches
        val passaggio = FachClassifier.estimatePassaggio(slideSamples)

        return VoiceProfile(
            detectedMinHz = detectedMin,
            detectedMaxHz = detectedMax,
            comfortableLowHz = comfortableLow,
            comfortableHighHz = comfortableHigh,
            estimatedPassaggioHz = passaggio,
            sampleCount = pitches.size,
            durationSeconds = durationSeconds,
        )
    }
}

/**
 * One running test's timetable. "Next step" moves the singer on without ending the take, so
 * the test's clock can run ahead of real time; every time passed in here is real seconds or
 * milliseconds since the recording started.
 *
 * Why there is a Next step at all: in 2.7.1, 22 % of tests got a Stop at a median 7 s and only
 * 10 % of those still produced a result, while another 34 % of results ended before the first
 * slide. People hold the note, feel done and press what's there. Now that press moves them on.
 */
class RangeTestRun {

    /** From [atMs] on, the timetable runs [shiftMs] ahead of real time. */
    private data class Shift(val atMs: Long, val shiftMs: Long)

    private val shifts = mutableListOf<Shift>()

    /** Steps left unsung by [endEarly]: the one running then and every later one. */
    private var stepsLeftAtEnd = 0

    /** How many steps ended early; 0 means the singer got the whole test. */
    val stepsCutShort: Int get() = shifts.size + stepsLeftAtEnd

    /**
     * The test ends at [elapsedSeconds] without reaching its end (the screen stopped): the
     * running step and the ones after it count as cut short. The timetable is untouched, so
     * every sample stays in the step it was sung in.
     */
    fun endEarly(elapsedSeconds: Float) {
        if (isOver(elapsedSeconds)) return
        stepsLeftAtEnd = RangeTest.STEPS.size - RangeTest.STEPS.indexOf(stepAt(elapsedSeconds))
    }

    private fun timetableMs(realMs: Long): Long =
        realMs + (shifts.lastOrNull { it.atMs <= realMs }?.shiftMs ?: 0L)

    private fun timetableSeconds(elapsedSeconds: Float): Float =
        timetableMs(msOf(elapsedSeconds)) / 1000f

    fun stepAt(elapsedSeconds: Float): RangeTest.Step = RangeTest.stepAt(timetableSeconds(elapsedSeconds))

    fun secondsLeftInStep(elapsedSeconds: Float): Int =
        RangeTest.secondsLeftInStep(timetableSeconds(elapsedSeconds))

    fun secondsIntoStep(elapsedSeconds: Float): Int =
        (timetableSeconds(elapsedSeconds) - RangeTest.stepStartSeconds(stepAt(elapsedSeconds))).toInt()

    fun isOver(elapsedSeconds: Float): Boolean = timetableSeconds(elapsedSeconds) >= RangeTest.TOTAL_SECONDS

    /**
     * Not in a step's first seconds, so a double tap can't skip an exercise unread; and the last
     * step can't be finished below the sample gate, so no tap can turn into "too few samples".
     */
    fun canAdvance(elapsedSeconds: Float, sampleCount: Int): Boolean {
        if (isOver(elapsedSeconds) || secondsIntoStep(elapsedSeconds) < MIN_SECONDS_IN_STEP) return false
        return stepAt(elapsedSeconds) != RangeTest.STEPS.last() || RecordingGate.isEnough(sampleCount)
    }

    /** Jumps to the next step's start; after the last step, to the end of the test. */
    fun advance(elapsedSeconds: Float) {
        val realMs = msOf(elapsedSeconds)
        val stepEndMs = RangeTest.stepEndSeconds(stepAt(elapsedSeconds)) * 1000L
        shifts += Shift(realMs, stepEndMs - realMs)
    }

    /**
     * A sample's place in the timetable: a press moves only samples strictly after it, so a
     * sample from the same millisecond as Next stays in the step it was sung in.
     */
    private fun sampleTimetableMs(sampleMs: Long): Long =
        sampleMs + (shifts.lastOrNull { it.atMs < sampleMs }?.shiftMs ?: 0L)

    /** [RangeTest.profileOf], with each sample counted in the step it was really sung in. */
    fun profileOf(pitches: List<Float>, timesMs: List<Long>, durationSeconds: Float): VoiceProfile =
        RangeTest.profileOf(pitches, timesMs.map(::sampleTimetableMs), durationSeconds)

    /** The step [sampleMs] is measured in by [profileOf]. */
    internal fun stepOfSample(sampleMs: Long): RangeTest.Step = RangeTest.stepAt(sampleTimetableMs(sampleMs) / 1000f)

    companion object {
        const val MIN_SECONDS_IN_STEP = 3

        /**
         * Rounded, not truncated: times arrive as Float seconds made from whole milliseconds, and
         * 8.155f * 1000 is 8154.9995 — truncating put a press 1 ms before a sample sung at it.
         */
        private fun msOf(elapsedSeconds: Float): Long = (elapsedSeconds.toDouble() * 1000).roundToLong()
    }
}
