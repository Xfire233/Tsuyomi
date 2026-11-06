<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Historical RC2.1 convergence record

Status: **HISTORY / PROVENANCE ONLY.** Extracted from [UI Constitution §18](../UI_CONSTITUTION.md#18-historical-rc21-convergence-record). The receipt table and dated implementation provenance below are preserved as recorded; their direction and proof columns are historical statements, not current requirements or human approval. Current product behavior remains owned by the active UI Constitution and production Review Graph evidence, including all later supersessions.

| Item | RC2.1 status | Historical direction retained in production | Required proof |
|---|---|---|---|
| Q1 Standard motion | Converged | Restrained functional M3 motion ≤250ms; E-ink/reduced immediate | 30/60fps cancellation and reduced-motion evidence |
| Q2 Library row | RC2 rejected | Separated identity/byline/progress/state slots; compact 48–56dp M3-backed container; no Library tag/source | Dense-cover vs compact-text geometry, fontScale and long-title evidence |
| Q3 Library grid | User selected default; RC2 geometry rejected | Fixed three-column regular-phone grid in both profiles; fixed equal card heights; full-size long-title fallback; double-compact only may use two columns | Standard/E-ink fixed-grid and absent-cover stress boards |
| Q4 empty state | User selected emoticon; evidence invalid | Restrained monochrome emoticon + real reason/recovery action | Nonblank empty-state boards; scenario explanation remains outside the PNG |
| Q5 selection entry | Superseded by the high-frequency Library selection decision | Semantic long-press enters SelectionAppBar immediately and selects the pressed book/folder; no explicit AppBar entry and no intermediate item menu; Material press feedback plus explicit check glyph/high-contrast selected container | List/grid Standard/E-ink selection evidence; TalkBack/keyboard semantic LongClick evidence |
| Q6 Reader navigation | Visual approval deferred after RC2.1-3 rejection | Center-tap chrome + direct rail remain architectural; seek-preview presentation is not approved by current emulator evidence | Physical-device hold/update/cancel/release/return-origin evidence only |
| Q7 source identity | Converged | No duplicate label; compact mark only where disambiguation remains | Invalid/missing fallback and E-ink monochrome evidence |
| Q8 Reader settings | Superseded by B041-H after RC2.1-3 reconciliation | Standard retains the partial/full M3 sheet and its compact first viewport. E-ink instead uses one opaque full-screen AppBar route containing every `排版 / 页面 / 导航 / 设备` control; wide uses two balanced columns and compact stacks the same sections. | Standard sheet anchors/dismiss plus E-ink wide/compact complete-page inventory, safe area, Back, focus and fontScale |
| A creation action | Reconciled by B4-A | Library AppBar `+` is the only creation entry; no final-page card or creation FAB | Named AppBar task screenshots |
| B item action | User selected swipe | Visible trailing/overflow remains; Standard-only swipe shortcut | Alignment, cancel and TalkBack equivalent |
| C modal container | Converged | Standard real M3 bottom sheet; E-ink full-window opaque | Safe area, focus, Back and fontScale 2.0 |

These rows are implementation inputs, not human approval. The user abandoned further Standard Atlas review and explicitly authorized Phase 4A production implementation on 2026-08-29; production verification now owns correction and acceptance.
