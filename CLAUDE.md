# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this project is

Diapason is an Android voice range classifier for singers. It listens via microphone, runs YIN pitch detection, and classifies the user's voice against 19 German Fach categories. Published on Google Play (`com.yuriy.diapason`).

## Build & development commands

```bash
# Run all unit tests (pure JVM, no device required)
./gradlew :app:testDebugUnitTest

# Run a specific test class — must use :app:testDebugUnitTest, not :app:test
./gradlew :app:testDebugUnitTest --tests "*.FachClassifierClassifyTest"
./gradlew :app:testDebugUnitTest --tests "*.YinPitchDetectorTest"
./gradlew :app:testDebugUnitTest --tests "*.FixtureRegressionTest"

# Install debug build on connected device
./gradlew installDebug

# Build release bundle
./gradlew :app:bundleRelease
```

## Architecture

Single-module Android app (`:app`), MVVM, Jetpack Compose + Navigation Compose.

**`analyzer/`** — core DSP, no Android context dependency:
- `YinPitchDetector` — implements YIN algorithm (44 100 Hz, threshold 0.15, min confidence 0.80). Step 3 uses a `while` loop with a mutable `var tau` so the inner local-minimum advance loop correctly slides tau before recording `tauEstimate`. A Kotlin `for` loop would create an immutable `val` and silently skip the advance.
- `FachClassifier` — pure functions: `hzToNoteName` (uses `roundToInt()`, not `toInt()`), `estimateDetectedExtremes` (neighbor-validated within 2 semitones, binary search O(log n)), `estimateComfortableRange` (P20–P80 of sorted pitch list), `estimatePassaggio` (15-sample sliding window in **semitone space**, scored by direction reversals (weighted 2^n) × median frame-to-frame move — not plain variance, which can't tell a wobble from one clean jump; falls back to a plain average below `PASSAGGIO_MIN_SAMPLES = 30`), `classify(profile, group)` (scores 14 pts across 5 dimensions: floor 0–3, ceiling 0–2, tessHigh 0–3, tessLow 0–3, passaggio 0–3 — floor gets the finer tiers because a ceiling is easier to fake; with a `VoiceGroup` it ranks only that half of the table, with `null` all 19)
- `VoiceAnalyzer(scope, audioSource)` — drives `AudioRecord` on `Dispatchers.IO` (falls back to `MIC` if the requested source fails, reported via `usedFallbackSource`). `start()` returns false if the mic can't be opened/started — callers must then leave their recording state; persistent `read()` errors end the session via `onRecordingError`. The reader coroutine owns the recorder's teardown (`stop()` only calls `AudioRecord.stop()` to unblock a read), so release never races a read; stays context-free by receiving `VoiceAnalyzerStrings` from the ViewModel. Uses `CopyOnWriteArrayList` for the pitch sample buffer (IO writes, main-thread read after `cancel()`). Takes a snapshot before classifier calls to avoid `ConcurrentModificationException` from `subList`. Accepts frames ≥ `MIN_PITCH_HZ = 60` Hz; `stop()` requires `MIN_ACCEPTED_SAMPLES = 40`. Callers guard with `if (analyzer.isRunning) return` before `start()` (double-tap fix). It also records each accepted sample's time (on a monotonic clock — a wall clock jumping froze or ended range tests); `stop(buildProfile = …)` hands samples + times to a custom builder (`RangeTestRun::profileOf`) instead of the whole-session estimates. The test-only `SessionReplay` in `AnalyzerTestFixtures.kt` mirrors these constants and the `stop()` default (whole-session) profile-building logic — change both together.
- `VoiceTypeReader` — what Results and History show instead of a single Fach: the family, or "between" the top two when no family leads by `FAMILY_MARGIN = 2`, plus the Fach types within `COMPATIBLE_POINTS = 1` of the best (max 3), as places to explore. Chosen from the replay (KNOWN_ISSUES #17): within a voice group two independent sets of takes named the same top Fach only ~24% of the time. `VoiceFamilyRanges` gives each family's span for `VoiceRangeChart` (the singer's range drawn against the families).
- `VoiceGroupCheck` — flags a take whose best Fach in the other voice group beats the chosen group's by `MARGIN = 3`+ points (14% of Male / 21.5% of Female 2.7.0 takes — KNOWN_ISSUES #16). `AnalyzeViewModel.onProfileReady` then shows `AnalyzeUiState.ConfirmVoiceGroup` (Switch / Keep / Discard) before anything is ranked, logged or saved; Keep is remembered per choice in `VoiceGroupPreferences.mismatchKeptFor` and cleared when the switch changes. Analyze screen only (free recording and range test), not the warm-up flow.
- `RangeTest` — the guided range test, the Analyze screen's primary start: four timed steps (comfortable note 8 s, a song 15 s, slide up 10 s, slide down 10 s), the same every session so results are comparable (free singing moved even 5-session medians 2–3 st — KNOWN_ISSUES #17). It has no Stop: `RangeTestRun` is one test's timetable, and Next step (Finish on the last step) jumps it ahead without ending the take, so `profileOf` still counts each sample in the step it was sung in. Next is unavailable for a step's first `MIN_SECONDS_IN_STEP` and Finish below the sample gate, so no tap can fail a take; Cancel test (the warm-up's Exit) discards it. Leaving the Analyze screen mid-test (backgrounded, screen locked) with `MIN_ACCEPTED_SAMPLES` already finishes it instead (`RangeTestRun.endEarly` counts the missed steps; `analysis_completed` gets `left_screen`), unless the activity is finishing; below the gate, or in a free recording, it is abandoned as before. `profileOf` measures each thing from its own step: extremes from all samples, comfortable range from note + song, passaggio from the slides only (a melody's leaps swamp the reversal score); each falls back to all samples when its steps gave too few. `AnalyzeViewModel.startRangeTest` ticks the steps and finishes by itself at `TOTAL_SECONDS`; "Free recording" keeps the old free session. Analytics `flow` = `range_test`.
- `RecordingGate` — progress toward `MIN_ACCEPTED_SAMPLES` and a seconds-left estimate from the session's own sample rate. A free recording holds the first Stop below the gate ("keep singing… / Stop anyway") instead of failing; reaching the gate during that hold finishes the take by itself (`onPitchDetected` → `finishRecording`, posted to the main thread); `RecordingGateProgress` is the progress UI. `showNoPitchHint`: an Analyze recording with not one sample after `NO_PITCH_HINT_SECONDS = 3` shows "We can't hear you yet" (one timer, not a polling loop — a loop never ends under `runTest`'s virtual time) and logs `silence_prompt_shown`; the first pitch clears it. The range test, including the warm-up's baseline and retest, has no Stop (see `RangeTest`).
- `FachData` — static definitions for all 19 Fach types (female and male passaggio values both aligned to the literature median). Each carries a `VoiceGroup` (`FEMALE` = soprano/mezzo/contralto, `MALE` = everything else, countertenor included): pitch can't separate the overlapping halves, so the user states it once.
- `VoiceProfileAggregator` — combines the last 5 sessions within 30 days recorded with the current voice choice (author's choice; no other window) into a per-dimension median profile, classified once, with "consistent in k of n". `SessionRecord.toTimedProfile()` (in `SessionMapper`) feeds it.
- Numeric UI readouts and `hzToNoteName` format with `Locale.ROOT` (default-locale formatting renders non-Latin digits under e.g. Persian).

**`data/`** — Room database (`diapason.db`, version 3; v2 added `sessions.voice_group`, v3 `sessions.recording_kind` (`RecordingKind` FREE / RANGE_TEST, null = pre-v3 = free); migrations `MIGRATION_1_2`, `MIGRATION_2_3` in `DiapasonDatabase.kt`):
- `SessionEntity` / `SessionDao` / `DiapasonDatabase` (singleton via `getInstance`)
- `SessionRepository` interface + `SessionRepositoryImpl`
- Room schema JSON is exported to `app/schemas/` — commit these files alongside any migration. `app/schemas` is also added to the **debug** assets so `MigrationTestHelper` (`DatabaseMigrationTest`, Robolectric) can open old versions — Robolectric reads merged debug assets, not test assets
- `List<SessionRecord>.recordedWith(choice)` — sessions eligible for the combined profile: same voice choice only; pre-v2 rows (null choice) never
- `List<SessionRecord>.comparableWithLatest()` — then only the same `RecordingKind` as the most recent session: range tests combine and chart only with range tests (free singing measures whatever was sung). Used by the combined profile and History's chart (captioned "Range tests only")

**`ui/screens/`** — one Composable per screen:
- Bottom-nav screens: `analyze`, `guide`, `voice_types`, `history`, `about`. History opens with "Your range over time" (`RangeProgressChart`, data from the pure `buildRangeProgress`: semitone axis snapped to Cs, newest 20 sessions, current voice choice only)
- Full-screen (no bottom bar): `results` (reading card → `VoiceRangeChart` → range numbers; no Fach verdict, scores or "confidence"), `warm_up_comparison`

**`comparison/`** — warm-up comparison flow (`WarmUpComparisonViewModel`, `ComparisonResult`, `WarmUpPlan`). The warm-up is a 2-minute guided sequence of five timed steps (`WarmUpPlan.STEP_SECONDS`; `WARM_UP_DURATION_SECONDS` must equal its total — tested); the running step is highlighted. Baseline and retest are both the guided range test (`RangeTest`, ticked by `onRangeTestTick`, finishing by itself), so before and after are the same exercises. Deliberately no personal passaggio hint: the baseline's passaggio is one 20-second estimate from the slides, too weak to name a note (KNOWN_ISSUES #8). The result screen deliberately shows no before/after Fach — a warm-up changes comfort and access, not voice type.

**Audio source** — every recording uses `MIC`. The 2.7.0 A/B against `VOICE_RECOGNITION` (suspected OEM noise suppression on `MIC`) ended the other way: 22.0% of `VOICE_RECOGNITION` takes were too short vs 14.4% on `MIC`, so the experiment was removed in 2.7.1; `audio_source` is still set to `mic` on every recording.

**`settings/VoiceGroupPreferences`** — the last `VoiceGroupChoice` (`MALE` / `FEMALE` / `UNSURE`; null = never answered → first-run explanation dialog on Start). It only pre-selects the **per-recording** Male · Female · Not sure switch above Start (`VoiceGroupSwitch`), which is visible on every recording so teachers and shared phones switch it per singer; each session saves the choice it was recorded with. Changing it affects only the next recording — the previous result keeps the choice it was recorded with. Singer profiles are the planned next step (`KNOWN_ISSUES.md`, "Planned · Singer profiles").

**`analytics/AppAnalytics`** — type-safe Firebase Analytics wrapper, called directly as a singleton from ViewModels and Composables (no DI; matches the existing `AppLogger` pattern). Builds bundles via a small `params { str(...); long(...) }` DSL to avoid the deprecated `bundleOf`. Custom events instrument the analyze funnel (`analysis_started/completed/insufficient/abandoned`), result screen (`result_viewed/dismissed/shared` with dwell-seconds), warm-up flow (`warmup_started/skipped/completed`, `comparison_completed`), history, privacy consent (`privacy_consent_accepted`), and re-test reminder funnel (`reminder_opt_in_shown/accepted/dismissed`, `reminder_cancelled`, `reminder_notification_posted`). Standard `screen_view` is fired manually from `DiapasonAppMainView` because Firebase auto-tracks only Activities, not Compose nav routes. User property `app_language` is set from `Locale.getDefault()` inside `MainApp.setCollectionEnabled(true)`. `analysis_abandoned` fires from each recording screen's `ON_STOP` (`onScreenStopped()`), not just `onCleared` — the activity-scoped `AnalyzeViewModel` almost never reaches `onCleared`. Its `left_to` (`AppAnalytics.LeftTo.of(activity)`, read at that `ON_STOP`) tells `background` from `in_app` from `exit`. The full event catalogue (params + fire sites) is in `ANALYTICS.md` — keep it in sync when adding or renaming events.

**`consent/`** — first-launch privacy consent gate (Huawei AppGallery Review Guidelines rule 7.5 / PIPL: no personal-info-collecting SDK may run before the user has agreed):
- `PrivacyConsentPreferences` — `SharedPreferences` wrapper (`granted`), same shape as `ReminderPreferences`.
- `PrivacyConsentGate` — a Composable rendered first in `DiapasonAppMainView`; shows a non-dismissible `AlertDialog` (no back-press/outside-tap dismiss) until `granted` is true, then renders nothing. Agree persists `granted`, calls `MainApp.setCollectionEnabled(true)`, and fires `AppAnalytics.privacyConsentAccepted()`; Disagree finishes the Activity. There is no "declined" event — collection stays off, so declining is never itself collected.
- Both `firebase_analytics_collection_enabled` and `firebase_crashlytics_collection_enabled` are set to `false` in `AndroidManifest.xml`, because Firebase auto-initializes both SDKs via a `ContentProvider` that runs before `MainApp.onCreate`. `MainApp.onCreate` re-enables collection on every launch for a user whose `PrivacyConsentPreferences.granted` is already true, so that preference — not Firebase's own persisted flag — stays the single source of truth.

**`reminder/`** — opt-in weekly re-test notification (the single Week-2 retention lever):
- `ReminderPreferences` — `SharedPreferences` wrapper (`opted_in`, `scheduled_at_ms`).
- `ReminderWorker` — `CoroutineWorker` posting a single notification via `NotificationCompat`; `Channel.ensureRegistered()` is called from `MainApp.onCreate` and is idempotent. Checks `POST_NOTIFICATIONS` at fire time and silently drops if revoked. **ProGuard:** explicitly kept in `proguard-rules.pro` — WorkManager persists the worker FQN as a string in its DB, and R8 obfuscation is only deterministic within a single build, so without an explicit keep an obfuscated rename across app updates would silently drop already-scheduled reminders.
- `ReminderScheduler` — wraps `WorkManager.enqueueUniqueWork` with `ExistingWorkPolicy.REPLACE`. `REMINDER_DELAY_DAYS = 7L`. `bumpIfOptedIn()` is called from `AnalyzeViewModel.stopRecording` and `WarmUpComparisonViewModel.stopRetest` after every successful analysis, so the reminder is always anchored to the user's most recent session — never stale.
- UI lives on `ResultsScreen` (`ReTestReminderCard`); permission requested via Accompanist on Android 13+, granted implicitly on older versions. Offered once per install, from the second saved session (`ReminderOffer`, `ReminderPreferences.offerShown`); always shown to opted-in users so they can cancel.

**`MainApp`** — `onCreate` initialises `AppLogger.setDebug`, `FirebaseApp.initializeApp`, `AppAnalytics.init`, and `ReminderWorker.Channel.ensureRegistered` (idempotent — safe on every launch). `MainApp.setCollectionEnabled(true)` also sets the `app_language` user property — it must run after collection is on, or Firebase drops it. Holds `sessionRepository` as an application-scoped lazy singleton. Tests inject a fake repository via ViewModel constructor parameters.

**Navigation** (`DiapasonAppMainView`): `ResultsScreen`'s "What's next" links leave Results like the bottom bar does (after `resetToIdle()`); "Learn about…" passes the Fach to Voice Types via the destination entry's `savedStateHandle` (`VOICE_TYPES_FOCUS_KEY`), so the route stays plain `voice_types`. `AnalyzeViewModel` is activity-scoped so `ResultsScreen` can read `lastResult` from the same instance. The bottom bar is hidden for `Results` and `WarmUpComparison` routes, and on Analyze while recording (`showBottomBar`): a tab tap there discarded the take. A `LaunchedEffect(currentRoute)` fires `AppAnalytics.trackScreen` on every nav change.

**`LocaleAwareContext`** — `localizedString` / `localizedQuantityString` resolve ViewModel-side text against the in-app language override (the Application context doesn't reliably see it); `RecordingGateMessages.kt` builds the gate prompts with them.

**`logging/AppLogger`** — thin wrapper; debug logging is enabled only on `FLAG_DEBUGGABLE` builds.

## ProGuard / R8

`proguard-rules.pro` keeps Crashlytics line numbers (`-keepattributes SourceFile,LineNumberTable`) and **one** application-level rule: a `-keep` for `com.yuriy.diapason.reminder.ReminderWorker` plus its `(Context, WorkerParameters)` constructor. Reason: WorkManager persists the worker's FQN as a string at enqueue time and resolves it via `Class.forName` at fire time, which can happen across app updates. R8 is only deterministic within a single build, so without this keep a rename in v(N+1) would `ClassNotFoundException` and silently drop reminders scheduled by v(N). Firebase Analytics needs no rules — event names are string literals, not reflected APIs. WorkManager itself ships consumer rules that keep `<init>(Context, WorkerParameters)` across all `ListenableWorker` subclasses but does **not** keep class names — that's why our explicit `-keep` is required.

## Localisation

Strings live in `res/values-xx/strings.xml` for `en`, `fr`, `it`, `es`, `pt`, `zh`, `fa`, `ar`. When adding a new string, add it to all eight files — `LocalizationParityTest` fails on a missing/extra key, a placeholder mismatch, or a `localeFilters` entry it doesn't cover. Plurals need every CLDR quantity for the locale (`many` for fr/it/es/pt; `zero`/`one`/`two`/`few`/`many`/`other` for ar). Roles and singer names in `strings_non_translatable.xml` are deliberately untranslated; language names there are in their own script. Active locales are declared in `build.gradle.kts` via `localeFilters`.

## Testing

All tests run on the JVM (no emulator). Most are plain JUnit; ViewModel, `VoiceAnalyzer`, and Room DAO tests use `@RunWith(RobolectricTestRunner::class)` (Robolectric's `AudioRecord` shadow lets `VoiceAnalyzer.start()` genuinely run). `android.util.Log` is stubbed via `testOptions { unitTests { isReturnDefaultValues = true } }` in `build.gradle.kts`. Robolectric boots `TestMainApp` (`app/src/test/resources/robolectric.properties`), a `MainApp` whose `initFirebase()` is a no-op — Firebase Analytics' measurement thread throws a `VerifyError` on the JVM (seen with BOM 35.x) that kills the test process; `AppAnalytics` no-ops while uninitialized.

**Two fixture styles** (both run in the same suite):
- **Kotlin DSL** (`AnalyzerTestFixtures.kt` / `buildSession { … }`) — precise edge-case engineering with controlled Hz values and a fluent builder (`sustainedNote`, `stepUp`, `noisyGlide`, `silenceGap`, `isolatedSpike`, `fadingConfidence`)
- **JSON fixtures** (`app/src/test/resources/fixtures/*.json`) — real-session regression; each frame is `{"hz": …, "confidence": …}` captured from Logcat

To add a JSON fixture: export `VoiceAnalyzer`-tagged Logcat lines, strip everything except `hz` and `confidence`, write the fixture JSON, then register the filename stem in `FixtureRegressionTest.fixtureNames()`. Full workflow is in `app/src/test/CAPTURING.md`.

**Passaggio fixtures** require a specific session structure: stable block below the break → rapid oscillation straddling the break → stable block above. Scale or arpeggio fixtures must set `passaggioNote: null` — an ascending run has no oscillation, so no reliable passaggio can be estimated from it (see `CAPTURING.md`).

`CombinedProfileReplayTest` is an offline analysis, not a regression test: skipped unless `REPLAY_CSV` points at a CSV export of the BigQuery query in its KDoc (run with `--rerun`; the env var is not a task input). `REPLAY_FLOWS=range_test,baseline,retest` or `=single` replays one kind of recording, as the app compares them. It replays real sessions through `VoiceProfileAggregator`/`FachClassifier` and writes a stability report next to the CSV.

Test classes are named after what they cover (`*ClassifyTest`, `*StressTest`, `*ViewModelTest`, …). `RangeTestRunStressTest` fuzzes the range test's timetable and per-step profile (seeded; a failure names its seed). `AnalyzeRecordingStressTest` feeds synthesized audio through Robolectric's `AudioRecord` (`ShadowAudioRecord.setSourceProvider`) so the real reader thread, YIN, gate, profile and Room save run, without replacing Dispatchers.Main; its chaos test plays random taps and system events against a live mic and checks the screen is never left on Recording without a running analyzer. It takes ~2 min: Robolectric's 22 050-byte minimum buffer makes each frame a full second. `AdversarialBreakageTest` holds constructed counterexamples that each `KNOWN_ISSUES.md` fix was built against. When fixing a bug, the established practice is to confirm the new test fails against the pre-fix code (e.g. `git stash` the fix) before trusting it.

## Known limitations

Every numbered issue in `KNOWN_ISSUES.md` (#1–17) is fixed, mitigated, or documented as inherent; read an issue's entry before touching the code it names, since several record rejected alternative fixes and why. The "Inherent architectural limitations" section lists deliberate trade-offs (timbre can't be measured, adjacent-Fach acoustic overlaps, 60 Hz detection floor vs. Contrabass Oktavist, single-frame extremes not counted, vibrato indistinguishable from a register break) — don't "fix" these without reading the rationale.
