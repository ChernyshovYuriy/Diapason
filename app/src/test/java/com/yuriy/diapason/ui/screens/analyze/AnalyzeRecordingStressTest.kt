package com.yuriy.diapason.ui.screens.analyze

import android.app.Application
import android.media.AudioRecord
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.yuriy.diapason.MainApp
import com.yuriy.diapason.analytics.AppAnalytics
import com.yuriy.diapason.analyzer.RangeTest
import com.yuriy.diapason.analyzer.RecordingGate
import com.yuriy.diapason.analyzer.VoiceAnalyzer
import com.yuriy.diapason.analyzer.VoiceGroupChoice
import com.yuriy.diapason.data.RecordingKind
import com.yuriy.diapason.showBottomBar
import com.yuriy.diapason.ui.navigation.Screen
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAudioRecord
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random

/**
 * [AnalyzeViewModel] under pressure, with real audio through the real pipeline: Robolectric's
 * `AudioRecord` is fed a synthesized sine (or silence, or a dead microphone), so the actual
 * reader thread, YIN detection, sample gate, per-step profile, classifier and Room save all run.
 *
 * Unlike [AnalyzeViewModelTest], Dispatchers.Main is NOT replaced: work the audio thread posts
 * to the main thread waits on Robolectric's main looper, as it waits on the UI thread in the
 * app, and runs at [idleMain] — so callbacks race the singer's taps as they do on a phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class AnalyzeRecordingStressTest {

    private enum class Audio { Silence, Dead, Low, Mid, High }

    /** What the microphone hears right now; switched mid-recording by the chaos test. */
    @Volatile private var audio = Audio.Mid

    private val mic = object : ShadowAudioRecord.AudioRecordSource {
        private var phase = 0.0
        override fun readInShortArray(data: ShortArray, offset: Int, size: Int, blocking: Boolean): Int {
            val hz = when (audio) {
                Audio.Dead -> return AudioRecord.ERROR_DEAD_OBJECT
                Audio.Silence -> 0.0
                Audio.Low -> 110.0
                Audio.Mid -> 220.0
                Audio.High -> 660.0
            }
            for (i in 0 until size) {
                data[offset + i] = if (hz == 0.0) 0 else (sin(phase) * 12_000).toInt().toShort()
                phase += 2 * PI * hz / 44_100
            }
            Thread.sleep(2) // a real read blocks for its buffer; keep the reader from spinning
            return size
        }
    }

    private lateinit var app: Application
    private lateinit var viewModel: AnalyzeViewModel

    @Before
    fun setUp() {
        ShadowAudioRecord.setSourceProvider { mic }
        app = ApplicationProvider.getApplicationContext()
        viewModel = AnalyzeViewModel(app)
        viewModel.setVoiceChoice(VoiceGroupChoice.UNSURE, AppAnalytics.VoiceGroupSource.Change)
        idleMain()
    }

    @After
    fun tearDown() {
        viewModel.onScreenStopped(AppAnalytics.LeftTo.Exit)
        awaitAnalyzerStopped()
        ShadowAudioRecord.clearSource()
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun idleMain() = shadowOf(Looper.getMainLooper()).idle()

    private val analyzer: VoiceAnalyzer
        get() = AnalyzeViewModel::class.java.getDeclaredField("analyzer")
            .apply { isAccessible = true }.get(viewModel) as VoiceAnalyzer

    private val state get() = viewModel.uiState.value

    private val sampleCount get() = (state as? AnalyzeUiState.Recording)?.sampleCount ?: 0

    /** Lets the audio thread work until [done], running posted main-thread work meanwhile. */
    // Robolectric reports a 22 050-byte minimum buffer, so each analysis frame is a full second
    // of audio (~0.8 s of YIN on the JVM): reaching the 40-sample gate takes ~35 s here.
    private fun awaitUntil(what: String, timeoutMs: Long = 90_000, done: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            idleMain()
            if (done()) return
            Thread.sleep(5)
        }
        fail("timed out waiting for $what (state $state)")
    }

    private fun awaitAnalyzerStopped() = awaitUntil("the analyzer to stop", 3_000) { !analyzer.isRunning }

    private fun savedSessions() = runBlocking { (app as MainApp).sessionRepository.getAll() }

    // ── The real pipeline, end to end ─────────────────────────────────────────

    @Test
    fun `a range test left with enough samples ends in a real, saved result`() {
        val before = savedSessions().size
        audio = Audio.Mid
        viewModel.startRangeTest()
        awaitUntil("the sample gate") { sampleCount >= RecordingGate.MIN_SAMPLES + 5 }

        viewModel.onScreenStopped(AppAnalytics.LeftTo.Background)
        idleMain()

        val result = state as? AnalyzeUiState.ResultReady ?: throw AssertionError("expected a result, got $state")
        // A 220 Hz sine must read as 220 Hz: the whole chain measured what was sung.
        assertTrue("min ${result.profile.detectedMinHz}", abs(result.profile.detectedMinHz - 220f) < 220f * 0.03f)
        assertTrue("max ${result.profile.detectedMaxHz}", abs(result.profile.detectedMaxHz - 220f) < 220f * 0.03f)
        assertEquals(result, viewModel.lastResult)
        assertFalse(analyzer.isRunning)
        awaitUntil("the session to be saved") { savedSessions().size == before + 1 }
        assertEquals(RecordingKind.RANGE_TEST, savedSessions().maxBy { it.timestampMs }.recordingKind)
    }

    @Test
    fun `a range test left as the app closes is discarded, even with enough samples`() {
        val before = savedSessions().size
        audio = Audio.Mid
        viewModel.startRangeTest()
        awaitUntil("the sample gate") { sampleCount >= RecordingGate.MIN_SAMPLES }

        viewModel.onScreenStopped(AppAnalytics.LeftTo.Exit)
        idleMain()

        assertTrue("$state", state is AnalyzeUiState.Idle)
        awaitAnalyzerStopped()
        Thread.sleep(200)
        assertEquals(before, savedSessions().size)
    }

    @Test
    fun `a silent range test left early is abandoned and leaves the microphone off`() {
        audio = Audio.Silence
        viewModel.startRangeTest()
        Thread.sleep(150)
        idleMain()
        assertEquals(0, sampleCount)

        viewModel.onScreenStopped(AppAnalytics.LeftTo.Background)
        idleMain()

        assertTrue("$state", state is AnalyzeUiState.Idle)
        awaitAnalyzerStopped()
        assertTrue(showBottomBar(Screen.Analyze.route, state))
    }

    @Test
    fun `a microphone lost mid-test leaves Recording, so the bottom bar comes back`() {
        audio = Audio.Mid
        viewModel.startRangeTest()
        awaitUntil("some samples") { sampleCount > 5 }

        audio = Audio.Dead
        awaitUntil("the mic-lost state") { state is AnalyzeUiState.InsufficientData }

        awaitAnalyzerStopped()
        assertTrue(showBottomBar(Screen.Analyze.route, state))
        // And the next test starts cleanly once the microphone is back.
        audio = Audio.Mid
        viewModel.resetToIdle()
        viewModel.startRangeTest()
        awaitUntil("a fresh session's samples") { sampleCount > 0 }
        assertEquals(RangeTest.Step.ComfortableNote, (state as AnalyzeUiState.Recording).rangeTestStep)
    }

    @Test
    fun `a free recording stopped past the gate gives a result too`() {
        audio = Audio.High
        viewModel.startRecording()
        awaitUntil("the sample gate") { sampleCount >= RecordingGate.MIN_SAMPLES }

        viewModel.stopRecording()
        idleMain()

        val result = state as? AnalyzeUiState.ResultReady ?: throw AssertionError("expected a result, got $state")
        assertTrue(abs(result.profile.detectedMaxHz - 660f) < 660f * 0.03f)
    }

    // ── Chaos: random taps and system events against a live microphone ────────

    /**
     * Every seed plays a random sequence of what the screen allows and what Android can do —
     * starts (double taps included), Next, ticks, Cancel, Stop, the screen stopping in all three
     * ways, the voice prompt, Try again, the mic changing or dying mid-take — while the audio
     * thread keeps delivering samples. After every action the invariants that make the screen
     * usable must hold:
     *  - Recording is shown only while the analyzer really runs, so the hidden bottom bar and
     *    the Next/Cancel/Stop buttons always have a live recording behind them (no dead end);
     *  - once Recording is gone, the microphone is off soon after (nothing records off-screen);
     *  - the "can't hear you" hint is never shown over a take that has heard something;
     *  - nothing throws.
     */
    @Test
    fun `random taps and system events never strand the screen or the microphone`() {
        val seeds = 25
        val actionsPerSeed = 60
        for (seed in 0 until seeds) {
            val rnd = Random(seed)
            var simSeconds = 0f
            val log = mutableListOf<String>()
            try {
                repeat(actionsPerSeed) {
                    val action = rnd.nextInt(16)
                    log += "$action@${"%.1f".format(simSeconds)}/${state::class.simpleName}"
                    when (action) {
                        0, 1 -> if (state !is AnalyzeUiState.Recording && state !is AnalyzeUiState.ConfirmVoiceGroup) {
                            simSeconds = 0f
                            viewModel.startRangeTest()
                            if (rnd.nextInt(4) == 0) viewModel.startRangeTest() // double tap
                        }
                        2 -> if (state !is AnalyzeUiState.Recording && state !is AnalyzeUiState.ConfirmVoiceGroup) {
                            simSeconds = 0f
                            viewModel.startRecording()
                        }
                        3, 4 -> { simSeconds += rnd.nextFloat() * 6f; viewModel.onRangeTestTick(simSeconds) }
                        5, 6 -> viewModel.nextRangeTestStep(simSeconds)
                        7 -> viewModel.onNoPitchHintTick(simSeconds + rnd.nextFloat() * 5f)
                        8 -> if ((state as? AnalyzeUiState.Recording)?.cancelPrompted == true) {
                            viewModel.resolveCancelPrompt(AppAnalytics.CancelChoice.entries.random(rnd))
                        } else {
                            viewModel.cancelRangeTest()
                        }
                        9 -> viewModel.stopRecording()
                        10 -> viewModel.onScreenStopped(AppAnalytics.LeftTo.entries.random(rnd))
                        11 -> if (state is AnalyzeUiState.ConfirmVoiceGroup) {
                            viewModel.resolveVoiceGroupCheck(AppAnalytics.MismatchAction.entries.random(rnd))
                        }
                        12 -> if (state is AnalyzeUiState.ResultReady || state is AnalyzeUiState.InsufficientData) {
                            viewModel.resetToIdle()
                        }
                        13 -> audio = Audio.entries.random(rnd)
                        14 -> if (state !is AnalyzeUiState.Recording) {
                            viewModel.setVoiceChoice(VoiceGroupChoice.entries.random(rnd), AppAnalytics.VoiceGroupSource.Change)
                        }
                        else -> Thread.sleep(rnd.nextLong(5, 120)) // let the singer sing
                    }
                    idleMain()
                    checkInvariants()
                }
            } catch (e: Throwable) {
                throw AssertionError("seed $seed after ${log.joinToString(" ")}: ${e.message}", e)
            } finally {
                viewModel.onScreenStopped(AppAnalytics.LeftTo.Exit)
                idleMain()
                audio = Audio.Mid
                awaitAnalyzerStopped()
                viewModel.resetToIdle()
            }
        }
    }

    private fun checkInvariants() {
        val now = state
        if (now is AnalyzeUiState.Recording) {
            assertTrue("Recording shown with no live recording behind it: $now", analyzer.isRunning)
        } else {
            // The reader thread may still be finishing its teardown; it must not keep going.
            awaitUntil("the microphone to turn off after leaving Recording", 2_000) { !analyzer.isRunning }
        }
        assertEquals("bottom bar hidden without a recording", now !is AnalyzeUiState.Recording,
            showBottomBar(Screen.Analyze.route, now))
        if (now is AnalyzeUiState.Recording && now.noPitchHint) {
            assertEquals("hint over a take that heard something", 0, now.sampleCount)
        }
    }
}
