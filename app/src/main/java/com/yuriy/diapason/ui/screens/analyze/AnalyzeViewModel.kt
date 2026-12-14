package com.yuriy.diapason.ui.screens.analyze

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.yuriy.diapason.MainApp
import com.yuriy.diapason.R
import com.yuriy.diapason.ReviewHelper
import com.yuriy.diapason.analytics.AppAnalytics
import com.yuriy.diapason.analyzer.FachClassifier
import com.yuriy.diapason.analyzer.FachDefinition
import com.yuriy.diapason.analyzer.FachMatch
import com.yuriy.diapason.analyzer.HeldVoiceType
import com.yuriy.diapason.analyzer.RangeTest
import com.yuriy.diapason.analyzer.RangeTestRun
import com.yuriy.diapason.analyzer.RecordingGate
import com.yuriy.diapason.analyzer.VoiceAnalyzer
import com.yuriy.diapason.analyzer.VoiceAnalyzerStrings
import com.yuriy.diapason.analyzer.VoiceGroupCheck
import com.yuriy.diapason.analyzer.VoiceGroupChoice
import com.yuriy.diapason.analyzer.VoiceProfile
import com.yuriy.diapason.analyzer.VoiceTypeHold
import com.yuriy.diapason.analyzer.VoiceTypeReader
import com.yuriy.diapason.data.RecordingKind
import com.yuriy.diapason.data.SessionRecord
import com.yuriy.diapason.data.comparableWithLatest
import com.yuriy.diapason.data.recordedWith
import com.yuriy.diapason.data.repository.SessionRepository
import com.yuriy.diapason.data.toTimedProfile
import com.yuriy.diapason.insufficientMessage
import com.yuriy.diapason.keepSingingMessage
import com.yuriy.diapason.localizedString
import com.yuriy.diapason.logging.AppLogger
import com.yuriy.diapason.reminder.ReminderScheduler
import com.yuriy.diapason.settings.VoiceGroupPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

private const val TAG = "AnalyzeViewModel"

// ── UI State ─────────────────────────────────────────────────────────────────

sealed interface AnalyzeUiState {
    /** Idle — waiting for the user to press Start */
    object Idle : AnalyzeUiState

    /** Actively recording and detecting pitch */
    data class Recording(
        val currentNote: String = "—",
        val currentHz: Float = 0f,
        val sampleCount: Int = 0,
        val statusMessage: String = "",
        /**
         * Stop was pressed below the sample gate: recording continues with a "keep singing"
         * prompt, and the next Stop finishes anyway. Cleared once the gate is reached.
         */
        val earlyStopPrompted: Boolean = false,
        /** The range-test exercise running now; null for a free recording. */
        val rangeTestStep: RangeTest.Step? = null,
        /** Seconds left in [rangeTestStep]. */
        val stepSecondsLeft: Int = 0,
        /** Next step / Finish is available ([RangeTestRun.canAdvance]). */
        val canAdvance: Boolean = false,
        /** Nothing heard yet ([RecordingGate.showNoPitchHint]): "sing louder or move closer". */
        val noPitchHint: Boolean = false,
        /**
         * Cancel test was pressed with enough sung for a result: "Use what I sang / Discard /
         * Keep singing" is showing ([AnalyzeViewModel.resolveCancelPrompt]). Recording goes on
         * meanwhile, and the test still finishes by itself at its end.
         */
        val cancelPrompted: Boolean = false,
    ) : AnalyzeUiState

    /**
     * The take fits [suggested]'s half of the Fach table clearly better than [chosen]'s
     * ([com.yuriy.diapason.analyzer.VoiceGroupCheck]). Nothing is classified, logged as
     * completed or saved until the singer answers via [AnalyzeViewModel.resolveVoiceGroupCheck].
     */
    data class ConfirmVoiceGroup(
        val profile: VoiceProfile,
        val chosen: VoiceGroupChoice,
        val suggested: VoiceGroupChoice,
    ) : AnalyzeUiState

    /** Processing finished but resulted in insufficient data */
    data class InsufficientData(val reason: String) : AnalyzeUiState

    /** Full analysis result ready — navigate to ResultsScreen */
    data class ResultReady(
        val profile: VoiceProfile,
        val matches: List<FachMatch>,
        /**
         * The voice type Results names, held across this singer's recent recordings
         * ([VoiceTypeHold]), this take included. Null when earlier sessions couldn't be read;
         * Results then names this take's best family.
         */
        val voiceType: HeldVoiceType? = null,
    ) : AnalyzeUiState
}

// ─────────────────────────────────────────────────────────────────────────────

class AnalyzeViewModel(application: Application) : AndroidViewModel(application) {

    private fun getString(resId: Int): String = getApplication<Application>().localizedString(resId)

    private val repository: SessionRepository = (application as MainApp).sessionRepository
    private val reviewHelper = ReviewHelper(application)
    private val reminderScheduler = ReminderScheduler(application)

    private val _reviewTrigger = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val reviewTrigger: SharedFlow<Unit> = _reviewTrigger.asSharedFlow()

    private val _uiState = MutableStateFlow<AnalyzeUiState>(AnalyzeUiState.Idle)
    val uiState: StateFlow<AnalyzeUiState> = _uiState.asStateFlow()
    private val analyzer = VoiceAnalyzer(viewModelScope)

    /**
     * Holds the last result so ResultsScreen can retrieve it after navigation.
     * Backed by a StateFlow so AnalyzeScreen can reactively show/hide the
     * "View Last Result" button without re-running an analysis.
     */
    private val _lastResult = MutableStateFlow<AnalyzeUiState.ResultReady?>(null)
    val lastResultFlow: StateFlow<AnalyzeUiState.ResultReady?> = _lastResult.asStateFlow()

    /** Convenience accessor for ResultsScreen (non-reactive, always up-to-date). */
    val lastResult: AnalyzeUiState.ResultReady? get() = _lastResult.value

    private val voiceGroupPreferences = VoiceGroupPreferences(application)

    /** What the running (or last) recording is: free singing or the guided range test. */
    private var currentFlow = AppAnalytics.Flow.Single

    /** Advances the range test's steps; null outside a range test. */
    private var rangeTestJob: Job? = null

    /** Checks once, [RecordingGate.NO_PITCH_HINT_SECONDS] in, whether anything was heard ([onNoPitchHintTick]). */
    private var noPitchHintJob: Job? = null

    /** The running range test's timetable; kept until the next recording so its result can report it. */
    private var rangeTestRun: RangeTestRun? = null

    /** The take was finished because the screen stopped ([onScreenStopped]), not by the singer. */
    private var finishedOffScreen = false

    /** The Male · Female · Not sure switch; null until the first-run prompt is answered. */
    private val _voiceChoice = MutableStateFlow(voiceGroupPreferences.choice)
    val voiceChoice: StateFlow<VoiceGroupChoice?> = _voiceChoice.asStateFlow()

    /** Unanswered can't reach a recording (Start asks first); treat it as "Not sure" if it does. */
    private val effectiveChoice: VoiceGroupChoice get() = _voiceChoice.value ?: VoiceGroupChoice.UNSURE

    /** Saved sessions of any voice choice, refreshed after every save ([refreshSavedSessions]). */
    private val _savedSessionCount = MutableStateFlow(0)
    val savedSessionCount: StateFlow<Int> = _savedSessionCount.asStateFlow()

    /** Every saved session, as last read by [refreshSavedSessions]; null until the first read. */
    @Volatile
    private var savedSessions: List<SessionRecord>? = null

    /**
     * Takes finished but not yet confirmed saved. Kept apart from [savedSessions] so a read
     * that lands between a take and its save can't drop it: a finished take computes its held
     * voice type at once, against both.
     */
    private val unsavedTakes = CopyOnWriteArrayList<SessionRecord>()

    init {
        // Loaded up front so the first take of a launch is held against earlier sessions.
        viewModelScope.launch(Dispatchers.IO) { refreshSavedSessions() }

        analyzer.onPitchDetected = { hz, noteName ->
            var gateJustReached = false
            _uiState.update { current ->
                if (current is AnalyzeUiState.Recording) {
                    val sampleCount = current.sampleCount + 1
                    gateJustReached = current.earlyStopPrompted && RecordingGate.isEnough(sampleCount)
                    current.copy(
                        currentNote = noteName,
                        currentHz = hz,
                        sampleCount = sampleCount,
                        noPitchHint = false,
                        earlyStopPrompted = current.earlyStopPrompted && !gateJustReached,
                        statusMessage = if (gateJustReached) getString(R.string.analyze_status_enough)
                        else current.statusMessage,
                    )
                } else current
            }
            // They pressed Stop and kept singing as asked: finish now instead of making them
            // press it again. Posted to the main thread — this callback runs on the audio thread.
            if (gateJustReached) viewModelScope.launch { finishRecording() }
        }

        analyzer.onRecordingError = {
            rangeTestJob?.cancel()
            noPitchHintJob?.cancel()
            // The session already ended inside the analyzer; leave "Recording" with a
            // message instead of a Stop button that has nothing left to stop.
            AppAnalytics.analysisMicError(currentFlow, AppAnalytics.MicErrorPhase.Recording)
            _uiState.update { current ->
                if (current is AnalyzeUiState.Recording) {
                    AnalyzeUiState.InsufficientData(getString(R.string.analyze_error_mic_lost))
                } else current
            }
        }

        analyzer.onStatusUpdate = { message ->
            _uiState.update { current ->
                if (current is AnalyzeUiState.Recording) current.copy(statusMessage = message)
                else current
            }
        }
    }

    /** A free recording: sing anything, press Stop. */
    fun startRecording() {
        beginRecording(AppAnalytics.Flow.Single)
    }

    /**
     * The guided range test: four timed exercises ([RangeTest]), advanced by a ticker and
     * finished automatically at the end. There is no Stop: [nextRangeTestStep] moves on and
     * [cancelRangeTest] throws the take away (asking first once it could be used), so nobody
     * ends a test by accident.
     */
    fun startRangeTest() {
        if (!beginRecording(AppAnalytics.Flow.RangeTest)) return
        rangeTestRun = RangeTestRun()
        onRangeTestTick(0f)
        rangeTestJob = viewModelScope.launch {
            while (analyzer.isRunning) {
                delay(RangeTest.TICK_MS)
                onRangeTestTick(analyzer.elapsedSeconds)
            }
        }
    }

    /** Moves the range test to the step at [elapsedSeconds], or finishes it once all are done. */
    internal fun onRangeTestTick(elapsedSeconds: Float) {
        val run = rangeTestRun ?: return
        if (run.isOver(elapsedSeconds)) {
            finishRecording()
            return
        }
        _uiState.update { current ->
            if (current is AnalyzeUiState.Recording) {
                current.copy(
                    rangeTestStep = run.stepAt(elapsedSeconds),
                    stepSecondsLeft = run.secondsLeftInStep(elapsedSeconds),
                    canAdvance = run.canAdvance(elapsedSeconds, current.sampleCount),
                )
            } else current
        }
    }

    /** Next step, or Finish on the last one. Ignored while [AnalyzeUiState.Recording.canAdvance] is false. */
    fun nextRangeTestStep(elapsedSeconds: Float = analyzer.elapsedSeconds) {
        val run = rangeTestRun ?: return
        val recording = uiState.value as? AnalyzeUiState.Recording ?: return
        if (!run.canAdvance(elapsedSeconds, recording.sampleCount)) return
        AppAnalytics.rangeTestNextStep(currentFlow, run.stepAt(elapsedSeconds), run.secondsIntoStep(elapsedSeconds))
        run.advance(elapsedSeconds)
        onRangeTestTick(elapsedSeconds)
    }

    /**
     * Cancel test. Below [RecordingGate.MIN_SAMPLES] there is nothing to keep, so the take is
     * thrown away at once. With enough sung it asks first ([AnalyzeUiState.Recording.cancelPrompted]):
     * on 2.7.3, 35 % of cancelled tests already had enough for a result — most of those in the
     * slides — and nearly all were followed by another attempt, so Cancel mostly meant "start
     * over", not "this take is worthless".
     */
    fun cancelRangeTest() {
        if (rangeTestRun == null) return
        val recording = uiState.value as? AnalyzeUiState.Recording
        if (analyzer.isRunning && recording != null && RecordingGate.isEnough(recording.sampleCount)) {
            _uiState.value = recording.copy(cancelPrompted = true)
            return
        }
        discardRangeTest()
    }

    /** The singer's answer to the cancel prompt; ignored when it isn't showing. */
    fun resolveCancelPrompt(choice: AppAnalytics.CancelChoice, elapsedSeconds: Float = analyzer.elapsedSeconds) {
        val run = rangeTestRun ?: return
        val recording = uiState.value as? AnalyzeUiState.Recording ?: return
        if (!recording.cancelPrompted || !analyzer.isRunning) return
        AppAnalytics.rangeTestCancelChoice(currentFlow, run.stepAt(elapsedSeconds), recording.sampleCount, choice)
        when (choice) {
            AppAnalytics.CancelChoice.Use -> {
                run.endEarly(elapsedSeconds)
                finishRecording()
            }
            AppAnalytics.CancelChoice.Discard -> discardRangeTest()
            AppAnalytics.CancelChoice.KeepSinging -> _uiState.value = recording.copy(cancelPrompted = false)
        }
    }

    /** Ends the range test without a result; nothing is saved. */
    private fun discardRangeTest() {
        if (abandonIfRecording(cancelled = true)) _uiState.value = AnalyzeUiState.Idle
    }

    /** Starts a session of [flow]; false (already reported) when it didn't start. */
    private fun beginRecording(flow: AppAnalytics.Flow): Boolean {
        // VoiceAnalyzer.start() already no-ops internally if already running, but
        // without this mirror guard a redundant call (e.g. a double-tap before the
        // UI visually responds) still resets _uiState to a fresh Recording(sampleCount
        // = 0) while the real, still-running analyzer keeps accumulating from the
        // original session — desyncing the visible counter from the real buffer.
        if (analyzer.isRunning) return false
        AppLogger.i("$TAG beginRecording($flow)")
        currentFlow = flow
        rangeTestRun = null
        finishedOffScreen = false
        _uiState.value = AnalyzeUiState.Recording(
            statusMessage = getString(R.string.analyze_status_listening)
        )
        val started = analyzer.start(
            VoiceAnalyzerStrings(
                listeningMessage = getString(R.string.analyze_status_listening_short),
                micInitError = getString(R.string.analyze_status_mic_error),
                tooFewSamples = getString(R.string.analyze_status_too_few_samples)
            )
        )
        AppAnalytics.setAudioSourceMic()
        if (!started) {
            // Not "Recording": there's nothing to stop. The error state offers Try Again.
            AppAnalytics.analysisMicError(currentFlow, AppAnalytics.MicErrorPhase.Start)
            _uiState.value = AnalyzeUiState.InsufficientData(getString(R.string.analyze_status_mic_error))
            return false
        }
        AppAnalytics.analysisStarted(currentFlow)
        // One check, not a polling loop: once a pitch is heard the hint can't appear any more.
        noPitchHintJob?.cancel()
        noPitchHintJob = viewModelScope.launch {
            delay((RecordingGate.NO_PITCH_HINT_SECONDS * 1000).toLong())
            if (analyzer.isRunning) {
                onNoPitchHintTick(analyzer.elapsedSeconds.coerceAtLeast(RecordingGate.NO_PITCH_HINT_SECONDS))
            }
        }
        return true
    }

    /** Shows the "can't hear you yet" hint once nothing has been detected for a while; logged once. */
    internal fun onNoPitchHintTick(elapsedSeconds: Float) {
        var shown: AnalyzeUiState.Recording? = null
        _uiState.update { current ->
            if (current is AnalyzeUiState.Recording && !current.noPitchHint &&
                RecordingGate.showNoPitchHint(current.sampleCount, elapsedSeconds)
            ) {
                current.copy(noPitchHint = true).also { shown = it }
            } else current
        }
        shown?.let { AppAnalytics.noPitchHintShown(currentFlow, elapsedSeconds, it.rangeTestStep) }
    }

    fun stopRecording() {
        AppLogger.i("$TAG stopRecording()")
        if (!analyzer.isRunning) return

        val recording = uiState.value as? AnalyzeUiState.Recording
        val priorSampleCount = recording?.sampleCount ?: 0
        val elapsedSeconds = analyzer.elapsedSeconds

        // First Stop below the gate: keep recording and say how much longer, instead of
        // throwing the take away. The next Stop finishes regardless.
        if (recording != null && !recording.earlyStopPrompted && !RecordingGate.isEnough(priorSampleCount)) {
            AppAnalytics.analysisStopTooEarly(currentFlow, priorSampleCount, elapsedSeconds)
            _uiState.value = recording.copy(
                earlyStopPrompted = true,
                statusMessage = getApplication<Application>().keepSingingMessage(priorSampleCount, elapsedSeconds),
            )
            return
        }
        finishRecording()
    }

    /** Ends the session — Stop past the gate, Stop anyway, the range test's end, or leaving it with enough samples. */
    private fun finishRecording() {
        if (!analyzer.isRunning) return
        rangeTestJob?.cancel()
        noPitchHintJob?.cancel()
        val recording = uiState.value as? AnalyzeUiState.Recording
        val priorSampleCount = recording?.sampleCount ?: 0
        val elapsedSeconds = analyzer.elapsedSeconds
        _uiState.value = AnalyzeUiState.Recording(
            statusMessage = getString(R.string.analyze_status_analyzing),
            sampleCount = priorSampleCount
        )

        val profile = analyzer.stop(
            tooFewSamplesMessage = getString(R.string.analyze_status_too_few_samples),
            buildProfile = rangeTestRun?.let { it::profileOf },
        )

        if (profile == null) {
            AppAnalytics.analysisInsufficient(currentFlow, priorSampleCount, elapsedSeconds, recording?.rangeTestStep)
            _uiState.value = AnalyzeUiState.InsufficientData(
                getApplication<Application>().insufficientMessage(priorSampleCount)
            )
            return
        }

        onProfileReady(profile)
    }

    /**
     * A take with enough samples: asks first when it fits the other voice group clearly
     * better than the chosen one — unless the singer already said "Keep" for this choice.
     * Internal so tests can drive it with a constructed profile instead of real audio.
     */
    internal fun onProfileReady(profile: VoiceProfile) {
        val choice = effectiveChoice
        val suggested = if (voiceGroupPreferences.mismatchKeptFor == choice) null
        else VoiceGroupCheck.betterFittingChoice(profile, choice)
        if (suggested != null) {
            _uiState.value = AnalyzeUiState.ConfirmVoiceGroup(profile, chosen = choice, suggested = suggested)
            return
        }
        completeAnalysis(profile, choice)
    }

    /** The singer's answer to the [AnalyzeUiState.ConfirmVoiceGroup] prompt. */
    fun resolveVoiceGroupCheck(action: AppAnalytics.MismatchAction) {
        val check = uiState.value as? AnalyzeUiState.ConfirmVoiceGroup ?: return
        AppAnalytics.voiceGroupMismatch(check.chosen.group, check.suggested.group, action)
        when (action) {
            AppAnalytics.MismatchAction.Switch -> {
                // Also the default for the next take: whoever just sang is likely to go again.
                setVoiceChoice(check.suggested, AppAnalytics.VoiceGroupSource.MismatchCheck)
                completeAnalysis(check.profile, check.suggested)
            }
            AppAnalytics.MismatchAction.Keep -> {
                voiceGroupPreferences.mismatchKeptFor = check.chosen
                completeAnalysis(check.profile, check.chosen)
            }
            AppAnalytics.MismatchAction.Dismiss -> completeAnalysis(check.profile, check.chosen)
            AppAnalytics.MismatchAction.Discard -> _uiState.value = AnalyzeUiState.Idle
        }
    }

    private fun completeAnalysis(profile: VoiceProfile, voiceChoice: VoiceGroupChoice) {
        val voiceGroup = voiceChoice.group
        val matches = FachClassifier.classify(profile, voiceGroup)
        val topMatch = matches.firstOrNull()
        val topFachKey = topMatch?.let { fachKeyOf(it.fach) }
        // Built now, saved below: the held voice type must include this take, and the save
        // runs later on IO.
        val record = SessionRecord(
            id = UUID.randomUUID().toString(),
            timestampMs = System.currentTimeMillis(),
            durationSeconds = profile.durationSeconds,
            detectedMinHz = profile.detectedMinHz,
            detectedMaxHz = profile.detectedMaxHz,
            comfortableLowHz = profile.comfortableLowHz,
            comfortableHighHz = profile.comfortableHighHz,
            passaggioHz = profile.estimatedPassaggioHz,
            sampleCount = profile.sampleCount,
            // topFachKey is the resource entry name ("fach_name_lyric_soprano") rather than
            // the translated string so the DB value is locale-independent. HistoryScreen
            // resolves it back to the display language at read time.
            topFachKey = topFachKey,
            topFachScore = topMatch?.score,
            topFachMaxScore = topMatch?.maxScore,
            isPartial = false,
            voiceGroupChoice = voiceChoice,
            recordingKind = if (currentFlow == AppAnalytics.Flow.RangeTest) RecordingKind.RANGE_TEST else RecordingKind.FREE,
        )
        val voiceType = heldVoiceTypeWith(record)
        // Counted at once, so a take finished before this save lands is still held against it.
        unsavedTakes += record

        AppAnalytics.analysisCompleted(
            flow = currentFlow,
            profile = profile,
            matches = matches,
            topFachKey = topFachKey,
            voiceGroup = voiceGroup,
            readingKey = VoiceTypeReader.read(matches)?.familyRes?.mapNotNull { familyKeyOf(it) }?.joinToString("|"),
            stepsCutShort = rangeTestRun?.stepsCutShort,
            leftScreen = finishedOffScreen,
            voiceTypeKey = voiceType?.let { familyKeyOf(it.familyRes) },
            voiceTypeChanged = voiceType?.previousFamilyRes != null,
        )

        val result = AnalyzeUiState.ResultReady(profile = profile, matches = matches, voiceType = voiceType)
        _lastResult.value = result // persist across back-navigation
        _uiState.value = result

        // If the user previously opted into the re-test reminder, push it out so it always
        // sits ~30 days from their most recent session rather than from the original opt-in.
        reminderScheduler.bumpIfOptedIn()

        // Not counted off-screen: the review sheet needs the singer in front of the app, and
        // counting it would spend the 3rd-analysis prompt on a take nobody saw finish.
        if (!finishedOffScreen && reviewHelper.recordAnalysisAndCheckShouldPrompt()) {
            _reviewTrigger.tryEmit(Unit)
        }

        // ── Persist session to local database ─────────────────────────────
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { repository.save(record) }
                .onSuccess { AppLogger.i("$TAG Session saved: ${record.topFachKey} (${record.id})") }
                .onFailure { AppLogger.e("$TAG Failed to save session", it) }
            refreshSavedSessions()
            // After the read that includes it — or for good when it couldn't be saved, so the
            // voice type stays what History can show.
            unsavedTakes -= record
        }
    }

    /**
     * Sets the Male · Female · Not sure switch for the *next* recording; it stays as the
     * default afterwards. The last result is deliberately left as it was recorded: the
     * switch is per recording, so flipping it usually means a different singer is about
     * to sing (a teacher's next student), and re-ranking the previous take would put that
     * student's result in the wrong half of the table — and contradict their History row.
     * The next take's voice type is held over sessions recorded with the new choice.
     */
    fun setVoiceChoice(choice: VoiceGroupChoice, source: AppAnalytics.VoiceGroupSource) {
        // A "Keep" answer belongs to the singer it was given for; a different choice
        // usually means a different singer.
        if (choice != _voiceChoice.value) voiceGroupPreferences.mismatchKeptFor = null
        voiceGroupPreferences.choice = choice
        _voiceChoice.value = choice
        AppAnalytics.voiceGroupSelected(choice.group, source)
    }

    /**
     * The voice type to name after [take]: held over the sessions recorded with its voice
     * choice and of its kind ([recordedWith], [comparableWithLatest]), [take] included. Null
     * when earlier sessions haven't been read — better to name this take's family than to
     * restart the hold from it.
     */
    private fun heldVoiceTypeWith(take: SessionRecord): HeldVoiceType? {
        val saved = savedSessions ?: return null
        val choice = take.voiceGroupChoice ?: return null
        return VoiceTypeHold.hold(
            takes = (saved + unsavedTakes + take).distinctBy { it.id }
                .recordedWith(choice).comparableWithLatest().map { it.toTimedProfile() },
            nowMs = take.timestampMs,
            group = choice.group,
        )
    }

    private suspend fun refreshSavedSessions() {
        runCatching { repository.getAll() }
            .onSuccess {
                savedSessions = it
                _savedSessionCount.value = it.size
            }
            .onFailure { AppLogger.e("$TAG Failed to read saved sessions", it) }
    }

    fun resetToIdle() {
        _uiState.value = AnalyzeUiState.Idle
        // NOTE: _lastResult is intentionally NOT cleared here so the user can
        // still tap "View Last Result" before they start a fresh recording.
    }

    /**
     * The Analyze screen stopped being visible — navigated away from, or the app went to
     * the background — while a recording may still be running. Ends it rather than leaving
     * the mic open off-screen (Android silences background capture anyway, so the session
     * couldn't have continued usefully).
     *
     * A range test that already has [RecordingGate.MIN_SAMPLES] is finished with what was sung
     * (the result waits on return; [RangeTestRun.endEarly] marks the steps missed): on 2.7.2,
     * 210 tests were thrown away this way with enough samples, most of them in the slides.
     * Everything else — a free recording, too few samples, or [leftTo] = Exit (the
     * ViewModel is about to be cleared, so nothing could be shown or reliably saved) — is
     * abandoned and returns to Idle, as before, reporting [leftTo] as `left_to`.
     *
     * This, not [onCleared], is the real abandon path: this ViewModel is activity-scoped,
     * so onCleared only runs when the activity finishes, and a swipe-away kills the
     * process without calling it at all — which is why `analysis_abandoned` never fired
     * in production before this existed.
     */
    fun onScreenStopped(leftTo: AppAnalytics.LeftTo = AppAnalytics.LeftTo.Background) {
        val run = rangeTestRun
        val recording = uiState.value as? AnalyzeUiState.Recording
        if (leftTo != AppAnalytics.LeftTo.Exit && run != null && analyzer.isRunning && recording != null &&
            RecordingGate.isEnough(recording.sampleCount)
        ) {
            run.endEarly(analyzer.elapsedSeconds)
            finishedOffScreen = true
            finishRecording()
            return
        }
        if (abandonIfRecording(leftTo = leftTo)) _uiState.value = AnalyzeUiState.Idle
    }

    override fun onCleared() {
        // Deliberately discards the profile here even if enough samples had already
        // accumulated to classify — the user never chose to stop and save this
        // session, so nothing is persisted on their behalf. Confirmed with the author,
        // 2026-09-01, rather than left as an open question. Kept as a fallback for the
        // rare case the screen-stopped path didn't run first.
        abandonIfRecording(leftTo = AppAnalytics.LeftTo.Exit)
    }

    /** Logs `analysis_abandoned` and stops the analyzer; returns false if nothing was running. */
    private fun abandonIfRecording(cancelled: Boolean = false, leftTo: AppAnalytics.LeftTo? = null): Boolean {
        if (!analyzer.isRunning) return false
        rangeTestJob?.cancel()
        noPitchHintJob?.cancel()
        val recording = uiState.value as? AnalyzeUiState.Recording
        AppAnalytics.analysisAbandoned(
            currentFlow, recording?.sampleCount ?: 0, analyzer.elapsedSeconds, recording?.rangeTestStep, cancelled, leftTo
        )
        // stop()'s return value is intentionally unused; this is purely to release AudioRecord.
        analyzer.stop(getString(R.string.analyze_status_too_few_samples))
        return true
    }

    private fun fachKeyOf(fach: FachDefinition): String? = runCatching {
        getApplication<Application>().resources.getResourceEntryName(fach.nameRes)
    }.getOrNull()

    /** "soprano" for fach_category_soprano. */
    private fun familyKeyOf(categoryRes: Int): String? = runCatching {
        getApplication<Application>().resources.getResourceEntryName(categoryRes).removePrefix("fach_category_")
    }.getOrNull()
}
