<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# ADR 0019: Stable credential-bound cache partitions

- Status: Accepted
- Date: 2026-09-18

## Problem

ADR 0018 holds source credentials in one encrypted record per source/origin partition and exposes a
non-secret revision so credential-bound caches can be scoped to the credentials they were fetched
with. That revision was derived from the whole encrypted record, which contains the random
initialisation vector of the write. Any write therefore produced a different revision, including a
write that stored byte-identical cookies.

The verified browser transport rewrites the captured cookie jar after it fetches a page. On a network
that answers direct HTTP with a challenge, that transport is the only path that returns content, so
credentials were rewritten constantly and each rewrite orphaned every cached page: the network cache
could be written but was never reachable again, and content that had already been fetched had to be
fetched again. Deriving the revision from the ciphertext also coupled a cache identity to an
encryption artifact rather than to the credential identity that actually matters.

## Constraints

- Live revision and durable partition ID must not reveal Cookie bytes or values. The partition ID
  stays bound to the authenticated record so tampering cannot redirect cache lookup.
- An existing record written by an earlier version must remain readable, and an upgrade to the new
  layout must not require the user to sign in again.
- Isolation between identities must be preserved: a different login must not observe the previous
  login's credential-bound cache.

## Decision

The credential record gains schema version 2, which carries a random cache partition identifier as a
plaintext field of the record. The identifier is bound into the AEAD associated data alongside the
existing schema version, key version, source ID and origin, so it cannot be altered without failing
authentication.

- A same-session write reuses the authenticated partition ID, including normal owned Cookie/UA
  evolution and admitted automatic renewal. A record without an authenticated v2 ID receives one
  on upgrade. Renewing private access must not reuse a retired login's private owner. For a source
  without a stable UID, an interactive login without provable continuity is such a renewal.
- A schema v1 credential record stays readable under its historical cache identity until the next
  write upgrades it. The v2 ID is a cache key, not the live revision. Use the complete encrypted
  record fingerprint for live change detection; it is not independent authentication or identity.

## Consequences

Keep the existing `source-owner-v1` durable owner: source + publisher + proven website UID, or
source + publisher + the current host-owned private partition. It is not an encrypted-record
fingerprint, package digest, grant, Cookie value, nickname or route/request generation. Compatible
offline data survives normal same-session refresh, but cache continuity never defeats live fences.

Only the credential store's [handover state](../architecture/SOURCES.md#account-handover-and-source-admission)
can select the active owner. A stable-UID switch may select only the verified UID's partition and
requires a complete same-owner sync before the mirror is current. Equal Cookies, nicknames or
favorite lists cannot merge an unproved new login into a retained owner. Unverified or retired
owners stay isolated; neither old private fallback nor a native cache hit proves account continuity.

Only same-identity promotion or committed explicit signer transfer can migrate proven owner data.
Migrate compatible actual normalized/Home/forum/media bytes and all relevant readers, preserve
provenance, and leave unknown or conflicting records isolated. Interactive switching must never
give the new UID an alias to the retired private owner's cache. Neither promotion nor transfer
revives an old lease or authorizes execution/write. [ADR 0018](0018-keystore-aead-source-credentials.md)
owns credential recovery; [ADR 0006](0006-signed-extension-distribution.md) owns signer-transfer commit.
