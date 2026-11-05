<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Optional assistant tooling registry

This file inventories the maintainer's assistant integrations, primarily OMP. Its client-specific dispatch and scheduling rules apply only when using that integration; they do not require contributors to install OMP, other assistant clients, MCP servers, user-scoped Skills or private memory. Ordinary development uses the [contribution guides](CONTRIBUTING.md) and checked-in build/check scripts with the contributor's chosen editor and SDK tools.

Within a configured integration, the records below identify task owners, invocation conditions and exclusions. Product behavior, Phase authorization, evidence, machine state, credentials and provider-private configuration remain with their own authorities. Tool names, home-directory locations and health commands are integration examples, not a shared workstation contract.

## Resource record standard

Every registered resource is described with the same fields:

| Field | Meaning |
|---|---|
| Owner | Canonical implementation/configuration and the client responsible for it. |
| Trigger | Observable condition that makes the resource mandatory. |
| Preconditions | Required skill read, authority read, input, or environment state. |
| Method | The bounded operation the resource performs. |
| Output | Fact, edit, evidence, or artifact it is allowed to own. |
| Do not use | Overlap, authority, privacy, or destructive cases that exclude it. |
| Fallback | Next owner, allowed only after the primary owner is unavailable or has failed. |
| Health check | Non-destructive proof that discovery/transport works. |
| Scope | Inputs, surfaces and side effects the resource may touch. |
| Completion | Observable condition that releases the resource; includes required cleanup or handoff. |

Missing fields are governance defects. Availability is runtime state: a registered resource being disconnected does not transfer ownership to a duplicate tool. A tool call ends when its Completion condition is met; it must not continue exploring, retrying or collecting evidence without a new trigger.

## Canonical locations

| Resource | User scope | Tsuyomi project scope | Rule |
|---|---|---|---|
| Session instructions | `~/.omp/agent/AGENTS.md` and `RULES.md` | `AGENTS.md`, component `CONTRIBUTING.md`, authoritative contracts | Durable project rules stay versioned; personal configuration never becomes product authority. |
| Skills | `~/.agents/skills/<name>/SKILL.md` | `.agents/skills/<name>/SKILL.md` | One canonical directory. Provider-specific paths may be generated links, never independent copies. |
| MCP | `~/.omp/agent/mcp.json` | `.omp/mcp.json` only for a project-owned server | OMP owns shared definitions and allow/deny policy; provider-internal runtime servers remain with their provider. |
| Local continuity/evidence | — | `.local/ACTIVE_HANDOFF.md`, `.local/ai-reviews/`, build outputs | Ignored, transient, non-authoritative, and never a substitute for contracts or tests. |

`~/.agents/skills` is the cross-agent user source. Link it to supported clients with the Skills CLI; do not copy skill directories between Claude Code, Codex, OpenCode, GitHub Copilot, and OMP.

### Local implementation-economy reminder

| Field | Value |
|---|---|
| Owner | The local root `AGENTS.md` section `Implementation economy`; OMP's native context/rule loader owns delivery. |
| Trigger | Apply before code changes; the short reminder remains always-apply in OMP requests. |
| Preconditions | Root `AGENTS.md` is present in injected context and the native rules provider is enabled. |
| Method | Use the injected section without rereading unchanged files. Optional local `.omp/RULES.md` points to it and reminds the agent that minimal diffs cannot override explicit scope or correctness/evidence obligations. |
| Output | Smaller complete root-cause changes using existing owners, patterns and platform facilities; no reduction of required behavior or verification. |
| Scope | Local agent instructions only. `AGENTS.md` and `.omp/` stay ignored; product, contribution and release contracts remain versioned at their existing owners. |
| Do not use | No duplicate full ruleset, passive Skill, per-turn prompt-injection extension, mode switch or additional product/authorization authority. No repeated file read merely to acknowledge compliance. |
| Fallback | If the sticky reminder is absent or shadowed, the injected root context remains the instruction source. If required context is missing, read that section directly; do not install a second injector. |
| Health check | In a fresh/reset OMP session, check that root context and the short sticky body are each present once. Inspect counts/booleans only, not full provider payloads or secrets. Check root and component launch directories; do not equate delivery with model compliance. |
| Completion | Instructions are discovered without duplicate bodies, repository policy remains green, and activation limitations are recorded. No A/B performance claim is required or implied. |

OMP rediscovers native rules at session creation/reset; existing sessions need `/new` or `/clear` to pick up this local reminder. Native `RULES` entries are name-deduplicated: a user-level `RULES.md` can shadow the project file, and a nearer non-empty `.omp/` can hide the root sticky file. Diagnose the selected source rather than copying rules into multiple directories. Stable request context is not an accumulating transcript copy; actual token cost and cache discounts depend on the provider. Prompt delivery cannot enforce model compliance or replace tool permissions.

## Deterministic dispatch

1. Classify the required output: repository fact, symbol fact, current web fact, library API fact, code edit, Android build result, device fact, visual evidence, maintainability report, or issue handoff.
2. Read every matching Skill before invoking its workflow. Read the owning contract before a tool can change product-visible or security-sensitive behavior.
3. Use the first owner in the tables below. A familiar fallback is not an alternative first choice.
4. Escalate only when the first owner is unavailable or fails for the required capability. Record the failed capability; do not rerun equivalent tools to manufacture duplicate evidence.
5. One observable claim has one evidence owner. Behavior, geometry, pixels, device state, and human judgment are different claims and may therefore have different owners.
6. Stop before destructive, account-affecting, remote-write, canonical-device, publication, merge, or release actions unless the current authorization explicitly covers them.

Image viewing is opt-in. Image reads and captures must not automatically invoke `imgcat` or create terminal preview panes; a terminal rendering failure does not authorize an automatic viewer workaround.

### Task dispatch and primary results

Use `task` only for authorized independent slices with non-overlapping file ownership and a shared contract; trivial work stays inline. Select an agent through the native task interface, not a per-task model field. Read effective native role/agent configuration before selecting the most specific matching agent; configuration and actual launch metadata, not prose or inherited context, establish the route. Check the live registry before dispatch, allow at most four working children across all roles, and prohibit managers or child delegation. Reusing a paused worker does not select a new route. Confirm the actual resolved route after launch; stop a mismatch immediately, preserve its work as incomplete/unverified, and verify it is no longer running.

Heavy work uses the configured task model through the default task agent or a specialist whose resolved route matches that role; lightweight mechanical work may use its cheaper role. A specialist that cannot supply that route falls back explicitly to the configured task agent, not silently to the main/default model. Do not change provider configuration to obtain a route.

Native OMP configuration changes need user approval. Record effective limits and whether session-only or saved; rejected or unanswered writes do not enable limits or model badges. These instructions are continuity, not runtime enforcement.

Workers return changed paths, primary source/artifact identity, the claim that source establishes, and observed result/limits; a terminal result contains `data` **or** `error`, never both. They do not build, test, lint, format, operate devices or mutate Git during the batch. The parent waits for every child to settle, releases unused children, integrates the slices and freezes the combined source packet before serialized validation and independent review through the existing owners.

Keep three facts separate: the actual execution route, whether result transport succeeded, and what the primary source proves. Reconcile a failed/empty transport or conflicting summary against existing edits, artifacts, native result records and process state. Primary source wins over transport status or reassuring prose; source changes alone do not prove runtime behavior. Recover context from completed receipts, not by rerunning completed effects. If primary facts remain unavailable, name that specific limit rather than inventing success or failure.

## Execution resource modes

The optional assistant workflow has two explicit workstation resource modes. The selected mode persists for the conversation until changed; it selects resource pressure, not validation scope or authorization. [`QUALITY_GATES.md` G5](tsuyomi-android/docs/process/QUALITY_GATES.md#assistant-local-execution-authorization) owns execution grants, context equivalence, failure diagnosis and completion boundaries. Native configuration and the checked-in wrappers/runner are runtime truth; this registry does not enforce them.

| Mode | Trigger and persistence | First owner | Completion boundary |
|---|---|---|---|
| `LOW` | Default when unstated; `低占用模式`, `低资源模式` or equivalent selects it until changed. | `tsuyomi-android/tools/Run-Gradle-Low.bat` for authorized bounded direct development. | Record the selected result under G5; no local API 29 runner, matrix, preflight or `--prepare-only`. Hosted protected checks remain the CI path. |
| `HIGH` | `高速模式`, `全速模式` or equivalent explicit request selects it until changed. | `tsuyomi-android/tools/Run-Gradle-High.bat` for authorized direct development; `tools/android_api29.py` only for a separately authorized diagnostic/admission task. | Record only the authorized proof; mode selection is not admission or permission to widen checks. Hosted protected admission remains independent. |

For runnable commands, flags, daemon/task selection, image/runtime preparation and host limits, use [`tsuyomi-android/CONTRIBUTING.md` — Local API 29 runner](tsuyomi-android/CONTRIBUTING.md#local-api-29-runner), the selected wrapper, runner `--help` and `tools/android_api29_profile.json`. The common runner is local explicit-HIGH or hosted `ci` only; never use a local non-`HEAD` run or imply host equivalence from shared configuration. Do not run competing Gradle invocations against one checkout; device execution stays serialized.

For device work, G5 owns inventory, bound AVD identity, preserved data/signing/display/account state, success/failure/cancellation cleanup and the one retained exact-APK human target; [`AVD_MATRIX.md`](tsuyomi-android/docs/verification/AVD_MATRIX.md#assistant-device-ownership-and-cleanup) owns recipes. Disposable automation never replaces canonical or human-review state and fixture-clearing setup never targets a persistent candidate. Repository prose and client hooks are not a runtime sandbox for direct shell/eval/subprocess access.

## Scope and completion

| Resource | Scope | Completion / stop condition |
|---|---|---|
| `read` | One known path/URL and only the sections needed for the current decision | Required source facts are grounded; stop before unrelated sections or linked documents whose triggers do not match |
| `glob` | Path structure under explicit roots/patterns | Candidate paths are identified; stop and hand the selected path to `read`/`grep` |
| `grep` | Text/regex matches under explicit roots | Relevant definitions/callsites/conflicts are located or absence is established with an appropriately broadened query |
| LSP | Semantic symbols supported by the configured language server | Definitions/references/diagnostics/refactor results are complete; after an applied refactor, affected diagnostics are clean or recorded |
| `ask` | One user decision with materially different tradeoffs that repository/context/tool research cannot resolve | A concrete option or typed answer is returned; resume execution and do not ask again unless a new decision appears |
| `todo` | One explicit checklist or non-trivial task with at least three distinct steps | Every item is completed, dropped, or externally blocked; clear/replace stale lists rather than keeping parallel task state |
| `multi_tool_use.parallel` | Independent tool calls with no ordering, shared-state, or edit dependency | Every call returns or fails independently; dependent follow-up begins only after the barrier |
| `task` | Authorized independent slices under [Task dispatch and primary results](#task-dispatch-and-primary-results) | Every child settles and the parent integrates/freezes the combined packet before serialized validation; actual route, result transport and source claims remain separate |
| `eval` | One incremental persistent-kernel computation or browser-control step not better owned by a specialized tool | Required computed/interactive result exists; close browser tabs and release external resources while retaining only useful kernel state |
| `edit` | Displayed, anchored lines of existing files | Intended surgical changes apply with no rejected/stale hunk; re-ground before another edit |
| `write` | New file, intentional complete replacement, archive/database write, or mounted `xd://` invocation | Complete content/request is accepted and its format/consumer validates; do not use it for follow-up surgical edits |
| `ast_edit` | Structural codemod across explicitly named parseable source paths | Staged matches are reviewed and explicitly resolved or rejected; affected parser/compiler checks then own verification |
| `bash` | One bounded external binary or short fact pipeline | Command exits and its exact result is captured; no service/process remains unmanaged |
| `hub` | One named long-running process, subagent message, or background-job lifecycle | Required reply/state/output is observed; stop/release the process or child unless persistence was explicitly required |
| `debug` | One launched/attached runtime debug session and explicitly named state/breakpoints | Required runtime state is observed or changed, then the debug session is terminated |
| Mnemopi memory | Durable project/user decisions or cross-session history relevant to the current task | Recalled facts are reconciled with current authority; only durable normalized facts are retained; stale memory is updated/invalidated |
| `web_search` | Current external facts not available at a known URL or library-doc owner | Claims are corroborated and cited; stop before general browsing unrelated to the question |
| Browser | One interactive/authenticated JavaScript surface | Requested interaction/state is observed and the managed tab is closed/released |
| `image_gen` | One requested generated image or edit to a supplied image | Requested image is returned once; it is not reused as runtime screenshot or product-approval evidence |
| `xd://report_issue` | One reproducible mismatch between a tool's documented behavior and observed output | A concise tool/behavior report is accepted; continue with a safe fallback or record the blocker |
| Gradle Wrapper | Authorized changed/coupled proof under [G5](tsuyomi-android/docs/process/QUALITY_GATES.md#assistant-local-execution-authorization), using the selected resource wrapper | Record exact source/command/result/limits; no competing Gradle process, automatic widening or substitution for required hosted/human evidence |
| `tools/android_api29.py` | Separately authorized explicit-HIGH diagnostic/admission or hosted Android lane; command/runtime owner is [Android CONTRIBUTING](tsuyomi-android/CONTRIBUTING.md#local-api-29-runner) | Selected run and G5-owned lifecycle cleanup finish with recorded outcomes; diagnostics are not full admission and a disposable AVD never becomes another human target |
| Repository policy / REUSE | Versioned repository artifacts, registry drift and licensing | Both selected checks pass or exact violations are reported; generated bytecode/build residue is removed |
| `android-cli` | Official Android docs plus authorized SDK/AVD/device/app operations | Requested fact/deployment/layout/PNG/Journey is produced and device ownership/state is recorded; temporary capture/setup is cleaned |
| `tsuyomi-android-review` | Changed Android UI/review surfaces selected by policy | UI-R-selected evidence owners finish, AI state remains `PENDING`, human-only items and device ownership are handed off |
| `tsuyomi-context-router` | Unresolved task ownership and bounded repository context selection | Every requested facet has an owner, affected section, downstream action and authorization boundary; continue the user task without a routing-only yield |
| `frontend-design` | Candidate visual direction for a new/materially reshaped visible surface | One direction is selected and critiqued against Tsuyomi/Android authority; implementation/review passes to project owners |
| `screenshot` | Explicit desktop/system capture or last-resort surface without native capture | Requested image is saved/returned once; temporary capture files are removed unless evidence ownership requires retention |
| `smell-check` | User-selected source/test path set, read-only | Report covers the requested profile/path set with evidence strengths; no fixes are applied |
| `find-skills` | Discovery/evaluation of an installable capability | Candidates are assessed for owner overlap, provenance, license, maintenance and security; installation requires a separate justified action |
| `to-spec` | Decided future work matching repository trigger policy | Owning issue is created/amended, or pending spec plus publication blocker is recorded; it never leaves binding decisions only in the issue |
| `writing-for-agents` | Agent-facing instructions, Skills and context pointers | Changed trigger and bypass are exercised; authority stays single-owner; no unsupported efficiency claim |
| `grill-with-docs` | Unresolved material design choices in the requested scope | Decisions affecting behavior, trust/data boundaries and acceptance are resolved or explicitly blocked; resume authorized work |
| `domain-modeling` | Changed or conflicting domain terms and invariants | One current definition/decision remains at the existing owning contract, with supersession reconciled |
| `diagnosing-bugs` | Reported bug or performance regression and its directly coupled path | Exact symptom has bounded before/after evidence, or the missing runtime prerequisite is stated; temporary instrumentation removed |
| `code-review` | Fixed source packet, including selected dirty/untracked changes | Separate Standards and Spec findings cite evidence, severity and runtime limits; no review-derived approval |
| `retro` | One component/version closeout and its available evidence | One version report records coverage, causes and prioritized accountable actions; repeat closeout adds only new evidence |
| Context7 | One identified third-party library and API/version question | Library ID and relevant current documentation answer are captured; stop before general web/platform research |
| UIAutomator2 | One Android CLI capability gap for input/system UI/hierarchy | Requested interaction or single fallback hierarchy completes; disconnect/release and do not duplicate working Android CLI evidence |
| `node_repl` | No OMP scope | Never starts in OMP |
| `websearch` | No OMP scope | Never starts in OMP; use native `web_search` |
| `grep_app` | No OMP scope | Never starts in OMP; use native `grep` |

## Native and repository tools

| Resource | Owner | Trigger | Preconditions | Method | Output | Do not use | Fallback | Health check |
|---|---|---|---|---|---|---|---|---|
| `read` | OMP native | Known file, URL, document, archive, database, image or video | Path/URL is known; select only needed ranges | Read bounded selector or decoded resource | Source fact or decoded content | Browser for static content; shell paging/listing | Browser only for JavaScript, authenticated or interactive state | Read a harmless known repository file |
| `glob` | OMP native | Repository path structure or candidate discovery | Explicit root/pattern | Match paths | Candidate paths | Shell `find` or directory enumeration | Narrow the pattern; no alternate owner | Match one known project pattern |
| `grep` | OMP native | Text/regex location, conflict or absence | Explicit roots and appropriately scoped pattern | Search with built-in regex engine | Anchored matches | Shell `grep`, `rg` or `awk`; semantic reference work when LSP exists | Narrow/broaden roots/pattern; never shell search | Search a known literal in one file |
| LSP | OMP `xd://lsp` | Definition, reference, hover, type, implementation, rename, import fix or diagnostics | Read LSP device docs; supporting server available; exported-symbol edits require references first | Invoke semantic operation; apply server refactor/action where appropriate | Semantic result or applied refactor | Text/manual cross-file rename while supported | Targeted compiler/search evidence only when no server supports the file type | Query capabilities/status for the affected language |
| `ask` | OMP native | User must choose among materially different tradeoffs | Exhaust repository/context/tool evidence; provide two to five distinct options | Ask one grouped decision | User-selected option or typed answer | Asking for facts available in files/tools; choices with a safe standard default | Choose the conservative standard when tradeoff is not material | Not applicable without a real decision trigger |
| `todo` | OMP native | User checklist or non-trivial work with at least three steps | Exact 5–10 word task identities are known | Initialize/update one phased list alongside real work | Current execution state | Trivial work, a todo-only turn, duplicate task state | Plain execution for fewer than three steps | View the current list when exact task text is lost |
| `multi_tool_use.parallel` | OMP native | Two or more tool calls are independent | No output/order/shared edit dependency | Dispatch one parallel batch | Independent results | Dependent calls or concurrent edits to shared state | Sequential calls when dependency exists | Run only with harmless independent reads/checks |
| `task` | OMP native configuration and actual launch metadata | Authorized independent subagent slices | [Task dispatch and primary results](#task-dispatch-and-primary-results): matching role, live registry, shared contract and exclusive ownership | Dispatch through the current native task interface; parent integrates/freezes before serialized validation | Primary-source-backed child edits/results and explicit limits | Nested delegation, overlapping ownership, child validation, prose treated as route enforcement | Parent executes directly when delegation is unavailable | Inspect native route metadata only when dispatch/maintenance needs it |
| `eval` | OMP native | Persistent Python/JS state, one-step computation, custom browser control or temporary tool definition | No simpler specialized tool owns the operation; browser tab opened before use | Run one incremental cell and reuse kernel state | Computed fact, structured result or interactive evidence | Routine file/search/edit/shell replacement; unclosed tabs or services | Specialized owner for the operation | Evaluate a side-effect-free expression |
| `edit` | OMP native | Surgical existing-file change | Latest anchored lines read; changed ranges alone selected | Apply line-anchored patch | Updated existing file | Whole-file rewrite for a small change; stale/unseen ranges | `write` only for genuine full replacement | Apply only after an anchored read |
| `write` | OMP native | New file, full replacement, archive/database operation or mounted device invocation | Complete content/schema known; mounted-device docs read before first use | Write full content or JSON request | File, row or device result | Incremental existing-file edits; unrequested Markdown creation | `edit` for surgical changes | Write only to a safe temporary target or required device route |
| `ast_edit` | OMP `xd://ast_edit` | Multi-file structural codemod where text replacement is unsafe | Read device docs; parseable languages; explicit paths and AST patterns | Stage rewrite, inspect proposal, then resolve/reject | Applied or discarded structural rewrite | One-off text edit, cross-file symbol rename supported by LSP, malformed parse | LSP rename/refactor or anchored `edit` | Stage and reject a bounded known match |
| `bash` | OMP native | One external CLI or short fact pipeline | Specialized tool does not own the operation; bounded command/cwd | Execute one process/pipeline | Captured exit/output | File reads/search/edits, services, debuggers, complex scripts | Matching specialized tool | Run a harmless version/count command |
| `hub` | OMP native | Long-running service/process, subagent coordination or background-job lifecycle | Stable process/peer/job identity; readiness/stop condition defined | Start/message/wait/log/stop named owner | Reply, readiness, logs or lifecycle state | Unmanaged background shell process; polling when auto-delivery suffices | No unmanaged fallback | List peers/processes or start a harmless bounded service only when needed |
| `debug` | OMP `xd://debug` | Breakpoints, stepping, threads, variables or runtime memory are required | Read device docs; target/adapter/session known; no active conflicting session | Launch/attach and perform bounded DAP operations | Runtime state or controlled mutation | Shell debugger, logging-only substitution, source-only reasoning when runtime state is required | Targeted reproduction/instrumentation if adapter unavailable | List sessions or launch only under a real debug trigger |
| Mnemopi memory | OMP `recall`/`reflect`/`retain`/`memory_edit` | Prior decisions/preferences/history affect current work, or a durable normalized decision was reconciled | Current repository/user authority checked first; full memory read before update | Recall/reflect, then retain/update/invalidate only durable facts | Relevant memory context or updated durable record | Secrets, raw prompts/transcripts, ephemeral task state, authorization grants | Repository handoff for transient state | Recall one non-sensitive project topic |
| `web_search` | OMP native | Current external information without a known URL/library owner | Search question and recency known; prefer primary sources | Search and corroborate | Cited current sources | Known URL, library API docs, repository content | Direct `read` for known URLs; Context7 for library APIs | Run only for a real current-information question |
| Browser | OMP browser via `eval` | Interactive/authenticated JavaScript web UI | Open dedicated/authorized tab; static `read` insufficient | Observe/interact/evaluate, visually confirm, close tab | Actual page state or interaction evidence | Static pages; navigating user's visible relay tab without authorization | `read` for static content | Open and close a harmless public page |
| `image_gen` | OMP image tool | User requests image generation or editing | Concrete prompt/image; product authority already known when applicable | Generate/edit one image | Image artifact | Runtime screenshot, UI verification, evidence fabrication | Existing assets/manual design workflow | Not invoked without a real generation request |
| `xd://report_issue` | OMP mounted QA reporter | Tool output contradicts documented behavior for the supplied parameters | Preserve concise reproducible mismatch without private data | Write one plain tool/behavior report | Accepted QA report | Product bug reports, speculative complaints, retries without evidence | Continue with safe owner/fallback | Not invoked without an observed tool mismatch |
| Gradle Wrapper | Repository wrapper; `tsuyomi-android/tools/Run-Gradle-Low.bat` / `Run-Gradle-High.bat` select local resources | Authorized Android compile/lint/test/build claim | [G5 execution map](tsuyomi-android/docs/process/QUALITY_GATES.md#assistant-local-execution-authorization) and selected mode | Use the existing [Android entrypoints](tsuyomi-android/CONTRIBUTING.md#verification) for the mapped proof | Exact source, command/process/order, observed result and limits | Automatic focused-to-adjacent/full widening, competing Gradle invocations or mode treated as permission | Follow G5 diagnosis; preserve unexecuted obligations as `PENDING` | Read wrapper/help only for a real maintenance question |
| `tools/android_api29.py` | Root runner, `tools/android_ci_plan.py` and `tools/android_api29_profile.json` | Separately authorized explicit-HIGH diagnostic/admission or hosted Android lane | [G5](tsuyomi-android/docs/process/QUALITY_GATES.md#assistant-local-execution-authorization); [Android CONTRIBUTING](tsuyomi-android/CONTRIBUTING.md#local-api-29-runner) and actual runner/help supply command, SDK/image and runtime facts | Execute the original selected runner context; retain receipts and complete its owned lifecycle | Existing `tsuyomi-android/build/api29-ci/` receipts, logs, exact immutable input/worktree overlay, process/order, results and limits | Local LOW including prepare-only, local non-HEAD, canonical/persistent-device setup, focused result called full admission or shared inputs called identical hosts | Stop on unavailable image/runtime and use the runner's actionable instructions; no automatic SDK install/license acceptance or substituted image | Runner `--help` for maintenance; preparation creates an AVD and requires its own authorized scope |
| Repository policy / REUSE | `tools/check_repository.py`, unit tests and REUSE CLI | Repository artifact, registry-drift or licensing verification | Repository root and affected scope known; suppress/remove generated bytecode | Run exact policy/tests/REUSE checks | Policy/license result | Manual inventory as final proof | None | Run repository checker and relevant unit tests |

## Skills

Read a matching skill before use. OMP registers skills at session startup; after installing, moving, or enabling one, restart OMP before testing `skill://<name>`.

Context-router adoption, material routing expansion, and memory-maintenance extension enablement require a predeclared historical-task replay with equal task scope, frozen inputs, model/settings and answer-quality criteria. Include candidate instructions, retained notices and ordinary-task overhead in reported token usage, count cached input as tokens, and declare the timing boundary. Both elapsed time and total tokens must decrease without lost required evidence; failure of either metric, missing usage or unequal quality means do not adopt the candidate. Record sample size, cache conditions and limitations with local evidence; a single-model pilot never proves universal savings. This gate governs changes, not ordinary Skill calls.

| Skill | Owner | Trigger | Preconditions | Method | Output | Do not use | Fallback | Health check |
|---|---|---|---|---|---|---|---|---|
| `android-cli` | User: `~/.agents/skills/android-cli` | Android platform docs, SDK/AVD lifecycle, deployment, device inspection, hierarchy, PNG or Journey work | Read the Skill; identify device/package ownership and authorization before state change | Use the documented `android` command workflow for the bounded docs/build/device/capture operation | Official-doc fact, AVD/device fact, deployment, layout, PNG or Journey evidence | Gradle correctness, desktop screenshots or bypassing device authorization | UIAutomator2 only for input/system UI or one failed hierarchy capability | `android doctor` or read-only device listing |
| `tsuyomi-android-review` | Project: `.agents/skills/tsuyomi-android-review` | Android UI or Review Graph/review-infrastructure change | Read the Skill's matching entry branch: workflow-only policy/infrastructure or affected UI contract/evidence; `android-cli` only for platform/device operations | Workflow-only: existing UI-R1 then stop. Real UI: policy-selected authorized evidence; design stack only for visible creation/material reshape/unresolved design | Impact report, bounded production evidence and human-only pending items | Unrelated device/design ceremony, product authority, AI approval, fixture-only finalization or canonical replacement | Human owns qualitative verdict; no duplicate UI reviewer owner | Existing Skill tests and workflow-only UI-R1 when explicitly selected |
| `tsuyomi-context-router` | Project: `.agents/skills/tsuyomi-context-router` | WORKSPACE context-routing entry matches; Skill owns detailed trigger/exclusion algorithm | Read Skill and reuse current bootstrap/context; private memory is optional navigation input | Select existing owners and complete relevant sections, then release to the specialist/tool | Minimal in-session owner/section/action mapping; no persistent index | Known-owner local tasks, specialist re-entry, product rules, memory writes, permission grants or duplicate registries | Direct canonical file read when discovery is absent; existing DOCUMENTATION dispatch if file is unavailable, recording the defect | Fresh-session registry plus canonical Skill read; bounded invocation/bypass replay |
| `frontend-design` | User: `~/.agents/skills/frontend-design` | Creating or materially reshaping a visible UI | Read the Skill and owning Tsuyomi UI authority first | Produce and critique one intentional visual direction before implementation | Candidate visual direction and critique | Product behavior, Material/API correctness, minor behavior-only fixes or final approval | Existing design system plus official Android guidance | `read skill://frontend-design` |
| `screenshot` | User: `~/.agents/skills/screenshot` | User explicitly requests desktop/system capture, or no surface-specific capture exists | Read the Skill; establish that Android/browser/native capture does not own the surface | Run one OS-level capture workflow | Desktop/system screenshot | Android capture when Android CLI works; browser capture when browser owns the page | Surface-specific capture first | `read skill://screenshot` |
| `smell-check` | User: `~/.agents/skills/smell-check` | User explicitly requests smell, maintainability, tech-debt, duplication, nesting or test-smell audit | Read the Skill; user supplies or accepts a path scope/profile | Run the prescribed read-only measurement and evidence-strength audit | Scoped smell report | PR/security review, implementation, formatting or generic quality check | Normal review for correctness/security | `read skill://smell-check` |
| `find-skills` | User: `~/.agents/skills/find-skills` | User asks whether an installable Skill can perform a capability or asks to discover one | Read the Skill; identify existing owner and evaluation criteria | Discover candidates and assess overlap, provenance, license, maintenance and security | Candidate inventory and adoption recommendation | Silent installation, search-rank authority or replacing an owner without conflict analysis | Manual upstream research | `read skill://find-skills` |
| `to-spec` | User: `~/.agents/skills/to-spec` | Repository trigger policy in `DESIGN_MEMORY_WORKFLOW.md` matches | Read the Skill; reconcile repository authority; verify GitHub auth and exact label before publication | Package the decided work into the owning issue or ignored pending spec | `ready-for-agent` issue/amendment or pending spec with blocker | Small isolated correction, unresolved interview, substitute for implementation or duplicate owning issue | Amend existing owning issue when appropriate | Skill discovery plus GitHub authentication and label lookup |
| `writing-for-agents` | Project: `.agents/skills/writing-for-agents` | Creating or revising agent-facing Skills, instructions or context pointers | Read Skill; identify existing document owner | Prune duplication, disclose branch-specific detail and sharpen observable completion | Bounded instruction/Skill changes | User-facing copy, deleting safety boundaries, asserted savings without measurement | Read canonical file directly when not discovered | Fresh-client canonical read plus trigger/bypass smoke |
| `grill-with-docs` | Project: `.agents/skills/grill-with-docs` | A requested design contains unresolved material choices, or user requests design stress-testing | Establish facts and existing authority first | Batch independent decisions with recommendations; reconcile resolved terms through domain-modeling | Decisions recorded at existing owners, with only real blockers returned to user | Settled decisions, factual lookups, deterministic small fixes, interview as substitute for implementation | Direct Skill file; ask only unresolved tradeoffs | Ambiguous-design activation and settled-fix bypass |
| `domain-modeling` | Project: `.agents/skills/domain-modeling` | Adding/changing a domain concept or resolving conflicting terminology/invariants | Relevant DOCUMENTATION owner and current decision known | Probe boundary scenarios, compare code and contract, update the single existing owner | Precise terms and reconciled decisions | Parallel glossary/ADR/spec authority or a new document for every decision | Existing architecture/UI/protocol owner | Domain-change activation and vocabulary-lookup bypass |
| `diagnosing-bugs` | Project: `.agents/skills/diagnosing-bugs` | A bug, failed operation or performance regression is reported | Exact symptom, observed evidence and authorized verification scope | Build the smallest discriminating feedback loop, probe cause, fix and smoke original path | Evidence-backed diagnosis/fix with honest runtime limits | Broad suite/device expansion, failure dismissal, speculative fallback, secret capture | Existing evidence analysis; request only the genuinely missing prerequisite | Bug-path activation with authorization-boundary scenario |
| `code-review` | Project: `.agents/skills/code-review` | Requested source review, lifecycle/downstream risk during implementation, or an authorized packet's final source-review step | Pin actual source scope and governing contract/spec | Independent Standards/Spec passes under G4; native dispatch follows its existing owner | Separate evidence-backed findings and missing proof | Full UI/security approval, duplicate lint, review-triggered edits or external effects | Sequential labelled passes when independent workers unavailable | Dirty-worktree, early-consumer-risk and superseded-issue review scenarios |
| `retro` | Project: `.agents/skills/retro` | Explicit version completion, release wrap-up, or user-requested retrospective | Identify component/version/input and existing report; load available receipts only | Compare intended/observed outcome, diagnose process causes, revisit earlier actions | One ignored version report with evidence, action owners, status and verification | Per-fix ritual, changelog paraphrase, rerunning gates, automatic process changes or release approval | Partial report naming missing evidence; never fabricate history | Version-closeout activation, repeated-closeout deduplication and ordinary-fix bypass |

### Project engineering Skill lifecycle

These six model-invocable project adaptations are opt-in assistant tooling, installed once under `.agents/skills`; upstream revision, retained MIT notice and adaptation scope live in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md#optional-assistant-skills). They contain no runtime hooks. Read only the matching Skill and its required branch, not the entire pack. The `grill-with-docs` adaptation includes the interview primitive, so a separate `grilling` Skill is unnecessary.

Within this configured workflow, matching triggers above apply without the maintainer typing a slash command. Clarification happens before the dependent implementation; settled choices proceed directly. Domain-modeling owns decision reconciliation, diagnosing-bugs owns debugging discipline, and code-review owns the final source review, while existing Android evidence and human approval owners remain unchanged. A reviewer already producing both axes can satisfy the source-review step; do not start a duplicate review merely because the Skill was installed.

Version completion/release wrap-up triggers `retro` once for the identified component/version/input. It updates `.local/retrospectives/<component>-<version>.md`, checks prior actions, and records evidence-backed causes plus proposed improvements. Ordinary fixes, builds and candidate updates do not trigger a version retrospective. Reopening the same closeout updates only new evidence; it does not re-run verification or invent another release gate. Proposed improvements require their own authorization before changing tools, tests or contracts.

Installation uses pinned documentation files, not upstream installer execution. Updates preserve project adaptations: compare the new upstream revision, review changed permissions/triggers, merge deliberately, refresh provenance, then run repository governance/licensing checks and a trigger/bypass smoke. Do not bulk-update these directories from an upstream installer or create provider-specific copies.

OMP's current conversation retains its startup registry; direct-file reads work immediately, but native `skill://` discovery requires a new/reset session. Fresh-client discovery and scenario smoke establish only the observed client/model behavior, not universal compliance or measured token savings. This addition does not alter the context-router algorithm or its separate adoption benchmark.

## MCP ownership

The user OMP configuration owns shared MCP definitions. Project documentation records intended dispatch, not private endpoints or credentials.

| Server | Owner/state | Trigger | Preconditions | Method | Output | Do not use | Fallback | Health check |
|---|---|---|---|---|---|---|---|---|
| `context7` | OMP-owned, enabled | Current third-party library API, version behavior, migration or code examples when repository/known official docs do not answer | Library/product identity known; repository and known URL owners exhausted | Resolve the library ID, then query only the required current docs | Library documentation fact with library identity | Android platform docs, known URLs, general web research or repository search | Official known URL via `read`, otherwise `web_search` | Resolve one public library ID, then query one harmless topic |
| `uiautomator2` | OMP-owned, enabled | Android CLI cannot perform required input/system-UI interaction, or its hierarchy capability failed once while device remains healthy | Read mounted tool docs; establish Android CLI limitation; initialize the selected device; preserve authorization/data boundaries | Invoke only the missing operation, then disconnect/release | Input result, system-UI result or one fallback hierarchy | Duplicate Android CLI PNG/layout evidence, routine app control, unauthorized clear/install or private UI capture | Bounded `adb` only when both higher-level owners lack the capability | Read-only device list |
| `node_repl` | Provider-internal, disabled in OMP | Never in OMP | None | Do not invoke | None | Importing provider-native browser-pipe state | Owning provider only | Confirm absent/disabled only during tooling maintenance |
| `websearch` | Provider duplicate, disabled in OMP | Never in OMP | None | Do not invoke | None | Duplicating OMP `web_search` | OMP `web_search` | Confirm absent/disabled only during tooling maintenance |
| `grep_app` | Provider duplicate, disabled in OMP | Never in OMP | None | Do not invoke | None | Duplicating OMP `grep` | OMP `grep` | Confirm absent/disabled only during tooling maintenance |

Never copy a provider configuration wholesale. It may mix model credentials, environment values, private endpoints, and native-pipe state with MCP definitions. Shared secrets use environment-variable indirection or OMP-managed authentication storage.

## Ambiguity and exclusion examples

| Request | Correct dispatch | Explicit exclusion |
|---|---|---|
| “Where is this symbol used?” | LSP references | Regex search unless no language server supports the file type |
| “What does this known documentation URL say?” | `read` URL | `web_search` and browser |
| “What is the current kotlinx.coroutines API?” | Context7 | General web search as first choice |
| “Check Android's official edge-to-edge guidance” | `android-cli` docs | Context7 |
| “Capture this Android screen” | Android CLI | Desktop `screenshot` Skill and duplicate UIAutomator2 capture |
| “Tap a permission dialog Android CLI cannot reach” | UIAutomator2 after Android CLI limitation is established | Reinstalling/clearing the app |
| “Review this PR for correctness” | `code-review`, with independent Standards/Spec review | `smell-check` or treating source review as runtime/UI approval |
| “Scan this directory for maintainability smells” | `smell-check` | Generic PR review |
| “Record this decided multi-module feature for later” | `to-spec` | A new issue for a one-line correction or unresolved design |
| “Implement this current feature now” | Owning implementation workflow | `to-spec` as a substitute for implementation |
| “Which of these materially different storage contracts should we adopt?” | `ask` after repository evidence is exhausted | Asking for a file/tool-provided fact or avoiding a safe conventional default |
| “Parallelize these three independent implementation slices” | `task` with one shared contract and non-overlapping ownership | A plain parallel tool batch or generic planning subagent |
| “Run these independent read-only checks together” | `multi_tool_use.parallel` | Subagents or parallel calls with order/shared-state dependencies |
| “Rename this exported symbol across the project” | LSP rename | `ast_edit` or manual text replacement |
| “Apply this repeated syntax transformation across these files” | `ast_edit`, then explicitly resolve/reject | One-off anchored edit or LSP-supported symbol rename |
| “Inspect the value at the crash breakpoint” | `debug` | Adding logs or using shell debugger commands as a substitute |
| “Remember this reconciled design decision next session” | Mnemopi `retain` after repository authority is updated | Raw prompts, transient task state or authorization grants |
| “Generate or edit this illustration” | `image_gen` | Desktop/Android/browser screenshot capture or runtime evidence |

## Discovery and health checks

For integration maintenance only, select the read-only discovery command for the client actually installed. The examples below are alternatives, not a checklist requiring all clients on one workstation. Do not print credentials or raw provider configuration:

```text
npx skills list -g
claude plugin list
claude mcp list
codex mcp list
opencode mcp list
omp config get skills.enableAgentsUser
omp config get skills.enableAgentsProject
omp config get skills.enableClaudeUser
omp config get skills.enableCodexUser
```

After restarting OMP, read each required `skill://` entry and run only the MCP's non-destructive health check. A missing Skill is a startup/discovery defect first. A disconnected MCP is diagnosed at its owning configuration and transport before any duplicate server is added.

## Change procedure

1. Classify the resource as instruction, Skill, MCP, native tool, provider-internal server, or local evidence.
2. Identify its single owner and overlap with every existing registered resource.
3. Read the complete Skill/server definition and review provenance, maintenance, license, permissions, secrets, and destructive capabilities.
4. Define Trigger, Preconditions, Method, Output, Scope, Completion, Do not use, Fallback, and Health check before installation or enablement.
5. Put user Skills in `~/.agents/skills`; put project Skills in `.agents/skills`; generate provider links instead of copies.
6. Store shared MCP definitions/deny policy with the selected client's owner; OMP uses `~/.omp/agent/mcp.json`. Keep provider-native runtime servers with their provider and never require another contributor to copy private configuration.
7. Update this registry, affected instructions, and executable governance tests in the same change.
8. Restart the owning client, validate discovery with non-destructive checks, then remove obsolete copies/settings.

CI validates versioned project Skills and documentation drift only. It must never inspect a contributor's home directory or require user-scoped Skills/MCP servers.
