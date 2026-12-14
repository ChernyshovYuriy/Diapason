package com.yuriy.diapason.ui.screens.analyze

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.yuriy.diapason.MainApp
import com.yuriy.diapason.R
import com.yuriy.diapason.analytics.AppAnalytics
import com.yuriy.diapason.analyzer.ALL_FACH
import com.yuriy.diapason.analyzer.FachClassifier
import com.yuriy.diapason.analyzer.RangeTest
import com.yuriy.diapason.analyzer.RecordingGate
import com.yuriy.diapason.analyzer.VoiceAnalyzer
import com.yuriy.diapason.analyzer.VoiceGroup
import com.yuriy.diapason.analyzer.VoiceGroupChoice
import com.yuriy.diapason.analyzer.VoiceProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Tests for [AnalyzeViewModel]'s recording lifecycle.
 *
 * [VoiceAnalyzer] constructs a real `AudioRecord`, so — matching the established
 * pattern in `WarmUpComparisonViewModelTest` — these run under Robolectric rather
 * than pure JVM. Robolectric's `AudioRecord` shadow reports `STATE_INITIALIZED`,
 * so `analyzer.start()` genuinely succeeds and `isRunning` becomes true, letting
 * these tests exercise the real start/stop guards rather than only reasoning
 * about them (verified directly before writing this file: a throwaway experiment
 * confirmed `startRecording()` runs cleanly end-to-end under Robolectric, with no
 * crash from the `AppAnalytics`/Firebase calls inside it either).
 *
 * This is the first test file for [AnalyzeViewModel] — previously untested,
 * flagged as a coverage gap in the 2026-09-01 audit.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AnalyzeViewModelTest {

    private lateinit var viewModel: AnalyzeViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        viewModel = AnalyzeViewModel(
            ApplicationProvider.getApplicationContext<Application>()
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // ── Baseline sanity ───────────────────────────────────────────────────────

    @Test
    fun `initial state is Idle`() = runTest {
        assertTrue(viewModel.uiState.value is AnalyzeUiState.Idle)
    }

    @Test
    fun `startRecording from Idle transitions to Recording`() = runTest {
        viewModel.startRecording()
        assertTrue(viewModel.uiState.value is AnalyzeUiState.Recording)
    }

    @Test
    fun `stopRecording without a prior startRecording is a no-op and does not crash`() {
        // Mirrors VoiceAnalyzer.stop()'s own "not running" guard at the ViewModel
        // layer, which was tested directly for VoiceAnalyzer itself but never at
        // this layer — found during a second, separate adversarial audit pass.
        viewModel.stopRecording()
        assertTrue(
            "stopRecording() with nothing running must leave the state at Idle",
            viewModel.uiState.value is AnalyzeUiState.Idle
        )
    }

    // ── BUG-04 regression: a redundant start() must not desync the visible counter ──
    //
    // VoiceAnalyzer.start() already no-ops internally if already running, but
    // without a mirroring guard in the ViewModel, a redundant call (e.g. a
    // double-tap on Start before the UI visually responds) still reset _uiState
    // to a fresh Recording(sampleCount = 0) while the real, still-running
    // analyzer kept accumulating from the original session — desyncing the
    // visible counter from the real pitch-sample buffer. See KNOWN_ISSUES.md.

    @Test
    fun `startRecording while already recording does not reset the visible sample count`() {
        viewModel.startRecording()
        // Simulate samples having already accumulated during the real, still-running
        // session — mirrors what a legitimate recording in progress looks like partway
        // through, without needing to feed real audio through YIN.
        forceUiState(
            AnalyzeUiState.Recording(currentNote = "A4", currentHz = 440f, sampleCount = 12)
        )

        // A redundant start() call must be a complete no-op.
        viewModel.startRecording()

        val state = viewModel.uiState.value
        assertTrue("Expected Recording but got $state", state is AnalyzeUiState.Recording)
        assertEquals(
            "A redundant startRecording() call must not reset the sample count",
            12, (state as AnalyzeUiState.Recording).sampleCount
        )
    }

    @Test
    fun `startRecording while already recording does not change the current note or pitch`() {
        viewModel.startRecording()
        forceUiState(
            AnalyzeUiState.Recording(currentNote = "A4", currentHz = 440f, sampleCount = 12)
        )

        viewModel.startRecording()

        val state = viewModel.uiState.value as AnalyzeUiState.Recording
        assertEquals("A4", state.currentNote)
        assertEquals(440f, state.currentHz, 0.01f)
    }

    // ── onScreenStopped — the real abandon path ──────────────────────────────
    //
    // analysis_abandoned used to fire only from onCleared(), which an activity-scoped
    // ViewModel almost never reaches (a swipe-away kills the process without it), so
    // the event never fired in production. onScreenStopped() is driven by the screen's
    // ON_STOP instead.

    @Test
    fun `onScreenStopped while recording returns to Idle and stops the analyzer`() {
        viewModel.startRecording()
        forceUiState(AnalyzeUiState.Recording(currentNote = "A4", currentHz = 440f, sampleCount = 12))

        viewModel.onScreenStopped()

        assertTrue(viewModel.uiState.value is AnalyzeUiState.Idle)
        // If the analyzer were still running, startRecording()'s isRunning guard would
        // no-op and leave the state at Idle — reaching a fresh Recording proves it stopped.
        viewModel.startRecording()
        val state = viewModel.uiState.value
        assertTrue("Expected Recording but got $state", state is AnalyzeUiState.Recording)
        assertEquals(0, (state as AnalyzeUiState.Recording).sampleCount)
    }

    @Test
    fun `onScreenStopped when not recording leaves the state untouched`() {
        val insufficient = AnalyzeUiState.InsufficientData("too few")
        forceUiState(insufficient)

        viewModel.onScreenStopped()

        assertEquals(insufficient, viewModel.uiState.value)
    }

    // ── setVoiceChoice ────────────────────────────────────────────────────────

    @Test
    fun `setVoiceChoice records the choice and exposes it`() {
        assertNull("unanswered until the first-run prompt", viewModel.voiceChoice.value)

        viewModel.setVoiceChoice(VoiceGroupChoice.FEMALE, AppAnalytics.VoiceGroupSource.FirstRun)

        assertEquals(VoiceGroupChoice.FEMALE, viewModel.voiceChoice.value)
    }

    @Test
    fun `setVoiceChoice leaves the previous result as it was recorded`() {
        val tenor = ALL_FACH.first { it.rangeMinHz == 130f && it.rangeMaxHz == 523f }
        val profile = VoiceProfile(
            tenor.rangeMinHz, tenor.rangeMaxHz, tenor.tessituraMinHz, tenor.tessituraMaxHz,
            tenor.passaggioHz, 60, 30f,
        )
        forceLastResult(AnalyzeUiState.ResultReady(profile, FachClassifier.classify(profile)))

        viewModel.setVoiceChoice(VoiceGroupChoice.FEMALE, AppAnalytics.VoiceGroupSource.Change)

        // The switch is per recording: flipping it for the next singer must not move the
        // previous singer's result into the other half of the table.
        val last = viewModel.lastResult!!
        assertEquals(profile, last.profile)
        assertTrue(last.matches.any { it.fach.voiceGroup == VoiceGroup.MALE })
        assertEquals(FachClassifier.classify(profile), last.matches)
    }

    // ── Early Stop below the sample gate ──────────────────────────────────────
    //
    // 40% of insufficient results in production were 20–39 samples: users pressed Stop
    // seconds short. The first Stop below the gate now keeps recording with a prompt.

    @Test
    fun `first stop below the gate keeps recording and prompts`() {
        viewModel.startRecording()
        forceUiState(AnalyzeUiState.Recording(sampleCount = 12))

        viewModel.stopRecording()

        val state = viewModel.uiState.value
        assertTrue("Expected Recording but got $state", state is AnalyzeUiState.Recording)
        assertTrue((state as AnalyzeUiState.Recording).earlyStopPrompted)
        assertEquals(12, state.sampleCount)
    }

    @Test
    fun `second stop below the gate finishes as insufficient, showing the progress`() {
        viewModel.startRecording()
        forceUiState(AnalyzeUiState.Recording(sampleCount = 12))
        viewModel.stopRecording()

        viewModel.stopRecording()

        val state = viewModel.uiState.value
        assertTrue("Expected InsufficientData but got $state", state is AnalyzeUiState.InsufficientData)
        assertTrue((state as AnalyzeUiState.InsufficientData).reason.contains("12"))
    }

    @Test
    fun `stop at the gate does not prompt`() {
        viewModel.startRecording()
        forceUiState(AnalyzeUiState.Recording(sampleCount = RecordingGate.MIN_SAMPLES))

        viewModel.stopRecording()

        // The real analyzer heard nothing, so this ends insufficient — but without a prompt.
        assertTrue(viewModel.uiState.value is AnalyzeUiState.InsufficientData)
    }

    @Test
    fun `reaching the gate after a prompt finishes the take without a second Stop`() {
        viewModel.startRecording()
        forceUiState(
            AnalyzeUiState.Recording(sampleCount = RecordingGate.MIN_SAMPLES - 1, earlyStopPrompted = true)
        )

        analyzerPitchCallback().invoke(440f, "A4")

        // The real analyzer heard nothing, so it ends insufficient — but it did end.
        assertTrue(viewModel.uiState.value is AnalyzeUiState.InsufficientData)
    }

    @Test
    fun `reaching the gate without a prompt keeps recording`() {
        viewModel.startRecording()
        forceUiState(AnalyzeUiState.Recording(sampleCount = RecordingGate.MIN_SAMPLES - 1))

        analyzerPitchCallback().invoke(440f, "A4")

        val state = viewModel.uiState.value as AnalyzeUiState.Recording
        assertEquals(RecordingGate.MIN_SAMPLES, state.sampleCount)
        assertFalse(state.earlyStopPrompted)
    }

    // ── Microphone failure ────────────────────────────────────────────────────

    @Test
    fun `a microphone that fails to start leaves Recording for the error state`() {
        // Before the fix the state stayed Recording with a Stop button that did nothing.
        replaceAnalyzer(VoiceAnalyzer(TestScope(UnconfinedTestDispatcher()), createRecorder = { _, _ -> null }))

        viewModel.startRecording()

        val state = viewModel.uiState.value
        assertTrue("Expected InsufficientData but got $state", state is AnalyzeUiState.InsufficientData)
    }

    // ── Guided range test ─────────────────────────────────────────────────────

    @Test
    fun `the range test starts on its first exercise`() {
        viewModel.startRangeTest()

        val state = viewModel.uiState.value as AnalyzeUiState.Recording
        assertEquals(RangeTest.Step.ComfortableNote, state.rangeTestStep)
        assertEquals(RangeTest.Step.ComfortableNote.seconds, state.stepSecondsLeft)
    }

    @Test
    fun `the range test moves to the exercise for the elapsed time`() {
        viewModel.startRangeTest()

        viewModel.onRangeTestTick(RangeTest.stepStartSeconds(RangeTest.Step.SlideUp) + 2f)

        val state = viewModel.uiState.value as AnalyzeUiState.Recording
        assertEquals(RangeTest.Step.SlideUp, state.rangeTestStep)
        assertEquals(RangeTest.Step.SlideUp.seconds - 2, state.stepSecondsLeft)
    }

    @Test
    fun `the range test finishes by itself after the last exercise`() {
        viewModel.startRangeTest()

        viewModel.onRangeTestTick(RangeTest.TOTAL_SECONDS.toFloat())

        // The real analyzer heard nothing, so this ends insufficient — but with no Stop pressed.
        assertTrue(viewModel.uiState.value is AnalyzeUiState.InsufficientData)
    }

    @Test
    fun `a free recording has no exercises and ignores range-test ticks`() {
        viewModel.startRecording()

        viewModel.onRangeTestTick(RangeTest.TOTAL_SECONDS.toFloat())

        val state = viewModel.uiState.value as AnalyzeUiState.Recording
        assertNull(state.rangeTestStep)
    }

    @Test
    fun `leaving the screen during the range test abandons it`() {
        viewModel.startRangeTest()

        viewModel.onScreenStopped()

        assertTrue(viewModel.uiState.value is AnalyzeUiState.Idle)
    }

    @Test
    fun `leaving the range test with enough samples finishes it instead of abandoning it`() {
        viewModel.startRangeTest()
        forceUiState(recordingState().copy(sampleCount = RecordingGate.MIN_SAMPLES))

        viewModel.onScreenStopped()

        // The real analyzer heard nothing, so it ends insufficient — but it was finished, not dropped.
        assertTrue(viewModel.uiState.value is AnalyzeUiState.InsufficientData)
    }

    @Test
    fun `leaving the range test below the gate still abandons it`() {
        viewModel.startRangeTest()
        forceUiState(recordingState().copy(sampleCount = RecordingGate.MIN_SAMPLES - 1))

        viewModel.onScreenStopped()

        assertTrue(viewModel.uiState.value is AnalyzeUiState.Idle)
    }

    @Test
    fun `leaving the range test as the activity finishes abandons it even with enough samples`() {
        viewModel.startRangeTest()
        forceUiState(recordingState().copy(sampleCount = RecordingGate.MIN_SAMPLES))

        viewModel.onScreenStopped(AppAnalytics.LeftTo.Exit)

        assertTrue(viewModel.uiState.value is AnalyzeUiState.Idle)
    }

    @Test
    fun `leaving a free recording with enough samples still abandons it`() {
        viewModel.startRecording()
        forceUiState(AnalyzeUiState.Recording(sampleCount = RecordingGate.MIN_SAMPLES))

        viewModel.onScreenStopped()

        assertTrue(viewModel.uiState.value is AnalyzeUiState.Idle)
    }

    // ── "Can't hear you yet" ──────────────────────────────────────────────────

    @Test
    fun `nothing heard for a few seconds shows the no-pitch hint`() {
        viewModel.startRangeTest()

        viewModel.onNoPitchHintTick(RecordingGate.NO_PITCH_HINT_SECONDS - 0.5f)
        assertFalse(recordingState().noPitchHint)

        viewModel.onNoPitchHintTick(RecordingGate.NO_PITCH_HINT_SECONDS)
        assertTrue(recordingState().noPitchHint)
    }

    @Test
    fun `the hint timer fires once the hint delay has passed`() = runTest {
        viewModel.startRecording()

        advanceTimeBy((RecordingGate.NO_PITCH_HINT_SECONDS * 1000).toLong() - 100)
        assertFalse(recordingState().noPitchHint)
        advanceTimeBy(200)

        assertTrue(recordingState().noPitchHint)
    }

    @Test
    fun `the first detected pitch clears the no-pitch hint for good`() {
        viewModel.startRecording()
        viewModel.onNoPitchHintTick(RecordingGate.NO_PITCH_HINT_SECONDS)

        analyzerPitchCallback().invoke(220f, "A3")
        viewModel.onNoPitchHintTick(10f)

        assertFalse(recordingState().noPitchHint)
    }

    @Test
    fun `range-test ticks keep the no-pitch hint`() {
        viewModel.startRangeTest()
        viewModel.onNoPitchHintTick(RecordingGate.NO_PITCH_HINT_SECONDS)

        viewModel.onRangeTestTick(RecordingGate.NO_PITCH_HINT_SECONDS + 1f)

        assertTrue(recordingState().noPitchHint)
    }

    // ── Next step and Cancel replace Stop in the range test ───────────────────

    private fun recordingState() = viewModel.uiState.value as AnalyzeUiState.Recording

    @Test
    fun `next step is unavailable at the start of the range test`() {
        viewModel.startRangeTest()

        assertFalse(recordingState().canAdvance)
        viewModel.nextRangeTestStep(0.5f)

        assertEquals(RangeTest.Step.ComfortableNote, recordingState().rangeTestStep)
    }

    @Test
    fun `next step keeps recording and starts the following exercise`() {
        viewModel.startRangeTest()
        viewModel.onRangeTestTick(4f)
        assertTrue(recordingState().canAdvance)

        viewModel.nextRangeTestStep(4f)

        assertEquals(RangeTest.Step.Song, recordingState().rangeTestStep)
        assertEquals(RangeTest.Step.Song.seconds, recordingState().stepSecondsLeft)
        assertFalse(recordingState().canAdvance)
    }

    @Test
    fun `ticks after next step follow the shifted timetable`() {
        viewModel.startRangeTest()
        viewModel.nextRangeTestStep(4f)

        viewModel.onRangeTestTick(4f + RangeTest.Step.Song.seconds)

        assertEquals(RangeTest.Step.SlideUp, recordingState().rangeTestStep)
    }

    /** Next at 4 s, 8 s and 12 s: on the last exercise from 12 s. */
    private fun reachLastStep() {
        viewModel.startRangeTest()
        viewModel.nextRangeTestStep(4f)
        viewModel.nextRangeTestStep(8f)
        viewModel.nextRangeTestStep(12f)
        assertEquals(RangeTest.STEPS.last(), recordingState().rangeTestStep)
    }

    @Test
    fun `finish below the gate keeps recording, so a tap can't fail the take`() {
        reachLastStep()

        viewModel.nextRangeTestStep(16f)

        assertEquals(RangeTest.STEPS.last(), recordingState().rangeTestStep)
    }

    @Test
    fun `finish at the gate ends the test`() {
        reachLastStep()
        forceUiState(recordingState().copy(sampleCount = RecordingGate.MIN_SAMPLES))

        viewModel.nextRangeTestStep(16f)

        // The real analyzer heard nothing, so it ends insufficient — but it did end.
        assertTrue(viewModel.uiState.value is AnalyzeUiState.InsufficientData)
    }

    @Test
    fun `cancelling the range test returns to Idle without a result`() {
        viewModel.startRangeTest()

        viewModel.cancelRangeTest()

        assertTrue(viewModel.uiState.value is AnalyzeUiState.Idle)
        assertNull(viewModel.lastResult)
    }

    @Test
    fun `cancel below the gate discards at once without asking`() {
        viewModel.startRangeTest()
        forceUiState(recordingState().copy(sampleCount = RecordingGate.MIN_SAMPLES - 1))

        viewModel.cancelRangeTest()

        assertTrue(viewModel.uiState.value is AnalyzeUiState.Idle)
    }

    /** In the slides with enough sung, Cancel pressed: the prompt is up. */
    private fun cancelWithEnoughSung() {
        viewModel.startRangeTest()
        viewModel.onRangeTestTick(RangeTest.stepEndSeconds(RangeTest.Step.Song) + 2f)
        forceUiState(recordingState().copy(sampleCount = RecordingGate.MIN_SAMPLES))
        viewModel.cancelRangeTest()
    }

    @Test
    fun `cancel with enough sung asks first and keeps recording`() {
        cancelWithEnoughSung()

        assertTrue(recordingState().cancelPrompted)
        assertEquals(RangeTest.Step.SlideUp, recordingState().rangeTestStep)
    }

    @Test
    fun `use what I sang finishes the take`() {
        cancelWithEnoughSung()

        viewModel.resolveCancelPrompt(AppAnalytics.CancelChoice.Use)

        // The real analyzer heard nothing, so it ends insufficient — but it was finished, not dropped.
        assertTrue(viewModel.uiState.value is AnalyzeUiState.InsufficientData)
    }

    @Test
    fun `discard from the prompt returns to Idle without a result`() {
        cancelWithEnoughSung()

        viewModel.resolveCancelPrompt(AppAnalytics.CancelChoice.Discard)

        assertTrue(viewModel.uiState.value is AnalyzeUiState.Idle)
        assertNull(viewModel.lastResult)
    }

    @Test
    fun `keep singing closes the prompt and the test goes on`() {
        cancelWithEnoughSung()

        viewModel.resolveCancelPrompt(AppAnalytics.CancelChoice.KeepSinging)

        assertFalse(recordingState().cancelPrompted)
        viewModel.onRangeTestTick(RangeTest.stepEndSeconds(RangeTest.Step.Song) + 4f)
        assertEquals(RangeTest.Step.SlideUp, recordingState().rangeTestStep)
    }

    @Test
    fun `ticks and new pitches keep the prompt up`() {
        cancelWithEnoughSung()

        viewModel.onRangeTestTick(RangeTest.stepEndSeconds(RangeTest.Step.Song) + 3f)
        analyzerPitchCallback().invoke(220f, "A3")

        assertTrue(recordingState().cancelPrompted)
    }

    @Test
    fun `the test ending on its own while the prompt is up still gives the take`() {
        cancelWithEnoughSung()

        viewModel.onRangeTestTick(RangeTest.TOTAL_SECONDS.toFloat())

        assertTrue(viewModel.uiState.value is AnalyzeUiState.InsufficientData)
    }

    @Test
    fun `an answer with no cancel prompt showing is ignored`() {
        viewModel.startRangeTest()

        viewModel.resolveCancelPrompt(AppAnalytics.CancelChoice.Discard)
        viewModel.resolveCancelPrompt(AppAnalytics.CancelChoice.Use)

        assertFalse(recordingState().cancelPrompted)
        assertEquals(RangeTest.Step.ComfortableNote, recordingState().rangeTestStep)
    }

    @Test
    fun `next step and cancel do nothing in a free recording`() {
        viewModel.startRecording()

        viewModel.nextRangeTestStep(30f)
        viewModel.cancelRangeTest()

        assertNull(recordingState().rangeTestStep)
    }

    // ── Voice-group check ─────────────────────────────────────────────────────
    //
    // A take that fits the other half of the table clearly better asks before it is
    // ranked, logged or saved (VoiceGroupCheck).

    /** Soprano-range take: the median of "Male" takes that won countertenor in 2.7.0. */
    private val femaleRangeTake = VoiceProfile(220f, 932f, 370f, 740f, 587f, 120, 40f)

    /** Lyric baritone take: fits Male. */
    private val baritoneTake = VoiceProfile(117f, 349f, 147f, 262f, 196f, 120, 40f)

    private fun recordAsMale(profile: VoiceProfile) {
        viewModel.setVoiceChoice(VoiceGroupChoice.MALE, AppAnalytics.VoiceGroupSource.Change)
        viewModel.onProfileReady(profile)
    }

    @Test
    fun `a take that fits the chosen group goes straight to the result`() {
        recordAsMale(baritoneTake)

        assertTrue(viewModel.uiState.value is AnalyzeUiState.ResultReady)
    }

    @Test
    fun `a take that fits the other group asks first and produces no result yet`() {
        recordAsMale(femaleRangeTake)

        val state = viewModel.uiState.value
        assertTrue("Expected ConfirmVoiceGroup but got $state", state is AnalyzeUiState.ConfirmVoiceGroup)
        state as AnalyzeUiState.ConfirmVoiceGroup
        assertEquals(VoiceGroupChoice.MALE, state.chosen)
        assertEquals(VoiceGroupChoice.FEMALE, state.suggested)
        assertNull("nothing is shown as a result before the answer", viewModel.lastResult)
    }

    @Test
    fun `Switch ranks the take within the suggested group and keeps it for the next take`() {
        recordAsMale(femaleRangeTake)

        viewModel.resolveVoiceGroupCheck(AppAnalytics.MismatchAction.Switch)

        val result = viewModel.uiState.value as AnalyzeUiState.ResultReady
        assertTrue(result.matches.all { it.fach.voiceGroup == VoiceGroup.FEMALE })
        assertEquals(VoiceGroupChoice.FEMALE, viewModel.voiceChoice.value)
    }

    @Test
    fun `Keep ranks the take within the chosen group and is not asked again for it`() {
        recordAsMale(femaleRangeTake)
        assertTrue(viewModel.uiState.value is AnalyzeUiState.ConfirmVoiceGroup)

        viewModel.resolveVoiceGroupCheck(AppAnalytics.MismatchAction.Keep)

        val result = viewModel.uiState.value as AnalyzeUiState.ResultReady
        assertTrue(result.matches.all { it.fach.voiceGroup == VoiceGroup.MALE })
        assertEquals(VoiceGroupChoice.MALE, viewModel.voiceChoice.value)

        // A falsetto singer or a low female voice shouldn't be asked every session.
        viewModel.onProfileReady(femaleRangeTake)
        assertTrue(viewModel.uiState.value is AnalyzeUiState.ResultReady)
    }

    @Test
    fun `changing the switch after Keep asks again — likely a different singer`() {
        recordAsMale(femaleRangeTake)
        viewModel.resolveVoiceGroupCheck(AppAnalytics.MismatchAction.Keep)

        viewModel.setVoiceChoice(VoiceGroupChoice.FEMALE, AppAnalytics.VoiceGroupSource.Change)
        recordAsMale(femaleRangeTake)

        assertTrue(viewModel.uiState.value is AnalyzeUiState.ConfirmVoiceGroup)
    }

    @Test
    fun `Dismiss ranks within the chosen group but asks again next time`() {
        recordAsMale(femaleRangeTake)

        viewModel.resolveVoiceGroupCheck(AppAnalytics.MismatchAction.Dismiss)

        val result = viewModel.uiState.value as AnalyzeUiState.ResultReady
        assertTrue(result.matches.all { it.fach.voiceGroup == VoiceGroup.MALE })
        viewModel.onProfileReady(femaleRangeTake)
        assertTrue(viewModel.uiState.value is AnalyzeUiState.ConfirmVoiceGroup)
    }

    @Test
    fun `Discard throws the take away and leaves the previous result alone`() {
        val previous = AnalyzeUiState.ResultReady(baritoneTake, FachClassifier.classify(baritoneTake, VoiceGroup.MALE))
        forceLastResult(previous)
        recordAsMale(femaleRangeTake)

        viewModel.resolveVoiceGroupCheck(AppAnalytics.MismatchAction.Discard)

        assertTrue(viewModel.uiState.value is AnalyzeUiState.Idle)
        assertEquals(previous, viewModel.lastResult)
    }

    @Test
    fun `an answer with no prompt showing is ignored`() {
        viewModel.resolveVoiceGroupCheck(AppAnalytics.MismatchAction.Switch)

        assertTrue(viewModel.uiState.value is AnalyzeUiState.Idle)
        assertNull(viewModel.voiceChoice.value)
    }

    // ── Held voice type ───────────────────────────────────────────────────────
    //
    // Results names the voice type held across recent recordings (VoiceTypeHold): one take
    // elsewhere doesn't change it, three of the last five do.

    private val lyricTenorTake = ALL_FACH.first { it.nameRes == R.string.fach_name_lyric_tenor }.let {
        VoiceProfile(it.rangeMinHz, it.rangeMaxHz, it.tessituraMinHz, it.tessituraMaxHz, it.passaggioHz, 120, 40f)
    }

    /**
     * Empties the session database — shared by every test in this JVM — and waits for the
     * ViewModel's first read of it, then starts that read from none too.
     */
    private fun startWithNoSavedSessions() {
        val repository = ApplicationProvider.getApplicationContext<MainApp>().sessionRepository
        runBlocking { repository.getAll().forEach { repository.deleteById(it.id) } }
        val field = AnalyzeViewModel::class.java.getDeclaredField("savedSessions")
        field.isAccessible = true
        val deadline = System.currentTimeMillis() + 5_000
        while (field.get(viewModel) == null && System.currentTimeMillis() < deadline) Thread.sleep(10)
        field.set(viewModel, emptyList<Any>())
    }

    private fun lastVoiceType() = (viewModel.uiState.value as AnalyzeUiState.ResultReady).voiceType!!

    @Test
    fun `the first take names its own family`() {
        startWithNoSavedSessions()

        recordAsMale(baritoneTake)

        assertEquals(R.string.fach_category_baritone, lastVoiceType().familyRes)
        assertEquals(1, lastVoiceType().recent)
    }

    @Test
    fun `one take elsewhere keeps the voice type`() {
        startWithNoSavedSessions()
        recordAsMale(baritoneTake)
        recordAsMale(baritoneTake)

        recordAsMale(lyricTenorTake)

        assertEquals(R.string.fach_category_baritone, lastVoiceType().familyRes)
        assertEquals(2, lastVoiceType().agreeing)
        assertEquals(3, lastVoiceType().recent)
        assertNull(lastVoiceType().previousFamilyRes)
    }

    @Test
    fun `three takes elsewhere change the voice type and say from what`() {
        startWithNoSavedSessions()
        recordAsMale(baritoneTake)
        repeat(2) { recordAsMale(lyricTenorTake) }
        assertEquals(R.string.fach_category_baritone, lastVoiceType().familyRes)

        recordAsMale(lyricTenorTake)

        assertEquals(R.string.fach_category_tenor, lastVoiceType().familyRes)
        assertEquals(R.string.fach_category_baritone, lastVoiceType().previousFamilyRes)
    }

    @Test
    fun `takes recorded with another voice choice don't count`() {
        startWithNoSavedSessions()
        repeat(3) { recordAsMale(baritoneTake) }
        viewModel.setVoiceChoice(VoiceGroupChoice.UNSURE, AppAnalytics.VoiceGroupSource.Change)

        viewModel.onProfileReady(lyricTenorTake)

        assertEquals(1, lastVoiceType().recent)
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /**
     * Directly set the ViewModel's private `_uiState`, mirroring the `forceStage`
     * pattern already established in `WarmUpComparisonViewModelTest` — needed here
     * to simulate mid-session state without feeding real audio through YIN.
     */
    /** The ViewModel's pitch callback, as the real analyzer would call it per accepted frame. */
    private fun analyzerPitchCallback(): (Float, String) -> Unit {
        val field = AnalyzeViewModel::class.java.getDeclaredField("analyzer")
        field.isAccessible = true
        return (field.get(viewModel) as VoiceAnalyzer).onPitchDetected!!
    }

    private fun replaceAnalyzer(analyzer: VoiceAnalyzer) {
        val field = AnalyzeViewModel::class.java.getDeclaredField("analyzer")
        field.isAccessible = true
        field.set(viewModel, analyzer)
    }

    private fun forceLastResult(result: AnalyzeUiState.ResultReady) {
        val field = AnalyzeViewModel::class.java.getDeclaredField("_lastResult")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val flow = field.get(viewModel) as MutableStateFlow<AnalyzeUiState.ResultReady?>
        flow.value = result
    }

    private fun forceUiState(state: AnalyzeUiState) {
        val field = AnalyzeViewModel::class.java.getDeclaredField("_uiState")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val flow = field.get(viewModel) as MutableStateFlow<AnalyzeUiState>
        flow.value = state
    }
}
