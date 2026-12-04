# Testing Lessons Learned

This document records verified test and release incidents so future contributors can avoid repeating ineffective fixes. Keep entries evidence-based: distinguish confirmed causes from hypotheses, and update an incident only after a later CI run proves the outcome.

## 2026-12-04 — Reader Compose UI tests time out while playback is active

### Symptoms

- GitHub Actions workflow: Android CI, run [47326606142](https://github.com/youns03/-coute/actions/runs/47326606142).
- Tested commit: `420276ff7515d99b5d4b5c020e03e29571eed362`.
- Gradle reported **131 tests completed, 2 failed**.
- Both failures were in `ReaderTrackingUiTest`:
  - `cumulative orange highlights stay on already read words freeze on pause and clear on stop`
  - `smart auto scroll follows paragraph transitions during playing and halts on pause`
- Both failed with `androidx.test.espresso.AppNotIdleException` after 60 seconds. The stack ends in `RobolectricIdlingStrategy.runUntilIdle`; this is a synchronization timeout, not a failed assertion.
- The JUnit XML artifact was `ecoute-unit-test-reports` (artifact ID `15837636755`).

### What was tried, and what the evidence says

1. The tests were changed to set `mainClock.autoAdvance = false` and manually advance Compose time. CI still timed out.
2. The tests were changed to render `ReaderScreen(isImmersive = true)`, which hides the non-immersive `ReaderAudioBar` subtree. CI still reported the same two idle timeouts on the resulting commit.
3. Therefore, **do not claim that the waveform / mini audio bar was the only source of ongoing work**, and do not repeat the same clock or immersive-only change as a complete fix. Those changes did not resolve the observed CI failure.

### Engineering guidance for the next investigation

- Inspect the complete JUnit XML and HTML report from the exact failing run before editing. Record test names, exception class, timeout, and stack origin.
- Treat Compose's test clock and Espresso/Robolectric idling as separate synchronization mechanisms. Pausing or advancing `mainClock` does not automatically make every external idling resource idle.
- Trace every animation, coroutine, `LaunchedEffect`, scroll operation, frame callback, and state update reachable from the PLAYING ReaderScreen. Check for effects that restart because a key changes after layout, and for scroll animations that are repeatedly relaunched.
- Determine whether the timeout happens during `setContent`, a semantics query/assertion, `runOnIdle`, touch input, or test teardown. Add temporary diagnostic checkpoints or split the test to isolate the exact operation; remove diagnostics after the cause is established.
- Prefer deterministic seams: inject a controllable animation/scroll driver or disable only nonessential decorative motion in the test. Do not replace the real tracking and auto-follow behavior under test with a fake that bypasses it.
- Keep the functional assertions for cumulative highlights, pause freeze, stop clearing, paragraph following, pause halt, and manual-scroll return behavior. Never delete assertions, increase timeouts as a substitute for diagnosis, or mark a timeout as a product defect without evidence.
- After a proposed fix, run the two affected tests first, then the complete `:app:testDebugUnitTest` suite in CI. A green result on the exact new commit is required before merging.

### Release-gate lesson

A PR description, local static inspection, or successful workflow syntax check is not proof that Android tests pass. Read the latest workflow run attached to the current PR head SHA; older runs may refer to earlier commits. Do not merge, tag, or publish while the required CI checks are failing or pending. The v1.0.6 release preflight is separate from the actual tag-triggered publication and must not be described as a published APK.

## General regression-test rules

- Keep pure JVM logic in plain JUnit tests; do not attach a Compose rule when the code under test does not need Compose.
- For Compose UI tests, identify all continuously-running animations and background work in the composed subtree before relying on idle synchronization.
- Keep test setup representative of the behavior under test. Hiding an unrelated decorative component is acceptable; hiding the reader behavior being verified is not.
- Every CI failure should be recorded with the workflow URL, run ID, exact commit SHA, failing task/test, root cause (or explicitly unresolved status), attempted fix, and the CI evidence that confirms resolution.
