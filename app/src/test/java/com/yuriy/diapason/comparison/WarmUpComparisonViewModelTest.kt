package com.yuriy.diapason.comparison

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.yuriy.diapason.analyzer.RangeTest
import com.yuriy.diapason.analyzer.RecordingGate
import com.yuriy.diapason.analyzer.VoiceAnalyzer
import com.yuriy.diapason.data.SessionRecord
import com.yuriy.diapason.data.repository.SessionRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Tests for [WarmUpComparisonViewModel] state transitions.
 *
 * [VoiceAnalyzer] constructs a real `AudioRecord`; under Robolectric its shadow
 * reports `STATE_INITIALIZED`, so `analyzer.start()` genuinely succeeds and calls
 * like [WarmUpComparisonViewModel.startBaseline]/[WarmUpComparisonViewModel.startRetest]
 * can be exercised directly (verified — see the BUG-04 regression tests below).
 * What still isn't exercised here is a full start→stop cycle with real audio
 * feeding pitch samples through YIN — no fake microphone input exists, so states
 * reachable only via a completed analysis (`WarmUp`, `BaselineInsufficient`,
 * `RetestInsufficient`, `Done`) are still reached via [forceStage] rather than a
 * real recording. Integration of the actual VoiceAnalyzer/FachClassifier pipeline
 * is covered by the existing AnalyzerScenarioTest and AnalyzerInvariantTest suites.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WarmUpComparisonViewModelTest {

    private lateinit var fakeRepo: FakeSessionRepository
    private lateinit var viewModel: WarmUpComparisonViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        fakeRepo = FakeSessionRepository()
        // We rely on Robolectric's ApplicationProvider to satisfy AndroidViewModel.
        viewModel = WarmUpComparisonViewModel(
            ApplicationProvider.getApplicationContext<Application>()
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // ── Initial state ─────────────────────────────────────────────────────────

    @Test
    fun `initial stage is Intro`() = runTest {
        assertTrue(viewModel.stage.value is ComparisonStage.Intro)
    }

    @Test
    fun `next step without a prior start is a no-op and does not crash`() = runTest {
        viewModel.nextRangeTestStep(4f)
        assertTrue(
            "next step with nothing running must leave the stage at Intro",
            viewModel.stage.value is ComparisonStage.Intro,
        )
    }

    @Test
    fun `resetToIntro from Intro stays at Intro`() = runTest {
        viewModel.resetToIntro()
        assertTrue(viewModel.stage.value is ComparisonStage.Intro)
    }

    @Test
    fun `resetToIntro from WarmUp returns to Intro`() = runTest {
        // Force the stage to WarmUp directly to avoid needing a mic
        forceStage(ComparisonStage.WarmUp(remainingSeconds = 300, isRunning = false))
        viewModel.resetToIntro()
        assertTrue(viewModel.stage.value is ComparisonStage.Intro)
    }

    @Test
    fun `resetToIntro from BaselineInsufficient returns to Intro`() = runTest {
        forceStage(ComparisonStage.BaselineInsufficient("not enough data"))
        viewModel.resetToIntro()
        assertTrue(viewModel.stage.value is ComparisonStage.Intro)
    }

    @Test
    fun `resetToIntro from RetestInsufficient returns to Intro`() = runTest {
        forceStage(ComparisonStage.RetestInsufficient("not enough data"))
        viewModel.resetToIntro()
        assertTrue(viewModel.stage.value is ComparisonStage.Intro)
    }

    // ── retryBaseline ─────────────────────────────────────────────────────────

    @Test
    fun `retryBaseline from BaselineInsufficient returns to Intro`() = runTest {
        forceStage(ComparisonStage.BaselineInsufficient("too short"))
        viewModel.retryBaseline()
        assertTrue(viewModel.stage.value is ComparisonStage.Intro)
    }

    // ── retryRetest ───────────────────────────────────────────────────────────

    @Test
    fun `retryRetest from RetestInsufficient advances to Retest with isRecording false`() =
        runTest {
            forceStage(ComparisonStage.RetestInsufficient("too short"))
            viewModel.retryRetest()
            val stage = viewModel.stage.value
            assertTrue("Expected Retest but got $stage", stage is ComparisonStage.Retest)
            assertFalse((stage as ComparisonStage.Retest).isRecording)
        }

    // ── skipWarmUpTimer ───────────────────────────────────────────────────────

    @Test
    fun `skipWarmUpTimer from idle WarmUp advances to Retest with isRecording false`() = runTest {
        forceStage(ComparisonStage.WarmUp(remainingSeconds = 300, isRunning = false))
        viewModel.skipWarmUpTimer()
        val stage = viewModel.stage.value
        assertTrue("Expected Retest but got $stage", stage is ComparisonStage.Retest)
        assertFalse((stage as ComparisonStage.Retest).isRecording)
    }

    @Test
    fun `skipWarmUpTimer from running WarmUp advances to Retest with isRecording false`() =
        runTest {
            forceStage(ComparisonStage.WarmUp(remainingSeconds = 120, isRunning = true))
            viewModel.skipWarmUpTimer()
            val stage = viewModel.stage.value
            assertTrue("Expected Retest but got $stage", stage is ComparisonStage.Retest)
            assertFalse((stage as ComparisonStage.Retest).isRecording)
        }

    // ── startWarmUpTimer ──────────────────────────────────────────────────────

    @Test
    fun `startWarmUpTimer marks WarmUp as running`() = runTest {
        forceStage(ComparisonStage.WarmUp(remainingSeconds = 300, isRunning = false))
        viewModel.startWarmUpTimer()
        val stage = viewModel.stage.value
        assertTrue(stage is ComparisonStage.WarmUp)
        assertTrue((stage as ComparisonStage.WarmUp).isRunning)
    }

    @Test
    fun `startWarmUpTimer is no-op when not in WarmUp stage`() = runTest {
        // Stage is Intro — calling startWarmUpTimer should not change anything
        viewModel.startWarmUpTimer()
        assertTrue(viewModel.stage.value is ComparisonStage.Intro)
    }

    // ── WarmUp timer countdown — only the flag, not full tick cycle ───────────

    @Test
    fun `WarmUp stage carries remainingSeconds correctly`() = runTest {
        val expected = 247
        forceStage(ComparisonStage.WarmUp(remainingSeconds = expected, isRunning = true))
        val stage = viewModel.stage.value as ComparisonStage.WarmUp
        assertEquals(expected, stage.remainingSeconds)
    }

    // ── BUG-04 regression: a redundant start() must not desync the visible counter ──
    //
    // VoiceAnalyzer.start() already no-ops internally if already running, but
    // without a mirroring guard, a redundant call (e.g. a double-tap before the
    // UI visually responds) still reset the stage to a fresh sampleCount = 0
    // while the real, still-running analyzer kept accumulating from the
    // original session. See KNOWN_ISSUES.md.

    @Test
    fun `startBaseline while already recording does not reset the visible sample count`() =
        runTest {
            viewModel.startBaseline()
            forceStage(
                ComparisonStage.Baseline(currentNote = "A4", currentHz = 440f, sampleCount = 12)
            )

            viewModel.startBaseline()

            val stage = viewModel.stage.value
            assertTrue("Expected Baseline but got $stage", stage is ComparisonStage.Baseline)
            assertEquals(
                "A redundant startBaseline() call must not reset the sample count",
                12, (stage as ComparisonStage.Baseline).sampleCount
            )
        }

    @Test
    fun `startRetest while already recording does not reset the visible sample count`() =
        runTest {
            viewModel.startRetest()
            forceStage(
                ComparisonStage.Retest(
                    currentNote = "A4", currentHz = 440f, sampleCount = 12, isRecording = true
                )
            )

            viewModel.startRetest()

            val stage = viewModel.stage.value
            assertTrue("Expected Retest but got $stage", stage is ComparisonStage.Retest)
            assertEquals(
                "A redundant startRetest() call must not reset the sample count",
                12, (stage as ComparisonStage.Retest).sampleCount
            )
        }

    // ── onScreenStopped — abandon a recording when the flow leaves the screen ──

    @Test
    fun `onScreenStopped during baseline recording returns to Intro`() = runTest {
        viewModel.startBaseline()

        viewModel.onScreenStopped()

        assertEquals(ComparisonStage.Intro, viewModel.stage.value)
    }

    @Test
    fun `onScreenStopped during retest recording keeps the retest stage, not recording`() =
        runTest {
            viewModel.startRetest()
            forceStage(ComparisonStage.Retest(sampleCount = 12, isRecording = true))

            viewModel.onScreenStopped()

            assertEquals(ComparisonStage.Retest(isRecording = false), viewModel.stage.value)
            // The analyzer really stopped: a new retest can start from scratch.
            viewModel.startRetest()
            assertEquals(0, (viewModel.stage.value as ComparisonStage.Retest).sampleCount)
        }

    @Test
    fun `onScreenStopped during the warm-up timer leaves the timer stage alone`() = runTest {
        val warmUp = ComparisonStage.WarmUp(remainingSeconds = 120, isRunning = true)
        forceStage(warmUp)

        viewModel.onScreenStopped()

        assertEquals(warmUp, viewModel.stage.value)
    }

    // ── Both recordings are the range test ────────────────────────────────────

    @Test
    fun `the baseline starts on the range test's first exercise`() = runTest {
        viewModel.startBaseline()

        val stage = viewModel.stage.value as ComparisonStage.Baseline
        assertEquals(RangeTest.Step.ComfortableNote, stage.rangeTestStep)
    }

    @Test
    fun `the baseline moves through the exercises and finishes by itself`() = runTest {
        viewModel.startBaseline()

        viewModel.onRangeTestTick(RangeTest.stepStartSeconds(RangeTest.Step.SlideDown) + 1f)
        assertEquals(RangeTest.Step.SlideDown, (viewModel.stage.value as ComparisonStage.Baseline).rangeTestStep)

        viewModel.onRangeTestTick(RangeTest.TOTAL_SECONDS.toFloat())
        // The real analyzer heard nothing, so it ends insufficient — but with no Stop pressed.
        assertTrue(viewModel.stage.value is ComparisonStage.BaselineInsufficient)
    }

    @Test
    fun `the retest runs the same exercises`() = runTest {
        viewModel.startRetest()

        viewModel.onRangeTestTick(RangeTest.stepStartSeconds(RangeTest.Step.Song) + 1f)

        val stage = viewModel.stage.value as ComparisonStage.Retest
        assertEquals(RangeTest.Step.Song, stage.rangeTestStep)
        assertTrue(stage.isRecording)
    }

    @Test
    fun `a retest waiting for Start ignores range-test ticks`() = runTest {
        forceStage(ComparisonStage.Retest(isRecording = false))

        viewModel.onRangeTestTick(RangeTest.TOTAL_SECONDS.toFloat())

        assertEquals(ComparisonStage.Retest(isRecording = false), viewModel.stage.value)
    }

    // ── Next step replaces Stop ───────────────────────────────────────────────

    @Test
    fun `next step during the baseline starts the following exercise`() = runTest {
        viewModel.startBaseline()
        viewModel.onRangeTestTick(4f)
        assertTrue((viewModel.stage.value as ComparisonStage.Baseline).canAdvance)

        viewModel.nextRangeTestStep(4f)

        val stage = viewModel.stage.value as ComparisonStage.Baseline
        assertEquals(RangeTest.Step.Song, stage.rangeTestStep)
        assertEquals(false, stage.canAdvance)
    }

    @Test
    fun `next step during the retest starts the following exercise`() = runTest {
        viewModel.startRetest()

        viewModel.nextRangeTestStep(4f)

        val stage = viewModel.stage.value as ComparisonStage.Retest
        assertEquals(RangeTest.Step.Song, stage.rangeTestStep)
        assertTrue(stage.isRecording)
    }

    @Test
    fun `next step is unavailable at the start of the baseline`() = runTest {
        viewModel.startBaseline()

        viewModel.nextRangeTestStep(0.5f)

        assertEquals(RangeTest.Step.ComfortableNote, (viewModel.stage.value as ComparisonStage.Baseline).rangeTestStep)
    }

    @Test
    fun `finish below the gate keeps the baseline recording`() = runTest {
        viewModel.startBaseline()
        viewModel.nextRangeTestStep(4f)
        viewModel.nextRangeTestStep(8f)
        viewModel.nextRangeTestStep(12f)

        viewModel.nextRangeTestStep(16f)

        assertEquals(RangeTest.STEPS.last(), (viewModel.stage.value as ComparisonStage.Baseline).rangeTestStep)
    }

    @Test
    fun `finish at the gate ends the baseline`() = runTest {
        viewModel.startBaseline()
        viewModel.nextRangeTestStep(4f)
        viewModel.nextRangeTestStep(8f)
        viewModel.nextRangeTestStep(12f)
        forceStage((viewModel.stage.value as ComparisonStage.Baseline).copy(sampleCount = RecordingGate.MIN_SAMPLES))

        viewModel.nextRangeTestStep(16f)

        // The real analyzer heard nothing, so it ends insufficient — but it did end.
        assertTrue(viewModel.stage.value is ComparisonStage.BaselineInsufficient)
    }

    @Test
    fun `pitch frames count samples during the baseline`() = runTest {
        viewModel.startBaseline()

        analyzerPitchCallback().invoke(440f, "A4")

        assertEquals(1, (viewModel.stage.value as ComparisonStage.Baseline).sampleCount)
    }

    // ── ComparisonStage.Done invariant ────────────────────────────────────────

    @Test
    fun `Done stage result references before and after profiles`() = runTest {
        val before = fakeProfile(comfortableLow = 250f, comfortableHigh = 680f)
        val after = fakeProfile(comfortableLow = 230f, comfortableHigh = 720f)
        val result = ComparisonResult.compute(
            before = before, beforeTopMatch = null,
            after = after, afterTopMatch = null,
        )
        forceStage(ComparisonStage.Done(result))

        val stage = viewModel.stage.value as ComparisonStage.Done
        assertEquals(before, stage.result.before)
        assertEquals(after, stage.result.after)
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /**
     * Directly set the ViewModel's private _stage via its public [stage] flow
     * is not possible, so we call resetToIntro and use available public APIs
     * to manoeuvre into desired states. For states that can't be reached without
     * the mic (Baseline, Retest), we test the transitions out of them via
     * the public state-mutating methods that accept those states as preconditions.
     *
     * For WarmUp, BaselineInsufficient, RetestInsufficient and Done we reach
     * them by calling [resetToIntro] then using reflection on the private field.
     */
    /** The ViewModel's pitch callback, as the real analyzer would call it per accepted frame. */
    private fun analyzerPitchCallback(): (Float, String) -> Unit {
        val field = WarmUpComparisonViewModel::class.java.getDeclaredField("analyzer")
        field.isAccessible = true
        return (field.get(viewModel) as VoiceAnalyzer).onPitchDetected!!
    }

    private fun forceStage(stage: ComparisonStage) {
        val field = WarmUpComparisonViewModel::class.java.getDeclaredField("_stage")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val flow = field.get(viewModel) as kotlinx.coroutines.flow.MutableStateFlow<ComparisonStage>
        flow.value = stage
    }

    private fun fakeProfile(
        detectedMin: Float = 180f,
        detectedMax: Float = 860f,
        comfortableLow: Float = 250f,
        comfortableHigh: Float = 700f,
        passaggio: Float = 420f,
        sampleCount: Int = 40,
    ) = com.yuriy.diapason.analyzer.VoiceProfile(
        detectedMinHz = detectedMin,
        detectedMaxHz = detectedMax,
        comfortableLowHz = comfortableLow,
        comfortableHighHz = comfortableHigh,
        estimatedPassaggioHz = passaggio,
        sampleCount = sampleCount,
        durationSeconds = 35f,
    )
}

// ── Fake repository ───────────────────────────────────────────────────────────

private class FakeSessionRepository : SessionRepository {
    val saved = mutableListOf<SessionRecord>()
    private val _flow = MutableStateFlow<List<SessionRecord>>(emptyList())

    override suspend fun save(session: SessionRecord) {
        saved.add(session)
        _flow.value = saved.toList()
    }

    override fun observeAll(): Flow<List<SessionRecord>> = _flow
    override suspend fun getAll(): List<SessionRecord> = saved.toList()
    override suspend fun getById(id: String): SessionRecord? = saved.find { it.id == id }
    override suspend fun deleteById(id: String) {
        saved.removeAll { it.id == id }
    }

    override suspend fun count(): Int = saved.size
}
