package com.yuriy.diapason.analytics

import android.app.Activity
import android.content.Context
import android.os.Bundle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.google.firebase.analytics.FirebaseAnalytics
import com.yuriy.diapason.analytics.AppAnalytics.analytics
import com.yuriy.diapason.analyzer.FachClassifier
import com.yuriy.diapason.analyzer.FachMatch
import com.yuriy.diapason.analyzer.RangeTest
import com.yuriy.diapason.analyzer.VoiceGroup
import com.yuriy.diapason.analyzer.VoiceProfile
import com.yuriy.diapason.logging.AppLogger

private const val TAG = "AppAnalytics"

/**
 * Type-safe Firebase Analytics wrapper.
 *
 * Events are designed around the funnel we actually need to measure:
 *   first_open → screen_view(analyze) → analysis_started → analysis_completed
 *     → result_viewed → result_shared | result_dismissed
 *
 * Reserved Firebase event names (first_open, session_start, app_remove, etc.) are
 * recorded automatically by the SDK and not duplicated here.
 */
object AppAnalytics {

    enum class Flow(val value: String) {
        Single("single"),
        /** The guided range test on the Analyze screen ([com.yuriy.diapason.analyzer.RangeTest]). */
        RangeTest("range_test"),
        Baseline("baseline"),
        Retest("retest"),
    }

    private var analytics: FirebaseAnalytics? = null

    fun init(context: Context) {
        analytics = FirebaseAnalytics.getInstance(context)
    }

    /**
     * Firebase defaults collection to off via manifest meta-data
     * (`firebase_analytics_collection_enabled=false`) so nothing is recorded before the
     * user agrees to the privacy policy. Called with `true` once consent is granted (and
     * again on every launch of a returning consenting user, since [init] must always run
     * first for [analytics] to be non-null); never called with `false` — declining just
     * leaves collection at its manifest default.
     */
    fun setCollectionEnabled(enabled: Boolean) {
        analytics?.setAnalyticsCollectionEnabled(enabled)
    }

    // ── User properties ──────────────────────────────────────────────────────

    fun setLanguage(language: String) {
        analytics?.setUserProperty(USER_PROP_LANGUAGE, language)
    }

    /**
     * The microphone audio source recording for this install. Always "mic" since 2.7.1: the
     * 2.7.0 A/B against VOICE_RECOGNITION ended with VOICE_RECOGNITION leaving 22.0% of takes
     * too short against 14.4% on MIC. Still set on every recording so installs that were in
     * the VOICE_RECOGNITION arm stop reporting it.
     */
    fun setAudioSourceMic() {
        analytics?.setUserProperty(USER_PROP_AUDIO_SOURCE, AUDIO_SOURCE_MIC)
    }

    // ── Screen tracking (Compose nav routes) ─────────────────────────────────

    fun trackScreen(route: String) {
        log("screen_view $route")
        analytics?.logEvent(
            FirebaseAnalytics.Event.SCREEN_VIEW,
            params {
                str(FirebaseAnalytics.Param.SCREEN_NAME, route)
                str(FirebaseAnalytics.Param.SCREEN_CLASS, route)
            },
        )
    }

    // ── Analyze funnel ───────────────────────────────────────────────────────

    fun analysisStarted(flow: Flow) {
        logEvent(EVENT_ANALYSIS_STARTED) { str(PARAM_FLOW, flow.value) }
    }

    /**
     * Besides the headline result, logs the profile's range as MIDI note numbers and
     * the gap between the top two scores, so result stability can be analysed later
     * ("one voice, borderline" vs "a different voice") without guessing from Fach keys.
     */
    fun analysisCompleted(
        flow: Flow,
        profile: VoiceProfile,
        matches: List<FachMatch>,
        topFachKey: String?,
        voiceGroup: VoiceGroup?,
        /** The Results screen's voice-type reading: "soprano", or "soprano|mezzo_soprano" for "between". */
        readingKey: String? = null,
        /** Range-test steps ended early with Next step, or left unsung when the screen stopped; null outside the range test. */
        stepsCutShort: Int? = null,
        /** The take was finished because the singer left the screen with enough samples. */
        leftScreen: Boolean = false,
    ) {
        val top = matches.getOrNull(0)
        val runnerUp = matches.getOrNull(1)
        logEvent(EVENT_ANALYSIS_COMPLETED) {
            str(PARAM_FLOW, flow.value)
            long(PARAM_DURATION_SECONDS, profile.durationSeconds.toLong())
            long(PARAM_SAMPLE_COUNT, profile.sampleCount.toLong())
            str(PARAM_TOP_FACH_KEY, topFachKey ?: VALUE_UNKNOWN)
            str(PARAM_VOICE_GROUP, voiceGroupValue(voiceGroup))
            readingKey?.let { str(PARAM_READING, it) }
            stepsCutShort?.let { long(PARAM_STEPS_CUT_SHORT, it.toLong()) }
            if (leftScreen) long(PARAM_LEFT_SCREEN, 1L)
            long(PARAM_SCORE, (top?.score ?: 0).toLong())
            long(PARAM_MAX_SCORE, (top?.maxScore ?: 0).toLong())
            if (top != null && runnerUp != null) {
                long(PARAM_RUNNER_UP_GAP, (top.score - runnerUp.score).toLong())
            }
            midi(PARAM_DETECTED_MIN_MIDI, profile.detectedMinHz)
            midi(PARAM_DETECTED_MAX_MIDI, profile.detectedMaxHz)
            midi(PARAM_COMFORTABLE_LOW_MIDI, profile.comfortableLowHz)
            midi(PARAM_COMFORTABLE_HIGH_MIDI, profile.comfortableHighHz)
            midi(PARAM_PASSAGGIO_MIDI, profile.estimatedPassaggioHz)
        }
    }

    fun analysisInsufficient(flow: Flow, sampleCount: Int, durationSeconds: Float, step: RangeTest.Step? = null) {
        logEvent(EVENT_ANALYSIS_INSUFFICIENT) {
            str(PARAM_FLOW, flow.value)
            long(PARAM_SAMPLE_COUNT, sampleCount.toLong())
            long(PARAM_DURATION_SECONDS, durationSeconds.toLong())
            step?.let { str(PARAM_STEP, stepValue(it)) }
        }
    }

    /**
     * Stop was pressed below the sample gate, so recording continued with a "keep singing"
     * prompt instead of failing. Compare with the outcome that follows to see how many
     * would-be failures the prompt recovered.
     */
    fun analysisStopTooEarly(flow: Flow, sampleCount: Int, durationSeconds: Float) {
        logEvent(EVENT_ANALYSIS_STOP_TOO_EARLY) {
            str(PARAM_FLOW, flow.value)
            long(PARAM_SAMPLE_COUNT, sampleCount.toLong())
            long(PARAM_DURATION_SECONDS, durationSeconds.toLong())
        }
    }

    enum class MicErrorPhase(val value: String) {
        /** The recorder couldn't be opened or started; nothing was recorded. */
        Start("start"),
        /** The mic stopped delivering audio mid-recording (persistent read errors). */
        Recording("recording"),
    }

    /** The microphone failed; the attempt ends without an outcome event. */
    fun analysisMicError(flow: Flow, phase: MicErrorPhase) {
        logEvent(EVENT_ANALYSIS_MIC_ERROR) {
            str(PARAM_FLOW, flow.value)
            str(PARAM_PHASE, phase.value)
        }
    }

    /** [cancelled]: the singer chose to end the test, rather than leaving the screen. */
    /** Where the singer went when a recording was abandoned by its screen stopping (`left_to`). */
    enum class LeftTo(val value: String) {
        /** The app went to the background or the screen locked; the singer may come back. */
        Background("background"),
        /** Another screen of the app took over (e.g. system back out of the warm-up flow). */
        InApp("in_app"),
        /** The activity was finishing: the app was closed. */
        Exit("exit");

        companion object {
            /**
             * Read when a screen receives ON_STOP: the activity's own state is already CREATED
             * if the whole app is stopping, and still STARTED if only the screen is.
             */
            fun of(activityFinishing: Boolean, activityStillStarted: Boolean): LeftTo = when {
                activityFinishing -> Exit
                activityStillStarted -> InApp
                else -> Background
            }

            fun of(activity: Activity?): LeftTo = of(
                activityFinishing = activity?.isFinishing == true,
                activityStillStarted = (activity as? LifecycleOwner)
                    ?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) == true,
            )
        }
    }

    fun analysisAbandoned(
        flow: Flow,
        sampleCount: Int,
        durationSeconds: Float,
        step: RangeTest.Step? = null,
        cancelled: Boolean = false,
        /** Set when the screen stopped; null for Cancel test / Exit. */
        leftTo: LeftTo? = null,
    ) {
        logEvent(EVENT_ANALYSIS_ABANDONED) {
            str(PARAM_FLOW, flow.value)
            long(PARAM_SAMPLE_COUNT, sampleCount.toLong())
            long(PARAM_DURATION_SECONDS, durationSeconds.toLong())
            step?.let { str(PARAM_STEP, stepValue(it)) }
            long(PARAM_CANCELLED, if (cancelled) 1L else 0L)
            leftTo?.let { str(PARAM_LEFT_TO, it.value) }
        }
    }

    /** Next step (or Finish, on the last step) ended [step] early. */
    /** A recording heard nothing for [RecordingGate.NO_PITCH_HINT_SECONDS] and showed "can't hear you yet". */
    fun noPitchHintShown(flow: Flow, durationSeconds: Float, step: RangeTest.Step? = null) {
        logEvent(EVENT_SILENCE_PROMPT_SHOWN) {
            str(PARAM_FLOW, flow.value)
            long(PARAM_DURATION_SECONDS, durationSeconds.toLong())
            step?.let { str(PARAM_STEP, stepValue(it)) }
        }
    }

    fun rangeTestNextStep(flow: Flow, step: RangeTest.Step, secondsIntoStep: Int) {
        logEvent(EVENT_RANGE_TEST_NEXT_STEP) {
            str(PARAM_FLOW, flow.value)
            str(PARAM_STEP, stepValue(step))
            long(PARAM_SECONDS_INTO_STEP, secondsIntoStep.toLong())
        }
    }

    /** The singer's answer when Cancel test was pressed with enough sung for a result. */
    enum class CancelChoice(val value: String) {
        /** Finished the take with what was sung; `analysis_completed` follows. */
        Use("use"),
        /** Threw the take away; `analysis_abandoned` with `cancelled` = 1 follows. */
        Discard("discard"),
        /** Closed the prompt and went on with the test. */
        KeepSinging("keep_singing"),
    }

    /**
     * Cancel test was pressed past the sample gate, so the singer was asked whether to use
     * the take (`range_test_cancel_choice`). Below the gate Cancel discards without asking.
     */
    fun rangeTestCancelChoice(flow: Flow, step: RangeTest.Step, sampleCount: Int, choice: CancelChoice) {
        logEvent(EVENT_RANGE_TEST_CANCEL_CHOICE) {
            str(PARAM_FLOW, flow.value)
            str(PARAM_STEP, stepValue(step))
            long(PARAM_SAMPLE_COUNT, sampleCount.toLong())
            str(PARAM_ACTION, choice.value)
        }
    }

    private fun stepValue(step: RangeTest.Step): String = when (step) {
        RangeTest.Step.ComfortableNote -> "note"
        RangeTest.Step.Song -> "song"
        RangeTest.Step.SlideUp -> "slide_up"
        RangeTest.Step.SlideDown -> "slide_down"
    }

    // ── Voice group ──────────────────────────────────────────────────────────

    enum class VoiceGroupSource(val value: String) {
        /** Answered in the prompt shown before the first recording. */
        FirstRun("first_run"),
        /** Changed later from the Analyze screen. */
        Change("change"),
        /** Switched from the "check the voice setting" prompt after a mismatched take. */
        MismatchCheck("mismatch_check"),
    }

    /** The singer's answer when a take fit the other voice group ([voiceGroupMismatch]). */
    enum class MismatchAction(val value: String) {
        /** Re-ranked within the suggested group (and the switch set to it). */
        Switch("switch"),
        /** Kept the chosen group; not asked again for it until the switch changes. */
        Keep("keep"),
        /** Closed the prompt without answering; ranked within the chosen group, asked again next time. */
        Dismiss("dismiss"),
        /** Threw the take away; nothing saved or classified. */
        Discard("discard"),
    }

    /**
     * A take fit [suggestedGroup] clearly better than the [chosenGroup] it was recorded with,
     * and the singer answered the prompt with [action].
     */
    fun voiceGroupMismatch(chosenGroup: VoiceGroup?, suggestedGroup: VoiceGroup?, action: MismatchAction) {
        logEvent(EVENT_VOICE_GROUP_MISMATCH) {
            str(PARAM_VOICE_GROUP, voiceGroupValue(chosenGroup))
            str(PARAM_SUGGESTED_GROUP, voiceGroupValue(suggestedGroup))
            str(PARAM_ACTION, action.value)
        }
    }

    fun voiceGroupSelected(voiceGroup: VoiceGroup?, source: VoiceGroupSource) {
        logEvent(EVENT_VOICE_GROUP_SELECTED) {
            str(PARAM_VOICE_GROUP, voiceGroupValue(voiceGroup))
            str(PARAM_SOURCE, source.value)
        }
    }

    /** "male" / "female", or "unsure" for the full-table "Not sure" answer. */
    private fun voiceGroupValue(voiceGroup: VoiceGroup?): String =
        voiceGroup?.name?.lowercase() ?: VALUE_UNSURE

    // ── Result screen ────────────────────────────────────────────────────────

    fun resultViewed(topFachKey: String?) {
        logEvent(EVENT_RESULT_VIEWED) { str(PARAM_TOP_FACH_KEY, topFachKey ?: VALUE_UNKNOWN) }
    }

    fun resultDismissed(topFachKey: String?, dwellSeconds: Long) {
        logEvent(EVENT_RESULT_DISMISSED) {
            str(PARAM_TOP_FACH_KEY, topFachKey ?: VALUE_UNKNOWN)
            long(PARAM_DWELL_SECONDS, dwellSeconds)
        }
    }

    enum class NextStep(val value: String) {
        VoiceType("voice_type"),
        History("history"),
        WarmUp("warmup"),
    }

    /** A "What's next" link on the results screen was tapped. */
    fun resultNextStep(target: NextStep, topFachKey: String?) {
        logEvent(EVENT_RESULT_NEXT_STEP) {
            str(PARAM_TARGET, target.value)
            str(PARAM_TOP_FACH_KEY, topFachKey ?: VALUE_UNKNOWN)
        }
    }

    fun resultShared(topFachKey: String?) {
        logEvent(EVENT_RESULT_SHARED) { str(PARAM_TOP_FACH_KEY, topFachKey ?: VALUE_UNKNOWN) }
    }

    // ── Warm-up comparison ───────────────────────────────────────────────────

    fun warmupStarted(durationSeconds: Int) {
        logEvent(EVENT_WARMUP_STARTED) { long(PARAM_DURATION_SECONDS, durationSeconds.toLong()) }
    }

    fun warmupSkipped(remainingSeconds: Int) {
        logEvent(EVENT_WARMUP_SKIPPED) { long(PARAM_REMAINING_SECONDS, remainingSeconds.toLong()) }
    }

    fun warmupCompleted() {
        logEvent(EVENT_WARMUP_COMPLETED) {}
    }

    fun comparisonCompleted(
        beforeFachKey: String?,
        afterFachKey: String?,
        comfortableRangeWidened: Boolean,
        detectedRangeWidened: Boolean,
    ) {
        logEvent(EVENT_COMPARISON_COMPLETED) {
            str(PARAM_BEFORE_FACH, beforeFachKey ?: VALUE_UNKNOWN)
            str(PARAM_AFTER_FACH, afterFachKey ?: VALUE_UNKNOWN)
            long(PARAM_COMFORTABLE_WIDENED, if (comfortableRangeWidened) 1L else 0L)
            long(PARAM_DETECTED_WIDENED, if (detectedRangeWidened) 1L else 0L)
        }
    }

    // ── History ──────────────────────────────────────────────────────────────

    fun historyOpened(itemCount: Int) {
        logEvent(EVENT_HISTORY_OPENED) { long(PARAM_ITEM_COUNT, itemCount.toLong()) }
    }

    /** History drew "Your range over time" from [sessionCount] sessions, range tests only or free recordings. */
    fun historyChartViewed(sessionCount: Int, rangeTestsOnly: Boolean) {
        logEvent(EVENT_HISTORY_CHART_VIEWED) {
            long(PARAM_SESSION_COUNT, sessionCount.toLong())
            long(PARAM_RANGE_TESTS_ONLY, if (rangeTestsOnly) 1L else 0L)
        }
    }

    // ── Combined voice profile ───────────────────────────────────────────────

    /**
     * Results showed the reading combined from [sessionCount] recent sessions, [consistentCount]
     * of which agree; [readingKey] as on `analysis_completed`.
     */
    fun combinedProfileViewed(sessionCount: Int, consistentCount: Int, readingKey: String?) {
        logEvent(EVENT_COMBINED_PROFILE_VIEWED) {
            long(PARAM_SESSION_COUNT, sessionCount.toLong())
            long(PARAM_CONSISTENT_COUNT, consistentCount.toLong())
            readingKey?.let { str(PARAM_READING, it) }
        }
    }

    // ── Microphone permission ────────────────────────────────────────────────

    /** The system microphone-permission dialog closed; [granted] is the answer. */
    fun micPermissionResult(granted: Boolean) {
        logEvent(EVENT_MIC_PERMISSION_RESULT) { long(PARAM_GRANTED, if (granted) 1L else 0L) }
    }

    // ── Privacy consent ──────────────────────────────────────────────────────

    /**
     * Fired right after collection is switched on, so this is the earliest event
     * collection can ever record — there is no matching "declined" event, since
     * declining means collection stays off and nothing about that choice is recorded.
     */
    fun privacyConsentAccepted() {
        logEvent(EVENT_PRIVACY_CONSENT_ACCEPTED) {}
    }

    // ── Re-test reminder funnel ──────────────────────────────────────────────

    fun reminderOptInShown() {
        logEvent(EVENT_REMINDER_OPT_IN_SHOWN) {}
    }

    fun reminderOptInAccepted() {
        logEvent(EVENT_REMINDER_OPT_IN_ACCEPTED) {}
    }

    fun reminderOptInDismissed() {
        logEvent(EVENT_REMINDER_OPT_IN_DISMISSED) {}
    }

    fun reminderCancelled() {
        logEvent(EVENT_REMINDER_CANCELLED) {}
    }

    fun reminderNotificationPosted() {
        logEvent(EVENT_REMINDER_NOTIFICATION_POSTED) {}
    }

    // ── Internal ─────────────────────────────────────────────────────────────

    private class ParamBuilder {
        val bundle = Bundle()
        fun str(key: String, value: String) { bundle.putString(key, value) }
        fun long(key: String, value: Long) { bundle.putLong(key, value) }
        /** Omitted (not logged as 0) when [hz] has no note number, so it can't skew averages. */
        fun midi(key: String, hz: Float) { FachClassifier.hzToMidi(hz)?.let { long(key, it.toLong()) } }
    }

    private fun params(build: ParamBuilder.() -> Unit): Bundle =
        ParamBuilder().apply(build).bundle

    private fun logEvent(name: String, build: ParamBuilder.() -> Unit) {
        val bundle = params(build)
        log("$name ${bundleSummary(bundle)}")
        analytics?.logEvent(name, bundle)
    }

    private fun bundleSummary(b: Bundle): String =
        if (b.isEmpty) "{}"
        else b.keySet().joinToString(prefix = "{", postfix = "}") { k ->
            @Suppress("DEPRECATION")
            "$k=${b.get(k)}"
        }

    private fun log(msg: String) = AppLogger.d("$TAG $msg")

    // ── Constants ────────────────────────────────────────────────────────────

    private const val EVENT_ANALYSIS_STARTED = "analysis_started"
    private const val EVENT_ANALYSIS_COMPLETED = "analysis_completed"
    private const val EVENT_ANALYSIS_INSUFFICIENT = "analysis_insufficient"
    private const val EVENT_ANALYSIS_ABANDONED = "analysis_abandoned"
    private const val EVENT_RANGE_TEST_NEXT_STEP = "range_test_next_step"
    private const val EVENT_RANGE_TEST_CANCEL_CHOICE = "range_test_cancel_choice"
    private const val EVENT_SILENCE_PROMPT_SHOWN = "silence_prompt_shown"
    private const val EVENT_ANALYSIS_STOP_TOO_EARLY = "analysis_stop_too_early"
    private const val EVENT_ANALYSIS_MIC_ERROR = "analysis_mic_error"
    private const val EVENT_RESULT_VIEWED = "result_viewed"
    private const val EVENT_RESULT_DISMISSED = "result_dismissed"
    private const val EVENT_RESULT_SHARED = "result_shared"
    private const val EVENT_RESULT_NEXT_STEP = "result_next_step"
    private const val EVENT_WARMUP_STARTED = "warmup_started"
    private const val EVENT_WARMUP_SKIPPED = "warmup_skipped"
    private const val EVENT_WARMUP_COMPLETED = "warmup_completed"
    private const val EVENT_COMPARISON_COMPLETED = "comparison_completed"
    private const val EVENT_HISTORY_OPENED = "history_opened"
    private const val EVENT_VOICE_GROUP_SELECTED = "voice_group_selected"
    private const val EVENT_VOICE_GROUP_MISMATCH = "voice_group_mismatch"
    private const val EVENT_HISTORY_CHART_VIEWED = "history_chart_viewed"
    private const val EVENT_COMBINED_PROFILE_VIEWED = "combined_profile_viewed"
    private const val EVENT_MIC_PERMISSION_RESULT = "mic_permission_result"
    private const val EVENT_PRIVACY_CONSENT_ACCEPTED = "privacy_consent_accepted"
    private const val EVENT_REMINDER_OPT_IN_SHOWN = "reminder_opt_in_shown"
    private const val EVENT_REMINDER_OPT_IN_ACCEPTED = "reminder_opt_in_accepted"
    private const val EVENT_REMINDER_OPT_IN_DISMISSED = "reminder_opt_in_dismissed"
    private const val EVENT_REMINDER_CANCELLED = "reminder_cancelled"
    private const val EVENT_REMINDER_NOTIFICATION_POSTED = "reminder_notification_posted"

    private const val PARAM_FLOW = "flow"
    private const val PARAM_DURATION_SECONDS = "duration_seconds"
    private const val PARAM_SAMPLE_COUNT = "sample_count"
    private const val PARAM_TOP_FACH_KEY = "top_fach_key"
    private const val PARAM_SCORE = "score"
    private const val PARAM_MAX_SCORE = "max_score"
    private const val PARAM_DWELL_SECONDS = "dwell_seconds"
    private const val PARAM_REMAINING_SECONDS = "remaining_seconds"
    private const val PARAM_BEFORE_FACH = "before_fach"
    private const val PARAM_AFTER_FACH = "after_fach"
    private const val PARAM_COMFORTABLE_WIDENED = "comfortable_widened"
    private const val PARAM_DETECTED_WIDENED = "detected_widened"
    private const val PARAM_ITEM_COUNT = "item_count"
    private const val PARAM_RUNNER_UP_GAP = "runner_up_gap"
    private const val PARAM_VOICE_GROUP = "voice_group"
    private const val PARAM_SOURCE = "source"
    private const val PARAM_SUGGESTED_GROUP = "suggested_group"
    private const val PARAM_READING = "reading"
    private const val PARAM_STEP = "step"
    private const val PARAM_STEPS_CUT_SHORT = "steps_cut_short"
    private const val PARAM_LEFT_SCREEN = "left_screen"
    private const val PARAM_LEFT_TO = "left_to"
    private const val PARAM_SECONDS_INTO_STEP = "seconds_into_step"
    private const val PARAM_CANCELLED = "cancelled"
    private const val PARAM_SESSION_COUNT = "session_count"
    private const val PARAM_RANGE_TESTS_ONLY = "range_tests_only"
    private const val PARAM_CONSISTENT_COUNT = "consistent_count"
    private const val PARAM_GRANTED = "granted"
    private const val PARAM_ACTION = "action"
    private const val PARAM_TARGET = "target"
    private const val PARAM_PHASE = "phase"
    private const val PARAM_DETECTED_MIN_MIDI = "detected_min_midi"
    private const val PARAM_DETECTED_MAX_MIDI = "detected_max_midi"
    private const val PARAM_COMFORTABLE_LOW_MIDI = "comfortable_low_midi"
    private const val PARAM_COMFORTABLE_HIGH_MIDI = "comfortable_high_midi"
    private const val PARAM_PASSAGGIO_MIDI = "passaggio_midi"

    private const val USER_PROP_LANGUAGE = "app_language"
    private const val USER_PROP_AUDIO_SOURCE = "audio_source"

    private const val AUDIO_SOURCE_MIC = "mic"
    private const val VALUE_UNKNOWN = "unknown"
    private const val VALUE_UNSURE = "unsure"
}
