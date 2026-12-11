<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Contributing

Tsuyomi's monorepo contains two independently versioned components: the [Android host](tsuyomi-android/CONTRIBUTING.md) and the [platform-neutral protocol](tsuyomi-protocol/CONTRIBUTING.md), which owns schemas, fixtures, Host API and transfer contracts, and conformance. Source extensions are maintained in the independent [Chachaanteng/tsuyomi-extensions](https://github.com/Chachaanteng/tsuyomi-extensions) repository.

Use the [documentation registry](DOCUMENTATION.md) to locate the owner of a decision and the [repository governance](tsuyomi-android/docs/process/REPOSITORY_GOVERNANCE.md) for cross-repository change order, version tags, and rollback.

## Change boundaries

- Protocol behavior changes update `tsuyomi-protocol` schemas, valid/invalid fixtures, conformance tests, version, and changelog first within the same PR.
- Extension implementation and its contribution policy live in `Chachaanteng/tsuyomi-extensions`; every origin, capability, cookie scope, controlled WebView request and storage requirement remains explicitly declared. CAPTCHA or anti-bot bypass is prohibited.
- Android changes preserve module dependency direction, API 29 behavior, shared Standard/E-ink business state, and the option-applicability rules.
- Cross-component changes update affected Android/protocol consumers atomically; cross-repository extension integration pins an immutable commit and artifact digest. Host builds must not require an extension sibling checkout. Do not leave temporary shims, dual parsers, aliases or dead settings.

## Public inputs and local files

Shared contracts, checks and workflows, test source, sanitized deterministic fixtures, and screenshot goldens stay versioned so contributors, CI, and F-Droid reviewers can reproduce behavior.

Keep personal assistant instructions and Skills, MCP configuration, memory and handoffs, editor settings, and workstation-specific tooling and state ignored. Generated reports, APKs, local screenshots, emulator state, and credentials also stay ignored. A clean checkout with the documented toolchain must build and run public checks without private files, pre-existing home-directory configuration, or a maintainer's named device or test account. Keep authorized release signing and live or human acceptance separate from routine builds and CI.

## Review and pull requests

- Discuss substantial behavior, architecture or dependency changes in an issue before implementation. Describe scope, risks, verification and the rollback boundary; small fixes and documentation changes do not need a separate planning ceremony.
- Follow the affected [Android](tsuyomi-android/CONTRIBUTING.md) or [protocol](tsuyomi-protocol/CONTRIBUTING.md) guide. Include the relevant commands, results and environmental limitations in the PR; mark unexecuted checks explicitly.
- UI changes follow the [UI Constitution](tsuyomi-android/docs/design/UI_CONSTITUTION.md) and the [evidence procedure in UI Atlas](tsuyomi-android/docs/design/UI_ATLAS.md). Human visual/accessibility approval is not supplied by CI or an assistant.
- Required GitHub checks and maintainer review govern merge. A local check does not replace protected hosted checks, and contributors must not update screenshot references merely to make a failure pass.

## Checks

Use Python 3.11 or newer for repository tools and a supported Node.js LTS with npm for protocol work. Use `python3` instead of `python` where that is your interpreter name. Install REUSE 6.2.0 in your own Python environment to match the [repository workflow](.github/workflows/repository-quality.yml).

From the monorepo root, common repository checks are:

```text
python -m reuse lint
python tools/check_repository.py
```

When changing repository tooling, CI planning or the review workflow, also run the affected existing suites:

```text
python -m unittest tools/check_repository_test.py tools/android_ci_plan_test.py
python -m unittest discover -s tools/ui_review -p "*_test.py"
```

For protocol changes, run from `tsuyomi-protocol`:

```text
npm ci
npm test
```

Android setup, platform-specific build commands and optional local emulator checks are in the [Android guide](tsuyomi-android/CONTRIBUTING.md). GitHub Actions selects affected Android tasks through [`tools/android_ci_plan.py`](tools/android_ci_plan.py); do not treat a copied full task list as the current CI contract.

## Full local Linux CI

From the monorepo root, after provisioning the tools below:

```bash
bash tools/ci-linux.sh
```

This runs the normal host admission commands serially and stops at the first failure:

| Lane | Shared command | Coverage |
|---|---|---|
| [Repository](.github/workflows/repository-quality.yml) | `bash tools/ci-quality.sh repository` | REUSE, repository policy, and checker, planner and review-tool tests |
| [Protocol](.github/workflows/protocol-quality.yml) | `bash tools/ci-quality.sh protocol` | `npm ci`, conformance tests and lockfile drift check |
| [Host extension baseline](.github/workflows/extensions-quality.yml) | `bash tools/ci-quality.sh extensions` | Frozen Wenku8 HXP checksum and replay provenance digests; no producer checkout |
| [Android](.github/workflows/android-quality.yml) | `bash tools/ci-android.sh plan`, `bash tools/ci-android.sh build`, `bash tools/ci-android.sh device` | Full planner selection: debug builds, JVM tests, lint, screenshot goldens, and serialized instrumentation on one disposable API 29 emulator |

There is deliberately no base argument: the Android planner uses the full matrix for `HEAD`, and protocol always runs. This checks the working tree, including local edits. Use a clean checkout and record its SHA to report evidence for a commit; don't change it or run competing Gradle or device jobs during the run. For a narrower reproduction, use the [component commands](tsuyomi-android/CONTRIBUTING.md#linux-android-ci-commands) and applicable [G5 authorization](tsuyomi-android/docs/process/QUALITY_GATES.md#assistant-local-execution-authorization), not a partial run reported as full.

### Provision the Linux environment

Use **Ubuntu 24.04 x86_64** on hardware, a VM with usable nested virtualization, or WSL2 with working KVM. On WSL2 keep the Git checkout, tools and SDK on the Linux filesystem, not `/mnt/c` or a Windows SDK. Use Bash, native Git and GNU coreutils, and a real Git clone or worktree (not a downloaded ZIP). The device runner checks actual KVM acceleration; `/dev/kvm` must be readable and writable by your user, for example via the `kvm` group after a fresh login. Install the emulator's Linux runtime libraries if not present (e.g. `libgl1`, `libpulse0`, `libnss3`, `libx11-6`, `libxkbcommon0`). There is no Windows or unaccelerated fallback.

1. Install `python3.12`, `python3.12-venv`, Git, CA certificates and archive tools (e.g. `curl`, `unzip`, `xz-utils`) from Ubuntu. Put REUSE in a venv outside the checkout:

   ```bash
   mkdir -p "$HOME/.local/tsuyomi-ci"
   python3.12 -m venv "$HOME/.local/tsuyomi-ci/python"
   source "$HOME/.local/tsuyomi-ci/python/bin/activate"
   python3 -m pip install 'reuse==6.2.0'
   ```

2. Download and verify the [Linux x64 Temurin JDK 17.0.19+10](https://github.com/adoptium/temurin17-binaries/releases/tag/jdk-17.0.19%2B10) (`OpenJDK17U-jdk_x64_linux_hotspot_17.0.19_10.tar.gz`) and [Linux x64 Node.js 22.23.5](https://nodejs.org/en/download/archive/v22.23.5) (`node-v22.23.5-linux-x64.tar.xz`, bundled **npm 10.9.9**) against the upstream checksums. Extract them under `$HOME/.local/tsuyomi-ci` and select both installations in the same shell as the venv:

   ```bash
   export JAVA_HOME="$HOME/.local/tsuyomi-ci/jdk-17.0.19+10"
   export PATH="$JAVA_HOME/bin:$HOME/.local/tsuyomi-ci/node-v22.23.5-linux-x64/bin:$PATH"
   ```

   Use a checkout without IDE-generated `tsuyomi-android/local.properties` or a Gradle daemon-JVM override. Leave Java/Gradle JVM option overrides unset. The entry point defaults `GRADLE_USER_HOME` to `$HOME/.cache/tsuyomi-linux-ci/gradle`; an explicitly selected Gradle home must not have user `gradle.properties` or init scripts. No system Gradle is needed.

3. Unpack the [Linux Android SDK Command-line Tools](https://developer.android.com/studio#command-tools) into a writable SDK so that `sdkmanager` and `avdmanager` are at `cmdline-tools/latest/bin/`. Review and accept the SDK licenses once:

   ```bash
   export ANDROID_HOME="$HOME/.local/tsuyomi-ci/android-sdk"
   "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --sdk_root="$ANDROID_HOME" --licenses
   ```

   The Android wrapper uses this SDK (`ANDROID_SDK_ROOT` is set to match) and installs missing Platform 37, Build-Tools `36.0.0`, NDK `28.2.13676358`, CMake `3.22.1`, platform-tools, emulator and the [API 29 x86_64 system image](tools/android_api29_profile.json). Allow network access for missing tools and locked dependencies (SDK, Gradle/Maven and npm), or provision the caches first. No credentials, site accounts or release keys are required. Do not set `GITHUB_ACTIONS` locally.

### Optional independent producer CI

Use a revision of the independent [extension repository](https://github.com/Chachaanteng/tsuyomi-extensions) that contains its ordinary `tools/ci.sh` entry point. Download and verify [Linux x64 Node.js 20.18.0](https://nodejs.org/en/download/archive/v20.18.0) (`node-v20.18.0-linux-x64.tar.xz`, bundled **npm 10.8.2**) separately and extract it under `$HOME/.local/tsuyomi-ci`. From the **producer checkout root**, run this in a subshell so it does not change the host toolchain:

```bash
(
    set -e
    producer_bin="$HOME/.local/tsuyomi-ci/node-v20.18.0-linux-x64/bin"
    export PATH="$producer_bin:$PATH"
    [[ -x $producer_bin/node && -x $producer_bin/npm &&
        $(node -p '[process.platform, process.arch, process.version].join(" ")') == 'linux x64 v20.18.0' &&
        $(npm --version) == 10.8.2 ]] || {
        echo 'Use the Linux x64 Node.js 20.18.0 distribution with bundled npm 10.8.2.' >&2
        exit 1
    }
    bash tools/ci.sh
)
```

The producer command installs and tests its own lockfile and verifies fixture determinism in a temporary directory. To also check commit attribution, replace the last command inside the subshell with `bash tools/ci.sh --check-commits BASE HEAD`, using two real producer revisions. A no-argument run does not check a hosted PR/push range. Neither producer CI nor the host replay check proves exact release-pair compatibility.

### What a local result does not match

- It matches the shared commands and specified toolchain pins, not the GitHub runner image, PR merge SHA or event-derived path selection, hosted job isolation/caches/timeouts, upload/retention of artifacts, or protected status checks. The local Android parser build inherits the selected host Node/npm; the Android hosted workflow does not pin those tools. Read local Android reports in the component `build/` directories and emulator receipts under `tsuyomi-android/build/api29-ci/`.
- Android command-line tools, platform-tools, emulator and the patch revisions of the selected platform and system image can move. The image ID and emulator profile are shared, not a promise of byte-identical SDKs, system/WebView builds, fonts/rendering or virtualization. Record the actual environment and don't replace a failed golden or switch images to claim parity.
- The Pixel 6 managed-device pilot, release packaging, signing/publication, and exact producer/host release-pair checks are separate. Neither they nor a producer checkout are required for this command. Local passes do not replace protected GitHub admission or human review.

## Licensing and secrets

- New source files require SPDX copyright and license identifiers.
- Copied or adapted upstream work requires compatibility review, pinned provenance, retained notices, and an updated `THIRD_PARTY_NOTICES.md` in the same PR.
- Never commit cookies, tokens, accounts, private keys, signing material, unredacted site content, databases, local SDK paths, or private test data.
- The host/protocol remain Apache-2.0; independent derivative extensions are AGPL-3.0-only with historical Apache obligations retained, as owned by ADR 0001. Adopting third-party copyleft implementation into the host/protocol requires separate compatibility review. Repository separation grants no license exception; public behavior research is not permission to copy or translate protected code.
