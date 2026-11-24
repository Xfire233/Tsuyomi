<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Tsuyomi 质量门禁

## 原则

Gate 是进入下一阶段或合并/发布的判定点，不是工作范围或完成百分比。每个 gate 必须有明确入口条件、判定主体和 `pass` / `fail`（或 `authorize` / `block`）结果；设计批准、代码审阅和验证证据必须绑定同一 Git 输入，输入变化后受影响批准自动失效。

问题按 owning observable claim 关闭：修复实际源头，在最低既有可观察 seam 复用或更新受影响回归/证据，记录结果、限制与回退边界。已有防线足够时不另造测试、规则或提交仪式；新增长期规则只进入已有责任文档。Finding 严重度、Phase evidence、受保护检查和人工批准要求仍有效，未完成项不得伪装关闭。
普通贡献者的参与方式与项目强制要求见 [`CONTRIBUTING.md`](../../CONTRIBUTING.md)；本文件定义项目 gate，不要求特定 agent 名称、私有记忆服务或个人工作站配置。

## 命名与统一 Change Packet

本文件的固定生命周期使用 `G0–G7`；Android UI 审阅过程使用 `UI-R0–UI-R4.1`；产品工作范围使用 `P1–P4`/`P4A–P4C`；Review Graph 节点写为 `RG-L01`、`RG-B03` 等。历史文件名和 schema 可保留旧名，但当前决策不得只写无命名空间的 `R1` 或 `Gate 4`。

需要计划或跨边界审阅的变更复用同一个 Change Packet，不为计划、设计、技术审阅或 PR 另造互不兼容的格式。常规、已定、低风险修复按 G0 使用简短范围与结果摘要，不强制填写完整计划包：

```text
Change identity and immutable baseline/input
Goal and non-goals
Affected contracts, components and callers
State transitions, failure recovery and cancellation
Security, privacy, persistence and migration
UI/profile applicability
Verification matrix and evidence owners
Rollback boundary and revert order
Plan summary and independent review findings, when required by the affected contract
Implementation/merge authorization result
```

字段可以嵌入 Phase 文档、PR 描述或已有版本化计划；不得再建立一份复制当前状态的新总流程文档。复用该包维护一份简洁、原位替换的当前摘要：候选输入、授权范围、已观察结果、当前 blocker 和下一步；历史回执归档作证据，不作为并行的实时指令。

## 每个 Phase 的固定治理流程

### G0. Plan and execution authorization

先按实际受影响边界判断风险，而不按文件数或修改行数。常规、已定、低风险修复只记录目标/范围、实际终点、必要定向回归和一个结果摘要；复用已接受的 contract 与现有实施授权，不强制版本化计划包、独立计划审阅、固定双代理或全图 UI-R1。Documentation/workflow-only 变更同样按实际影响选择审阅范围，不继承 Android 构建/设备任务。

新增或改变协议/凭据/持久化/并发与取消等核心边界、实质架构或未定验收决策时，才使用适用的完整计划：目标/非目标、端到端与失败路径、组件和迁移、UI 影响、风险、验收矩阵、回退边界。新增可见 UI、material reshape 或未定设计按 G2 处理；技术风险按 G4 处理，不按角色数增加固定陪跑轮次。该分类不能绕过既有 Phase 的明确实施前提或人工授权。

开始实现前须有该项目实际要求的审阅和实施授权；只有范围扩大、新 UI 或新风险使既有决定不再覆盖时，才重审受影响部分。G5 单独拥有本地执行授权；实施授权不取代受保护检查或用户合并确认。

### G1. Scope

在实现前记录：

- 用户可观察目标、非目标和首个端到端路径；
- 受影响组件、协议版本、模块和数据迁移；
- persisted/effective/capability 状态；
- 安全、隐私、E-ink、无障碍、离线和失败边界；
- 回退时允许丢弃和必须保留的数据。
- Android UI/交互改动按 G5 Tier 2 选择受影响节点和证据；已知 owner 的低风险小修复可直接引用相关节点/状态，不强制全图 UI-R1。`.agents/skills/tsuyomi-android-review/SKILL.md` 提供匹配分支的可选操作指南，不是前置工具；影响报告不授予执行或人工批准。
- Every explicit user design correction or supersession is reconciled into the owning active contract in the same work session, then propagated to the affected Review Graph obligation and highest observable regression seam. Chat, private memory, issue drafts, prototype comments and screenshots are not sufficient standalone persistence. Optional continuity practices are described in [`DESIGN_MEMORY_WORKFLOW.md`](DESIGN_MEMORY_WORKFLOW.md).

### G2. Design

G2 按实际设计变更适用，不因非平凡工作自动触发。Workflow-only／无产品设计变更不创建 G2 设计包。Settled known-owner 小修复复用已接受的受影响设计与 authority，不新增不相关的完整设计包、创意方向或 UI/UX 准入轮次；适用的 contract、evidence、Android/API、accessibility 和人工批准义务仍保留。

新建可见 UI、material reshape 或尚未解决的设计决策使用下面的完整适用设计包与独立批准。既有 Phase／人工批准要求和不可变输入绑定不被绕过；G5 仍单独拥有执行授权，设计需求不授予额外测试／设备权限。

设计包必须包含：

- 信息架构、状态转换和错误恢复；
- `docs/design/OPTION_APPLICABILITY.md` 的逐项可见性判定；
- standard/E-ink 共用业务树及差异所有权；
- API 下界、窗口断点、横竖屏、分屏、`fontScale = 2.0`、TalkBack、键盘/DPAD；
- 协议、安全、持久化、迁移和兼容性；
- 可执行验证矩阵，不只列 screenshot。

设计产出必须经过独立 UI/UX 评审。结论仅允许 `approve`、`approve with changes`、`reject`；只有绑定目标 Git 输入和证据摘要的 `approve` 才准入实现。审阅可由具备相应职责的人员完成，不依赖特定助手名称或工具。

### G3. Implementation

- 决策放在拥有它的最低公共层，禁止在多个 screen 复制推导。
- 修复根因；禁止 lint suppression、baseline、特殊输入分支或兼容 shim 代替迁移。
- 每个可见控件必须有真实 handler、持久反馈和失败恢复。
- clean cutover：迁移所有调用者并删除旧路径、重复实现和失效文档。
- 新依赖必须同时更新 version/lock、verification metadata、第三方声明和许可证。
- 在 affected original tests/production seam 保护 owning observable claim；先检查已有回归与证据覆盖，再决定必要更新，不为每次修复自动增加测试类、fixture、golden 或独立验收轮次。

### G4. Independent technical review

核心跨协议/凭据/持久化/并发等边界的变更，在完整候选输入上做一次独立技术评审；常规已定低风险修复不因此自动增加独立审阅轮次，明确请求的审阅及 PR/Phase 要求仍适用。独立指审阅者未实现被审候选，不是固定两个代理；一位具备相应能力的独立审阅者可以分别标注 **Standards**（现行工程约束）与 **Spec**（最新要求及 owning contract）结论。按实际影响检查：

- 正确性、生命周期、并发/取消、资源与分配；
- 状态所有权和模块依赖；
- API 29、进程重建、持久化和安全边界；
- 适用性、无障碍、E-ink、窗口矩阵；
- 测试是否保护用户可观察契约；
- 是否存在文档、代码、fixture、golden 或协议漂移。

从受影响调用链追踪完整 operation lifetime，而不只看修改行：readiness 判定及其真实消费者、每个 suspension 后回到 Main 的消费者、取消/retirement 与已 admitted completion 的归属、一次性 intent 的消费时点、实际存储 key 及读写/恢复路径。涉及 fixture/呈现时核对确定性的 immutable input，并区分 mounted/displayed/raw observable 与 retained/decorated 状态；局部值正确不证明下游可见结果正确。复用受影响 original tests 和 production seam 评估覆盖，不新建第二套审阅模板或验证产品。

在实现中发现具体生命周期或下游风险时，先做对应的有界 source review，再继续依赖它的宽范围验证；这不新增固定预审轮次，最终需要独立评审时仍覆盖完整候选输入。Source review 是只读推理，不计作编译、runtime 或人工批准。

每个 finding 必须指出具体可达失效路径、严重度、primary evidence、违反的约束/验收项及有界源头修复；证据不足时标注假设与真正缺失的观察，不以索要更大证明包代替论证。记录关闭时的候选输入及适用验证；未获准提交的 worktree 用固定 snapshot/diff 标识，不为关闭 finding 自动创建提交。修复后仅复核受影响 findings、调用者及新风险；不受影响的结论复用并说明依据，不机械重跑完整双轴审阅。候选发生实质新变化时重新覆盖该变化，不把“一次”当作永久免审。公开仓库只保留适合长期维护的结论和规则，不提交本地会话、提示词或私有审阅转录。

### G4.5. PR admission and merge authorization

PR admission 的独立技术评审必须覆盖当前 PR head；可复用绑定相同候选内容的 G4 结论，不因创建 PR 再审相同字节。最终功能变更后只重审受影响部分及新风险，新 finding 按严重度关闭；head 变化使受影响结论失效。所有 required checks 成功后仍必须等待用户人工确认才可合并。设计/技术审阅结论、CI success 和实施授权都不等同于 GitHub review 或合并许可。

合并操作先记录最新 PR head、目标 base 与对应 PR CI run；确认五项 required checks 在当前候选输入上全部成功，并核对 planner 选中的关键步骤确实执行。没有受影响任务的检查只能记录为 planner no-op，不能称为测试执行通过。常规使用 `gh pr merge <PR> --squash --match-head-commit <verified-head>`，由 strict branch protection 拒绝过期 base 或未完成检查；不得常规使用 `--admin`、自动合并或放宽保护。管理员例外必须有当前用户的单独明确授权，不能沿用历史例外。

合并后读取 PR 的 `MERGED` 回执、merge commit 和远端 `main`，分别汇报“PR 准入通过”“已合并”和“主分支健康检查状态”，每项附对应 SHA/run。Squash 产生的新 SHA 不等于 PR 未经验证；主分支健康检查也不能冒充合并前准入或 Phase 关闭结论。

### G5. Verification

验证分三层，按 G0 风险分支复用现有 Change Packet 或简短范围/结果摘要、Git 边界和 affected-path 计划；Android Studio/Android CLI 只缩短反馈，不建立第二套 proof system。

每个实际受影响端到端路径保留一份简洁证据摘要，引用现有测试输出、必要终点图及适用的不可变 source/artifact 输入、原始入口/命令、结果与限制。设备身份/安装 APK 仅适用于实际设备证据；process identity/context、精确顺序和 fixture identity 按 owning claim 或 admission 的真实依赖记录，不为每个键、焦点或内部步骤新建回执文件。常规修复不做无关全库哈希；具体存储/数据丢失问题只核对受影响数据，真正全局故障才可能需要全库完整性检查并受执行授权约束。

Source review、compile、isolated test、多个独立运行的 retained union、原始 same-process/order、production runtime、human approval、merge 和 publication 是不同结论，不能互相替代或凭较多局部 pass 自动升级。保留/装饰后的汇总也不能冒充原始 mounted/displayed/raw 观察。只有 owning claim 和获准 admission 要求原始 same-process/order 时才执行该上下文；focused pass 或独立分段并集不能替代它。可复用仍适用于当前输入和上下文的已有证据，避免为同一 claim 制作第二套产品/runner/helper；helper 调查不是新增 release prerequisite。

#### Assistant local execution authorization

For configured assistant execution, the maintainer's latest explicit direction takes precedence over automatic scope selected by a planner, `UI-R1`, profile policy, resource mode or inherited workflow. This section owns local execution authorization; it does not waive Phase, contract, CI or human approval requirements. Repository instructions and client hooks are not a runtime sandbox for direct shell/eval/subprocess access; report only enforcement actually provided by the active mechanism.

- Default to `LOW` and the smallest changed/directly coupled proof at the existing production seam; when device evidence is needed, use the actual production app and one explicitly designated AVD. Docs/workflow-only or plugin-only work does not inherit Android suites, production builds or device operations.
- Before execution, record one concise changed-path → observable claim/actual endpoint → lowest existing evidence seam/command mapping in the existing summary, with the reason for any direct coupling. Reuse shared immutable inputs and command/result receipts instead of per-symbol, per-key or per-focus files. Add original process/order facts only where the claim depends on them; for device evidence record source/build, installed APK SHA-256, bound AVD name/serial/profile, ownership and preserved state. Record observed results, limits and remaining CI/human obligations there; omit inapplicable runtime/device fields rather than provisioning them. This is a scope boundary, not a mandatory full G0 plan packet.
- Obtain direct maintainer confirmation before adding/extending tests or expanding execution to an adjacent sequence, broader class/module/suite or profile/matrix, or creating an additional differently numbered AVD beyond the designated existing device. Test existence, a selected node/profile or cold-start/full-restoration selection is never that authorization. Choosing `HIGH` for the same checks is a resource decision, not a new permission request or automatic admission gate. Starting an existing designated AVD, installing on its working app and checking the result do not each need confirmation. An explicit continuous grant covers ordinary corrected in-scope attempts and the corresponding changed candidate; tool/command correction or an in-scope failure does not expire it. Changed inputs still require applicable evidence and affected approvals to be renewed. Ask only at a genuine scope expansion, a consumed explicitly one-shot authorization or a new side effect outside the grant; preserve frozen-human and device-ownership boundaries below.
- Required evidence outside the authorized local scope remains `PENDING`, not passed or silently waived. Apply the Constitution's current E-ink pause and major-UI trigger before functional evidence selection; historical initial-restoration authorization is not an execution exception. Retained complete graph/state/device/physical-human restoration exits are deferred and unpassed, not prerequisites for separately authorized Standard/local-reading execution. Targeted local success cannot close full restoration, physical-panel quality or a Phase gate. Only genuinely inapplicable incremental evidence under its owning contract/policy may be recorded as not required; this never passes retained acceptance/readiness exits.
- Record preexisting AVDs and ownership before device work; report unexpected extra devices. Do not stop/delete another owner's AVD without owner confirmation. Preserve persistent/canonical APK signing, app data, display state and dedicated-account sessions. Routine in-scope deployment to the designated working AVD is permitted without per-install approval; once a candidate is frozen for human review, do not replace its APK or mutate its state until that review boundary is explicitly lifted.
- Every authorized task-owned temporary AVD must be stopped **and deleted** on success, failure or cancellation; record cleanup outcomes and any blocker. A pending human review is not permission to retain a temporary automation AVD. Any retained review candidate needs explicit ownership/designation, not silent promotion of a disposable device.
- Human handoff has exactly one unambiguous, explicitly designated retained target with the exact installed APK SHA-256, source/build identity, device/profile, route/state and reusable dedicated test session. Freeze automation/input and background state changes on that target; do not replace its APK or clear data during review. Human approval remains explicit, artifact-bound and recorded in the owning gate/checkpoint, never created by an agent report or local handoff.

#### Tier 1 — Fast edit loop

- Android Studio editor/gutter、Compose Preview、Live Edit/Apply Changes、Layout Inspector 和针对性 debugger 只回答当前编辑问题，不形成 gate evidence。诊断先复用现有已脱敏阶段日志（source read 见 SOURCES 的 diagnostics owner）；只有普通诊断无法回答具体运行时状态问题时才使用 targeted debugger，不默认 JDI 反射/暂停协程。受 debugger 暂停干扰的时延不是性能证据。
- 使用已签入的 `.run/` Gradle configuration 或 Gradle tool window 的精确 module task；Gradle Wrapper 仍拥有 compiler/lint/test 结论。
- 不运行全项目 model discovery、全 Android suite、AVD 重建或重复截图。

#### Tier 2 — Affected-change proof

1. 已定、已知 owner 的低风险 UI 小修复直接在摘要引用受影响 Review Graph 节点/状态及证据 owner，不强制 UI-R1 或全图遍历。共享 UI/跨面变更、影响不明或明确请求 impact report 时，由 `UI-R1` 使用显式 baseline 或正确 Git merge-base 识别 owning nodes、cross-cutting capabilities 和 evidence lanes；保守全图只用于真实全局/未知影响或明确完整审阅，不因普通修复/流程文档变更自动触发。影响选择不是本地执行授权，未执行的必需证据仍为 `PENDING`。
2. `tools/android_ci_plan.py` 将 changed paths 映射为精确 build、lint、JVM、screenshot、instrumentation 与 dependency-lock tasks。已知 module 不得自动扩张到全 Android；未知 Android source 或无有效 Git base 才使用保守全集计划，该 fallback 不授予 assistant 本地全量执行权限。
3. Gradle 一次构建受影响 production target；普通验证和 CI admission 不得使用 `--write-locks`。只有 dependency input 改变时才在独立的本地 maintenance 步骤更新 lock，再以干净 worktree 运行一次普通 strict verification 证明提交结果。CI 直接验证提交中的 lock；先重写 lock 再重复构建既掩盖输入事实，也浪费 admission 时间。
4. 运行实际证明：Bug 的已有失败观察作为基线，修复验证回到原受影响终点，不为确认用户报告而重跑失败；UI 用 production semantics/layout/behavior、受影响 screenshot assertion 和必要 AVD interaction；持久化/安全按实际改变的失败路径覆盖 API 下界、重建、隔离、删除和错误；协议使用受影响 valid/invalid fixtures 与 conformance。帖子读取的终点是正文与相关图片，不是 HTTP200 或 Detail；多个消费端分别覆盖其受影响终点，不设固定一个 E2E 上限，也不以无关证明缺失阻断已完成路径。
5. Runtime change 只在授权 mapping 指定的 AVD 上验证真实 production app，复用当前适用部署/证据，必要的 corrected candidate deployment 仍在持续授权范围内。Android CLI 拥有 delta install、exact activity launch、layout diff 和 PNG；一个 observable claim 只指定一个 evidence owner。截图不替代 gesture/state-transition proof，也不自动增加另一轮测试；冻结 human candidate 的限制不变。

#### Bounded failure escalation

- Before running Gradle or a device Journey, apply the [assistant local authorization boundary](#assistant-local-execution-authorization) and its exact change-to-evidence mapping. A test merely existing in the same class or module never expands scope.
- 选择适合当前主机的资源配置。仓库保留的 `Run-Gradle-High.bat` / `Run-Gradle-Low.bat` 是 Windows 本地包装器，不是跨平台要求；HIGH 使用全部逻辑处理器、Gradle daemon 复用及增量/build/configuration cache 编译，设备 instrumentation 仍串行，同一 checkout 不得并发启动 Gradle。LOW 是不运行本地 CI 的默认模式；资源模式不改变验证授权。普通贡献者可依赖托管 CI，不需配置 OMP 或专用工作站；其他主机可用原生工具执行获准任务，但不宣称与 Windows 环境或性能等价。
- Start at the smallest failing reproduction through the original entrypoint. Classify the blocker at the lowest existing seam as environment, input, fixture, oracle or product; reuse the owning command/test/helper and preserve immutable inputs and raw outputs. A new helper is not a parallel verification product or release prerequisite. Execute an adjacent state sequence only when its direct coupling is demonstrated and that sequence is explicitly authorized; there is no automatic focused → Journey group → full class/suite ladder. A late suite failure returns to the smallest failing seam, not an immediate rerun of the same suite.
- The same failure signature appearing in two independent Journeys suggests inspecting a common helper, lifecycle/synchronization path and state owner; it does not prove a harness cause. Stop broad reruns and discriminate environment/fixture/oracle defects from product defects before repairing the actual blocker. Do not change production behavior merely to make the harness idle, suppress the error or rewrite immutable input/golden to manufacture a pass.
- A focused pass followed by a class-order failure is a context discrepancy to diagnose, not proof of leaked state or permission to widen product scope. Trace readiness, persisted state, cancellation and the original same-process/order consumers. Test-only helper changes require renewed evidence at affected seams and, when already authorized admission requires it, the corresponding original-context gate; an isolated pass or union of retained runs does not close that gate. A broader run outside the grant still needs explicit authorization.
- HIGH planner-selected full local preflight remains available only for a **separately, explicitly authorized admission task** on the named Change Packet. Diagnostic-only authorization does not authorize it; do not infer obligation or permission from UI-R1, impact selection, Phase work or HIGH alone. When full admission is authorized, retain its original command/process/order and corresponding local-first admission for the changed candidate before hosted publication; ordinary in-scope corrections stay within a continuous grant, not a one-attempt limit. Stop a failed dependent sequence, preserve raw failure results and do not dispatch its downstream steps as if prerequisites passed. Diagnose and repair the actual blocker within scope, then renew the affected original-context proof; request only a genuine expansion, consumed explicit one-shot or additional ungranted side effect. LOW wrappers remain bounded interactive development, not local CI. Hosted protected checks and applicable project evidence independently remain required.
- Resolve `activeProfiles` and `deferredProfiles` before selecting evidence. Frozen-profile routine instrumentation/screenshot registration remains disabled/ignored. A direct deferred-profile change uses only its policy-named minimal exception within the authorized mapping; profile restoration needs an explicit policy change and its own execution authorization.
- After the first repeated failure signature, class-order-only failure, environment/tool blocker, or proposed scope expansion, report the completed proof, evidence level/context, current blocker, stopped dependent commands, and next bounded experiment immediately in the current Change Packet summary. Keep raw receipts/history separate from that active snapshot; do not let a long-running gate conceal a switch from product verification to diagnosis or imply admission from a debugging pass.

#### Tier 3 — CI admission

- `.github/workflows/android-quality.yml` 使用同一 planner 选择 bounded production tasks；documentation-only changes 保留 required check job，但跳过 Android 构建与设备任务，明确记为 planner no-op；known module changes 只跑 owning tasks，invalid/missing base 使用 conservative full plan。
- Android 重型验证只由 `pull_request` 和显式 `workflow_dispatch` 触发，不在 `push → main` 后自动重复。所有 PR 均创建两个原名 required Android checks，由 planner 在 job 内选择任务；不得用 workflow-level path filter 令 required check 永久缺席。main 保留 repository/protocol/extension-baseline 轻量健康检查，它们不是新增的合并前审批轮次。手动 Android 复验没有 PR base 时采用现有 conservative full plan；它保留故障调查入口，不作为日常重复验收。
- Actions run-name 明确标识 `PR #N admission`、`main health` 或 `manual verification`，workflow/job 的 required-check 标识保持不变。取消合并后的自动 Android 重跑以 strict required checks、管理员受保护及禁止直接推送 main 为前提；若这些前提改变，先重新评估此策略。
- The hosted Android jobs and separately authorized local Linux parity runs use `bash tools/ci-android.sh build|device [base] [head]`. They share Gradle flags and the API 29 profile. Local Linux device execution uses real KVM with the runner's HIGH mode and Linux CI flags, without setting `GITHUB_ACTIONS`. The required job names, authority and evidence boundaries do not change. Local Linux success is not protected hosted admission.
- Local and hosted API 29 automation use `tools/android_api29.py` and `tools/android_api29_profile.json`; the runner owns a disposable automation-only AVD, never canonical or human-review state. On success, failure or cancellation, stop its emulator and delete its AVD in `finally`; record cleanup failures rather than assume removal. Preserve actual SDK image revision, emulator/WebView versions, fingerprint, display/animation settings and logs. Shared inputs establish configuration parity, not identical host execution. When investigating a host-specific discrepancy, compare those artifacts and report the observed platform; do not assume Windows or require WSL2.
- A CI-only repeated failure must preserve failure-state evidence. Local `tools/android_api29.py` runs require separately explicit admission/diagnostic authorization and `--mode high`; `--mode ci` is reserved for GitHub Actions, and `--mode low` is rejected. HIGH selection alone does not authorize the runner or its new AVD. `--build` includes planner-selected build checks; focused `--task`/`--test-class` runs are diagnostic evidence, not full preflight admission. Compare performance using the same task scope and recorded phase times; a focused test cannot establish a full-gate speedup.
- 每个 PR/ref 只有一个 active `android-quality` run；required build/test/lint/golden job 保留18分钟 hard deadline，API29 instrumentation job 为35分钟，覆盖实际冷precompile与完整串行device matrix（2026-10-05已记录18分钟超时取消）。此执行时限不改变planner任务、断言、profile、required contexts或准入要求。Instrumentation APK 可并行编译，device execution 串行。
- Hosted admission 必须确认目标 head、关键 build/test/instrumentation/package steps 非 `skipped`，并抽查 log 证明命令真实执行。绿色空任务不是证据。
- Gradle Managed Device 仅是 manual/non-required pilot；未证明 device geometry、稳定性、缓存和 evidence equivalence 前，不替代 required API 29 emulator lane。

最低验证类别保持不变，但由 planner 选择对应 tasks：production assemble、affected lint、affected JVM/unit、affected screenshot validation、affected instrumentation，以及 repository policy/REUSE。跨组件 admission 另加 protocol `npm ci && npm test`、extensions build/fixture/package determinism 和根仓库检查。

Android 项目运行期证据按当前 `.agents/skills/tsuyomi-android-review/review-policy.json` 与 owning contract 选择；policy 定义需求，不授予本地执行权限。active 不意味着每次局部修改都新增独立设备轮次。Phase／首次完整恢复要求的每个 profile 独立 API 29 portrait 记录仍须绑定同一目标 head、物理分辨率、density、方向、font scale、用户流结果和截图 SHA-256；横屏、分屏、golden 或单一 AVD 切换 profile 不能冒充该记录。当前最小本地授权未覆盖的必需记录保持 `PENDING`，不能因仅验证一个 AVD 就宣称完整恢复或 Phase 通过。

Disposable CI/migration evidence alone may use wipe data, cold boot or clean install. Persistent candidates retain installed state, app data, signing identity and authorized dedicated-account sessions across automation and human review; never run credential-clearing fixture setup/instrumentation or wipe them. Opt-in fixture-retention flags are diagnostic conveniences, not standalone acceptance obligations. Use the one retained human target and cleanup rules above; no separate fixture walkthrough/visual round or second human candidate is scheduled. The maintainer's restricted candidate/account is not a routine contributor prerequisite, and overlapping iteration does not itself authorize another device or replacement of a daily canonical.

`deferredProfiles`/`FROZEN` profile 在日常 gate 中不构成缺失证据：保留合同、实现、fixture 和 inventory，不新增设计/批准/golden。直接修改时，policy 允许的最小编译、非视觉契约测试和必要启动 smoke 仍受本地授权边界限制；恢复为 active 时完整 retained matrix 和物理设备要求继续有效，未执行则 `PENDING`，不自动获得额外测试／AVD 权限。设备配方见 [`AVD_MATRIX.md`](../verification/AVD_MATRIX.md)。

Required workflow 的 path detection 必须使用仓库根锚点（例如 `git -C "$GITHUB_WORKSPACE"`），不得依赖 job 默认 `working-directory`。

### G6. Evidence

`docs/phases/PHASE_N.md` 必须记录：

- Monorepo baseline tag、组件版本、协议/Host API/manifest 版本；
- 设计和代码评审结论及可公开的 evidence 摘要；
- 精确命令、工具版本、设备/AVD recipe 版本；
- 退出码和不可变产物 SHA-256；
- screenshot/golden diff 结论；
- Phase／首次恢复实际要求的各 profile 独立 portrait AVD 记录：目标 head、物理分辨率、density、方向、profile、font scale、用户流结果和截图 SHA-256；未获准／未执行的必需证据明确 `PENDING`，不得把 targeted local pass 写成完整 profile／Phase pass；
- 每个 deferred profile 的 policy 状态、保留边界和恢复触发条件；
- 已知限制、延期项和回退点。

`build/` 中本地截图只能作为调试证据，不能替代版本化 Phase 记录。

### G7. Retrospective

每个 Phase 结束后更新复盘：问题、根因、源头修复、自动防线、横向/纵向扩展。能复用于未来 Phase 的结论必须进入本文件、架构规则或贡献规则，不能只留在聊天记录。

Design-memory checkpoints are useful continuity aids, not contribution gates: stable decisions enter the owning versioned contract; coherent deferred implementation packages may be published through the repository's `to-spec` workflow when appropriate; private semantic memory and local handoff state never replace public authority or evidence.

### Package-review prevention checklist

The Phase 4B retrospective exposed defects that module-local happy-path checks could not catch. Future cross-boundary packages must apply these rules before final independent technical review:

- Review each operation as a complete state machine: authorization, durable intent, transport acceptance, confirmation, cancellation, process loss, explicit retry and UI presentation. A compound action persists its next stage before the first transport and never repeats a confirmed stage.
- Bind every protected network surface to one exact signed operation context. Listing, target discovery and each mutation are separate capabilities; generic transport and inferred/default target IDs are forbidden.
- Keep user-visible outcomes outside transient controls that dismiss after dispatch. Success, unresolved, partial and failure states remain observable and recoverable after menus, sheets or dialogs close.
- Sparse remote projections merge into richer local metadata; they never replace authoritative local/catalog fields with absent summary values.
- Data migrations never infer consent, authorization or acknowledgement from coincidental data overlap. Security- or privacy-significant receipts require explicit historical evidence; otherwise default to not granted.
- Version exported transfer/protocol documents whenever the accepted field set changes. Current writers emit one strict version; readers may retain explicitly tested strict legacy versions.
- Shared preference stores use owner-key allowlists for reset/delete. Whole-store clearing is prohibited unless that store has exactly one owner and the contract explicitly requires it.
- CI planners accumulate overlapping module ownership, discover every test-bearing module, compare from the merge-base and rebuild changed signed fixtures before dependent instrumentation. CI validates committed dependency locks once and never rewrites them.
- Screenshot registration follows the active review profile policy. Frozen-profile previews and goldens remain retained but are not registered as routine `PreviewTest` evidence, regenerated or counted toward the active gate; repository governance rejects accidental frozen E-ink registration.

## Finding 关闭标准

| 严重度 | 规则 |
|---|---|
| P0/P1 | 阻塞对应 gate；必须修复并重验 |
| P2 | 默认阻塞；只有 Phase 文档记录风险、责任边界和明确不影响下一 admission gate 时才可延期 |
| P3 | 可延期，但必须有 issue/记录；不得伪装为已完成 |

## Phase 2 admission gate（历史条件）

Phase 2 开始前的 admission gate 必须确认 `docs/phases/PHASE_1.md` 全部条目满足，Monorepo 拥有可回退基线、Phase 1 设计和代码评审最终为 `approve`，且 required checks 保护 `main`。这是历史 gate 条件，不是当前新 Phase 的模板。
