<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# ADR 0018: Android Keystore AES-GCM source credential partitions

- Status: Accepted
- Date: 2026-08-08

## Problem

The source transport needs durable per-source HTTP session state after a user-mediated login. It must not expose cookies to extension code, inherit Hikari cookies, place secrets in normal backup/export paths, or rely on a global WebView cookie store.

## Decision

`core/security` owns a single Android Keystore AES-256-GCM master key with alias `org.tsuyomi.android.source-credentials.v1`. The key is generated in AndroidKeyStore, uses `AES/GCM/NoPadding`, has randomized 96-bit IVs, is not exportable, and does not require per-use device authentication. Per-use authentication is rejected because a direct source retry must not unexpectedly block behind a biometric/lock prompt; the device's encryption and app sandbox remain the baseline protection.

Each encrypted source credential record is bound by AES-GCM additional authenticated data to the format version, source/extension identity, and exact declared HTTPS origin. It stores only schema version, key version, random IV, ciphertext, and nonsecret bookkeeping. Cookie pairs, tokens, usernames, raw request headers, plaintext diagnostics, and secret query values never enter Room search/index columns, DataStore, logs, transfer files, Hikari imports, crash reports, or Android backup.

Credential rotation creates a new versioned Keystore alias, decrypts and re-encrypts each accessible record transactionally, then retires the predecessor after a successful audit. The host may rotate eagerly during a foreground maintenance operation or lazily on first access; it never keeps two plaintext copies. A missing, invalidated, or permanently inaccessible key invalidates only affected credential records, clears the source session, and asks the user to log in again. Ciphertext restoration without the original Keystore key is intentionally unrecoverable.

Android automatic backup excludes all credential storage and Keystore key material. `tsuyomi-transfer` excludes every credential. Future explicit native backup may include only a separately user-authorized, password-encrypted credential export, behind a new ADR and protocol; it is not part of v1.

### Authenticated handover and ownership envelopes

The credential store is the sole owner of one Keystore AEAD-authenticated handover record per source. Bind source, publisher, private partition, state, and active and pending generations. A generation identifies authenticated credentials or explicit absence for every declared origin. Before accepting an interactive handover's new credentials, persist old active-access retirement across those origins and fence all captured operations. No per-origin record, memo or missing `.owner` can substitute for that decision or restore a retired owner. Stage and authenticate the entire new generation before admission; crash recovery completes the authenticated generation or requires a fresh handover, never mixing generations. [SOURCES](../architecture/SOURCES.md#account-handover-and-source-admission) owns the state admission rules and the narrow UID verification channel.

An empty root-path Cookie capture at one or all declared origins, or inability to collect complete metadata, is not proof of whole-source logout. Without independent trusted logout evidence, retire dependent access into re-verification while retaining the isolated records. Explicit host clear can retire access; neither clear nor incomplete capture confers authority on another account. The handover record and associated ownership envelopes are not portable backup/Transfer credentials or account claims.

Read old `.owner` envelopes using the full legacy AAD, `partition.aad() + "durable-owner:$custody".encodeToByteArray()`, with the authenticated credential custody. Dispatch by envelope version, authenticate and validate the stored publisher and ownership, then atomically replace with the v2 ownership envelope bound to source, exact declared origin, publisher and authenticated custody. A requested publisher mismatch is not corruption: refuse access without deleting an otherwise valid old envelope. This is distinct from the v2 credential cache-partition record in [ADR 0019](0019-stable-credential-bound-cache-partitions.md). From the first Room v21 or new ownership-envelope write, recovery is forward-only; installing an old APK against upgraded data is unsupported. [ADR 0006](0006-signed-extension-distribution.md) governs pre-commit installer rollback, not data downgrade.

## Rejected alternatives

- Plaintext cookie header in DataStore/Room: rejected because database/files/logs can leak credentials.
- Android WebView `CookieManager` as durable source storage: rejected because it is process-global and not per-source.
- `EncryptedSharedPreferences`: rejected because it is not a sufficient source partition/cache abstraction for the required record lifecycle.
- Require user authentication for each decrypt: rejected because it impairs ordinary reading/source retry without materially improving the app's local-first threat model.
- Migrate Hikari cookies: rejected by ADR 0008 and because their origin/consent/lifecycle cannot be validated.

## Verification

- Unit tests cover AAD binding, IV uniqueness, record/source/origin swap rejection, rotation, partial rotation recovery, and redacted failures.
- Instrumented tests cover keystore invalidation behavior, lock/unlock continuity, app data clear, backup exclusion, uninstall/reinstall, source uninstall, and no plaintext in Room/DataStore/log fixtures.
- A controlled WebView test confirms only declared-origin request cookies from user-approved or ADR 0017 foreground automatic-renewal completion are admitted to the partition and that clear/flush runs on every terminal path.
- Exercise interrupted multi-origin staging, restart with obsolete generations, and successful UID verification followed by a stale callback after another handover. Check empty-root/non-logout and re-verification without replay, plus old `.owner` full-AAD read, upgrade and non-destructive wrong-publisher lookup. These are required checks, not executed evidence.
