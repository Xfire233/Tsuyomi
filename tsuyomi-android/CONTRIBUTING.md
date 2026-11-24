<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Contributing to Tsuyomi for Android

Start with the [monorepo contribution guide](../CONTRIBUTING.md). Android Studio is optional; command-line builds use the checked-in Gradle Wrapper. OMP, MCP servers, assistant roles and private maintainer devices are not required.

## Build from source

### Prerequisites

- JDK 17, Git and an Android SDK installed for your operating system.
- SDK Platform 37.0 (`platforms;android-37.0`) and platform-tools. The native runtime also uses NDK `28.2.13676358` and CMake `3.22.1`; install them through the SDK manager and accept the Android SDK licenses.
- Node.js 20+ and npm for the pinned local-publication parser bundle and protocol conformance; Python 3.11+ for repository verification and the optional local CI runner.

Build versions are owned by [`build-logic`](build-logic/src/main/kotlin/org/tsuyomi/buildlogic), the [version catalog](gradle/libs.versions.toml) and the [native module](source/quickjs-runtime/build.gradle.kts). Android 10/API 29 is the runtime minimum, not the compile SDK.

Set `JAVA_HOME` to your JDK and `ANDROID_HOME` to your SDK, or configure the SDK in an ignored `local.properties` through Android Studio. `ANDROID_SDK_ROOT` is also accepted by the local runner. Use your own paths; do not commit SDK configuration. No globally installed Gradle or extension sibling checkout is needed.

From `tsuyomi-android`, choose the command for your shell:

**Windows PowerShell**

```powershell
$env:ANDROID_HOME = '<your-android-sdk>'
./gradlew.bat --console=plain --dependency-verification strict :app:assembleDebug
```

**Linux/macOS shell**

```sh
export ANDROID_HOME='<your-android-sdk>'
./gradlew --console=plain --dependency-verification strict :app:assembleDebug
```

Use `gradlew.bat` on Windows and `./gradlew` on Unix-like systems in the remaining Gradle examples. The Windows `Run-Gradle-Low.bat` and `Run-Gradle-High.bat` helpers are optional resource presets, not required entry points.

### Build variants

| Variant | Purpose | Application identity |
|---|---|---|
| `debug` | Isolated deterministic fixture development and regression tests | `org.tsuyomi.android.fixture` |
| `online` | Debug-signed development with real source services | `org.tsuyomi.android` |
| `release` | Release assembly, followed by external signing | `org.tsuyomi.android` |

The debug APK is produced at `app/build/outputs/apk/debug/app-debug.apk`. Use `:app:assembleOnline` for real-service development on your own isolated test device. `online` shares the release application ID but **not** its signing identity: do not uninstall a user's release installation or clear its data to install a debug-signed build. Release preparation and publication are maintainer operations governed by [`RELEASE_PROCEDURE.md`](docs/process/RELEASE_PROCEDURE.md).

Debuggable builds emit bounded, host-only source-read stage diagnostics under the Logcat tag `TsuyomiReadTrace`; for a real website use the `online` variant, not the fixture `debug` variant. Collect only that tag with `adb -s <your-device> logcat -v threadtime TsuyomiReadTrace:D '*:S'`, then perform one explicit read. Correlate operation/request IDs and the first failed phase; later cancellation or cleanup is not necessarily the cause. Release builds do not enable this sink. The [source diagnostics contract](docs/architecture/SOURCES.md#network-cache-and-diagnostics) owns allowed fields and privacy limits. Keep captures local and ignored; these logs do not establish authentication or complete publication without the corresponding actual result.

## Contribution rules

- Preserve the dependency direction in [`MODULES.md`](docs/architecture/MODULES.md) and the platform-neutral extension contract.
- Account/cloud/telemetry changes need an explicit architecture decision; CAPTCHA and anti-bot bypass remain prohibited. Never commit credentials, content dumps or signing material.
- Dependency changes update the version catalog, lock state, verification metadata and third-party notices together. Do not disable strict dependency verification to get a build through.
- Follow [`OPTION_APPLICABILITY.md`](docs/design/OPTION_APPLICABILITY.md): a stored field or enum does not prove that a control is implemented.
- Bind formal gate results to immutable source/artifact inputs. Keep generated logs, device captures and reports ignored; public PRs must still summarize reproducible commands, results and limitations.
- A manifest, parser, Host API or signed-policy change must verify the affected deterministic public HXP inputs before instrumentation. Signed-fixture regression stays in CI; it is not a second manual acceptance round.

## Verification

Select changed and directly coupled local tasks using [G5 execution scope/context](docs/process/QUALITY_GATES.md#assistant-local-execution-authorization); that owner also distinguishes diagnostic proof from admission and governs continuous versus explicit one-shot authorization. The [CI planner](../tools/android_ci_plan.py) selects tasks for independently authorized local admission and protected hosted checks, not routine scope expansion. For example, the app's basic build, JVM tests and lint can be invoked together **when those tasks are affected**:

```text
./gradlew --console=plain --dependency-verification strict :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

For affected source SDK/forum work, use the current `:source:extension-manager:testDebugUnitTest` selectors `SourceHomeTraversalTest` and `SourceProjectionJsonCodecTest`, `:reader:engine:test` selector `ForumReaderControllerTest`, and `:app:testDebugUnitTest` selector `ForumCacheCodecTest`. Home restoration is a direct selected request, not an option-proof/bootstrap lane. The production consumer selectors and frozen-provider prerequisites remain in the [extension-manager guide](source/extension-manager/README.md); select only the directly affected tests under G5, not all listed tasks by default.

For UI work, follow [`UI_CONSTITUTION.md`](docs/design/UI_CONSTITUTION.md) and [`UI_ATLAS.md`](docs/design/UI_ATLAS.md); the [review policy](../.agents/skills/tsuyomi-android-review/review-policy.json) selects active/deferred profiles. The repository [review procedure](../.agents/skills/tsuyomi-android-review/SKILL.md) can be read directly without installing an assistant. Equivalent IDE/SDK tools may supply the required evidence; record tool versions and device facts. Human qualitative approval remains separate from tests.

Use a disposable emulator for instrumentation that clears fixture data. Keep it separate from a persistent real-service review candidate or personal installation. Record the actual device identity, API, image, display settings and WebView version; another developer need not possess the maintainer's named AVD or private test account. Required protected GitHub checks remain independent final admission.

`SourceRemoteLibraryMutationInstrumentedTest` gates the caller's continuation at the policy query for source-option changes inside physical write acceptance and for the same-source legacy-to-modern REMOVE regression. The query callback waits only until the caller yields its dispatcher; Room can then finish the read while the continuation stays parked through the option commit or real replacement install.

The verified-page provenance test in `ForumReaderProviderInstrumentedTest` installs deterministic request interception before attaching the real controlled WebView. The session owns the initial bound navigation; interception serves the two fixture documents and rejects all other requests without a network fallback. The production client receives the actual page lifecycle callbacks. Each capture stays within the existing five-second deadline and requires the renderer's expected URL, completed document and fixture marker, plus the WebView's matching URL and full progress. A callback or provisional URL alone does not establish readiness. Run only in the isolated fixture app on a disposable test device because the controlled session clears the WebView cookie jar.

For old-provider cookie recovery, select `org.tsuyomi.android.SourceRemoteLibraryPullInstrumentedTest#ordinaryLoginRetainsLegacySessionWhenCookieMetadataProviderIsUnsupported` on the existing isolated fixture lane and an actual unsupported provider. Supply the unchanged signed ESJ HXP via `sourceHistoryArchive`, its SHA-256 via `sourceHistoryArchiveSha256`, and its raw Ed25519 publisher public key via `sourceHistoryPublisherPublicKeyBase64`, as described in the [extension-manager guide](source/extension-manager/README.md). The test observes the real old-provider ordinary save and complete-record preservation and serves the exact signed favorites preview GET through deterministic WebView interception. It uses no live account or native network. It does not prove how the website's live login renders on a particular provider.

## Linux Android CI commands

From the repository root on Ubuntu 24.04, use Python 3.12 (`python3`), Temurin JDK `17.0.19+10` on `PATH`/`JAVA_HOME`, and a writable Linux SDK at `ANDROID_HOME`. Install SDK command-line tools at `cmdline-tools/latest` and accept SDK licenses before running the commands. When needed, the shared script installs SDK Platform 37.0 (`platforms;android-37.0`), Build-Tools `36.0.0`, NDK `28.2.13676358`, CMake `3.22.1`, and platform-tools. For the device lane it also installs the emulator and the x86_64 API 29 image named in [`android_api29_profile.json`](../tools/android_api29_profile.json). These SDK packages do not include a Linux virtualization setup: the emulator requires read/write access to `/dev/kvm` and working KVM acceleration, with no CPU emulation fallback. In WSL2, keep both the checkout and SDK on the Linux filesystem.

```sh
base=$(git merge-base origin/main HEAD)  # Use the actual target branch.
bash tools/ci-android.sh plan "$base" HEAD
bash tools/ci-android.sh build "$base" HEAD
bash tools/ci-android.sh device "$base" HEAD
```

These are the commands used by the two required hosted jobs. `build` runs the selected assemble, JVM test, lint and golden validation tasks; `device` precompiles the selected instrumentation APKs and runs the existing serialized suite on one disposable emulator. A clean checkout uses the planner diff (`head` must match the checkout); a dirty checkout or missing/invalid base selects the full matrix. A plan with no applicable tasks does not start Gradle or an emulator. Local use requires the applicable [G5 authorization](docs/process/QUALITY_GATES.md#assistant-local-execution-authorization) and does not replace protected GitHub evidence. Do not set `GITHUB_ACTIONS` locally.

The optional `managed_device_pilot` manual workflow input still selects the non-required Pixel 6 lane (`bash tools/ci-android.sh pilot`); it is not part of `device`. For unsigned packaging only, `bash tools/ci-android.sh release` assembles `tsuyomi-android/app/build/outputs/apk/release/app-release-unsigned.apk` and prints its SHA-256. That digest identifies the local output, not official release provenance. The command does not sign, publish, or verify a published asset. Follow the [release procedure](docs/process/RELEASE_PROCEDURE.md) for actual releases.

## Local API 29 runner

The local runner is an optional fast reproduction/preflight tool for contributors with a compatible emulator host. `--mode high` selects a resource mode; `--build` selects planner-backed preflight, while focused selectors below provide diagnosis. Execution permission, required original process/order, changed-candidate local-first admission and failure recovery belong to [G5](docs/process/QUALITY_GATES.md#assistant-local-execution-authorization), not runner flags. `--mode low` is rejected, including for `--prepare-only`; `--mode ci` is reserved for GitHub Actions. Optional assistant resource presets are described in [`TOOLING.md`](../TOOLING.md#execution-resource-modes).

Install SDK command-line tools, emulator, platform-tools and the exact image from [`android_api29_profile.json`](../tools/android_api29_profile.json). The profile currently uses an x86_64 API 29 image; do not assume native support on ARM hosts. Linux requires usable KVM; Windows requires supported emulator acceleration. Hosted Linux CI owns the protected baseline, not a claim of identical Windows/macOS execution. If your host cannot run this image, document the limit and rely on hosted checks for that lane; do not substitute another image and call it equivalent.

From `tsuyomi-android`, with your SDK configured:

**Windows PowerShell**

```powershell
$base = git -C .. merge-base origin/main HEAD
python ../tools/android_api29.py --repo-root .. --base $base --head HEAD --mode high --build
```

**Linux shell**

```sh
base="$(git -C .. merge-base origin/main HEAD)"
python3 ../tools/android_api29.py --repo-root .. --base "$base" --head HEAD --mode high --build
```

If the target branch uses another remote, use that branch instead of `origin/main`. If no valid base is available, omit `--base`; the planner falls back conservatively to a full plan. Local runs require `--head HEAD` and include the recorded worktree overlay.

For a focused diagnosis of a changed path, replace `--build` with `--task :app:connectedDebugAndroidTest --test-class org.tsuyomi.android.UpdatesProductionJourneyInstrumentedTest` **only if that named test is affected**. Such a run is diagnostic evidence, not a full gate or a substitute for required original same-process/order execution. `--prepare-only` also creates an AVD and is not an implicit permission to do so. Apply [G5 bounded failure escalation](docs/process/QUALITY_GATES.md#bounded-failure-escalation) for diagnosis, continuous in-scope corrections and genuine expansion decisions; do not infer broader permission from a failure or a focused pass.

Before display configuration or app/test dispatch, the runner waits for a usable shell, completed boot and actual user 0 `RUNNING_UNLOCKED`, then explicitly prepares the pinned image's debuggable `userdebug` runtime. Preparation requests `adb root` once and waits at most 20 seconds, including that request, for a real UID 0 shell; a successful root command alone does not establish transport readiness. Only the exact exit-1 root reply `adb: unable to connect for root: closed\n` may also enter that same UID probe: its acknowledgement is unknown, not proof of root, and no second root request is issued. UID 2000 or the known closed/offline/missing-device query outcomes remain pending only within the existing deadline; other failures or failure to observe UID 0 are terminal. After actual UID 0, preparation must re-prove the owned AVD identity and unchanged image-provided heap properties before continuing; those properties are never overridden.

The pinned image's `/init.zygote64_32.rc` does not make primary `onrestart` cycle the secondary; secondary `onrestart` instead restarts the primary. Preparation therefore uses explicit `stop`/`start`, not a `restart` hook: stop secondary then primary once, verify both init services stopped and the old primary, secondary and `system_server` processes gone, then require both `display` and `activity` framework publications to report `not found` before starting either service. Old process exit alone does not prove that their Binder publications have retired. Early system-context creation explicitly supports an absent display service, whereas a discoverable dead display Binder can fail before new services start. Only these two publication-retirement conditions are polled; unexpected command/output errors are terminal, and incomplete retirement prevents any new start. First/last publication observations, the last found observation when present, and retirement timings remain in the existing preparation receipt. Then start primary and secondary once. Readiness requires new init-owned Zygotes, a new primary-owned `system_server`, unlocked user 0 and a functional user-specific framework-package query. Stop, publication retirement, start and readiness share the same 60-second bound within the existing profile boot deadline. A runtime crash/replacement is a failure, not permission to retry initialization.

Published `activity` service presence is not callable readiness. During this same bounded startup wait, the exact user-state query's Binder `DEAD_OBJECT` response (`Broken pipe (32)`, exit 224) remains pending only after an immediate check proves the new primary, secondary and `system_server` process identities unchanged. The failed response and post-query process snapshot are preserved in the existing preparation receipt. A changed/missing runtime or any other query failure is terminal; even with unchanged processes, readiness still requires a successful `RUNNING_UNLOCKED` query and functional package query before the deadline. This does not classify a broken Binder as harmless or start another runtime cycle.

Denied root, wrong AVD identity, unexpected commands/states or changed heap properties fail the run; there is no heap override, fallback image or restart campaign. This preparation runs once per owned boot, including `--prepare-only`, not once per test/module. It terminates framework/app processes and must not be applied to a personal or persistent review device.

`environment.json` includes the runtime-preparation phase, capability, exact root output/return code, closed-root-transport observation separately from the observed shell UID, old/new runtime parentage, stop/start requests, publication-retirement observations, unchanged properties, user/package readiness and timings; partial preparation evidence and command output survive failure in the same receipt and `adb.log`. This is initialization evidence, not a measurement of an application's inherited heap or proof of 32-bit application behavior. Diagnosis of those properties requires native application/process evidence on the actual prepared image; published services or readable heap properties alone are insufficient.

The runner stops its emulator and removes its disposable AVD in `finally`, including failed runs; a task-scoped manual AVD needs the same lifecycle owner and cleanup. Neither may become an additional human acceptance target. Evidence is saved under `build/api29-ci/`. Compare recorded image revisions, fingerprints, WebView versions and phase timings when diagnosing host differences; a local result never bypasses hosted checks. WSL2 is an optional Windows alternative only with usable KVM and checkout/SDK on the Linux filesystem, not a prerequisite for other contributors.

## Aggregate search verification

- `AggregateSearchRouteOwnerInstrumentedTest` exercises the production route owner with the narrow `SourceSearchSessionProvider` seam, including independently leased real installed V1 fixture clients, source eligibility, draft/applied separation, incremental identity merge, targeted retry, cancellation/retirement, normalized offline results, history, exact canonical Detail and Browse preference retention. It runs through `:app:connectedDebugAndroidTest`; source/network boundary tests remain in their owning modules.
- `ManualVerificationHandoffInstrumentedTest` installs an explicitly test-only Host API 1.3 unsigned-v2 overlay with identity `org.tsuyomi.test.wenku8.search`. `AggregateSearchFixtureArchive` assembles it through the existing importer/approval path from the immutable signed replay archive, adding deterministic synthetic V1 exports while retaining the nonsearch HTML fixture behavior. The original `wenku8-fixture.hxp` is never edited; a historical legacy-only package remains visibly search-upgrade-required. This overlay is not evidence of live or maintained-plugin compatibility; that requires separate real compiled source-package installation.
- The production verification journeys cover one-use no-cookie snapshot success (including later native pages), an exact paused second request step, and explicit first-page login retry. Captured-page summaries and their later-page lineage remain memory-only because WebView saves newly entered credentials after the resume callback; credential replacement retires only the affected query child, retains visible metadata and offers explicit re-search. A first-step, first-page login return may instead reacquire the same installed package for explicit child Retry; neither path silently replays or rebinds an old handle.
- Search continuation is host memory only: each source/applied query tracks at most 256 distinct opaque cursors, and the next distinct cursor yields a visible capped state rather than exhaustion. The separate aggregate 2000-item/4 MiB normalized-result ceiling remains unchanged. Cache/history/saved-state never contain continuation tokens or paused handles.
- Search lease, normalized-result and cover authority use a search-only AndroidKeyStore HMAC of source/origin, actual stored cookies and user agent, not the legacy cookie-name cache partition. The same-cookie-names/different-account-values regression preserves other source pages and Browse preference while retiring the affected child. The global-slot regression holds three admitted searches while the affected child queues with its original installed-source lease; disabling and re-enabling that source must not dispatch the queued request. Separate source-enable ABA cases cover retirement before page admission and optional cache publication, and assert the final replacement runs off Main. `QuotaFileStoreTest` covers quota reservation before final authority and preservation of the previous target on denial.
- The route-owner storage regressions exercise real private namespace setup failures, history DELETE/CLEAR quota failure without false deletion, and a suspended failing append that displays and retains its valid continuation without treating the older cache as a recreation receipt. `SearchScreenInstrumentedTest` owns local failure feedback and semantic viewport restoration after a shorter/reordered projection. These are fixture claims, not live service or device approval.
- Canonical Detail and directory failures render localized typed causes, not raw diagnostic stage/code text. Preserve distinct origin-authorization, redirect-rule and unsupported-method refusals rather than presenting them as network-settings or account-permission failures; unknown diagnostics fall back to the typed host failure. An absent protected favorites observation leaves membership unadopted and does not claim that the source or login changed. These visibility rules neither relax package/credential/custody admission nor establish live Detail success; original-source integration and controlled fixture evidence remain distinct.
- Parent/integration ownership serializes authorized builds and API 29 checks after all implementation slices settle. Named test selectors are scoped diagnosis, not implicit permission for a full suite, persistent review device or live account operation.

## Updates verification

- `UpdatesProductionJourneyInstrumentedTest` covers MainActivity, signed fixture, WorkManager, Room, Detail and Reader through `:app:connectedDebugAndroidTest`.
- Storage migration and recovery use `:core:database:connectedDebugAndroidTest` (`RoomUpdateStoreInstrumentedTest` and affected `Phase3MigrationInstrumentedTest` methods), not an empty database JVM task.
- Mirror reads are qualified by the requested installed package, not the current Browse selection. The protected shelf display read checks the saved credential record and durable actor in the same Room transaction as the snapshot read; native operations still require live native custody. Ownerless Room mirror reads cannot expose protected rows. Independently pinned local Library books remain locally usable.
- Background update capture has no foreground native favorite custody. An enabled protected mirror binding therefore fails capture with a typed source prerequisite and safe source/reason WorkManager progress/output, rather than returning an empty successful scan or fabricating a book candidate. Recovered protected mirror-only candidates are unavailable/partial; true local pins and legacy public mirrors retain their existing eligibility. No background Browse activation, automatic login or raw protected fallback is allowed.
- Generic mirror restore/refresh retains the mounted display owner. Explicit COPY additionally retains exact native lineage through publication; it never reacquires a new account's proof to relabel an old selection. The existing remote-library tests exercise package-qualified legacy reads/copies; native owner and recovery coverage belongs to the protected publication/update storage seams.
- `SourceRemoteLibraryPullInstrumentedTest#libraryFavoriteFolderLoadsVisibleArtworkThenRefreshesOnlyTheOpenedOrSelectedBook` mounts the production grouped Library mirror route with controlled source/media, verifies a placed row resolves artwork before any Detail entry, and traces its visible tap, cached directory, coalesced freshness, back navigation and explicit selected-book refresh. The signed `ForumReaderProviderInstrumentedTest#nativeFavoriteListedRevisionMarksPersistAcrossPullRestoreAndLocalCopyWithoutWebsiteWrites` covers the corresponding native flat route and distinct update evidence. These are fixture claims, not live source or human approval.
- Library mirror roots retain installed-source identity independently of Browse preference. Their drop availability follows the requested package's current ADD policy/source/native readiness; unavailable roots remain browsable with a concrete safe reason but are excluded from the destination rail and both direct-drop hit paths. Every direct mirror-card hit by a book is intercepted: invalid hits cannot fall through into local reordering. Rejected drops and post-readiness failures render the existing shared `InfoBanner` with an explicit Close action while loaded root/child books remain mounted; dismissal clears only the displayed failure. Native intent captures original custody before installed-package resolution or any other suspension, and the existing source-scoped default-off authorization remains required.
- Notification-denial scheduling requires an isolated API 33+ device and `UpdateSchedulerInstrumentedTest#notification_denial_does_not_block_periodic_scheduling`; API 29 does not cover that permission.
- For deliberate diagnostic inspection only, `-Ptsuyomi.keepP4cReviewState=true` together with `-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true` retains fixture test state. Never use these flags on a persistent shared candidate or treat them as permission to replace an approved APK.
