// SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
// SPDX-License-Identifier: Apache-2.0

import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import test from 'node:test';
import Ajv2020 from 'ajv/dist/2020.js';
import addFormats from 'ajv-formats';

const load = async (path) => JSON.parse(await readFile(new URL(`../${path}`, import.meta.url)));
function materializeCases(vectors) {
  const byName = new Map(vectors.cases.map((entry) => [entry.name, entry]));
  if (byName.size !== vectors.cases.length) throw new Error('Duplicate fixture case name');
  const chainFor = (entry, visiting = new Set()) => {
    if (visiting.has(entry.name)) throw new Error(`Fixture base cycle at ${entry.name}`);
    if (Object.hasOwn(entry, 'value')) return [entry];
    const base = byName.get(entry.base);
    if (!base) throw new Error(`Unknown fixture base ${entry.base} for ${entry.name}`);
    if (!Array.isArray(entry.changes)) throw new Error(`Invalid fixture changes for ${entry.name}`);
    visiting.add(entry.name);
    const chain = chainFor(base, visiting);
    visiting.delete(entry.name);
    chain.push(entry);
    return chain;
  };
  return { ...vectors, cases: vectors.cases.map((entry) => {
    const chain = chainFor(entry);
    if (chain.length === 1) return entry;
    // Clone the root and all replacements together once; nested child edits cannot mutate a base declaration.
    const { value, changes } = structuredClone({ value: chain[0].value,
      changes: chain.slice(1).flatMap((ancestor) => ancestor.changes.map((change) => ({ ...change, caseName: ancestor.name }))) });
    for (const change of changes) {
      const invalidPath = () => { throw new Error(`Invalid fixture path for ${change.caseName}: ${JSON.stringify(change.path)}`); };
      if (!Array.isArray(change.path) || change.path.length === 0) invalidPath();
      let parent = value;
      let key;
      for (let index = 0; index < change.path.length; index++) {
        const part = change.path[index];
        if (parent === null || typeof parent !== 'object') invalidPath();
        if (Array.isArray(parent)) {
          if (!(typeof part === 'number' || typeof part === 'string' && /^(0|[1-9][0-9]*)$/.test(part))) invalidPath();
          key = Number(part);
          if (!Number.isSafeInteger(key) || key < 0 || key >= parent.length) invalidPath();
        } else {
          if (typeof part !== 'string') invalidPath();
          key = part;
        }
        if (index < change.path.length - 1) {
          if (!Object.hasOwn(parent, key)) invalidPath();
          parent = parent[key];
        }
      }
      if (change.remove) {
        if (!Object.hasOwn(parent, key)) invalidPath();
        delete parent[key];
      } else {
        if (!Object.hasOwn(change, 'value')) invalidPath();
        Object.defineProperty(parent, key, { value: change.value, enumerable: true, writable: true, configurable: true });
      }
    }
    return chain.slice(1).reduce((resolved, ancestor) => ({ ...resolved, ...ancestor,
      context: { ...resolved.context, ...ancestor.context }, value }), chain[0]);
  }) };
}
const wire = materializeCases(await load('fixtures/source/wire-cases.json'));
const policies = materializeCases(await load('fixtures/source/policy-cases.json'));
const ajv = new Ajv2020({ strict: true, allErrors: true });
addFormats(ajv);
const families = ['source-common-v1', 'source-home-v2', 'source-account-v1', 'source-history-v1',
  'source-favorites-v1', 'source-forum-v1', 'source-forum-v2', 'source-forum-v3', 'source-policy-v1'];
for (const name of ['source-search-v1', 'source-search-v2', 'reader-document-v2', 'forum-navigation-v1', ...families]) {
  ajv.addSchema(await load(`schemas/${name}.schema.json`));
}
const validators = Object.fromEntries(families.map((name) => [name,
  ajv.getSchema(`https://tsuyomi.org/schemas/${name}.schema.json`)]));
const origin = 'https://source.example';
const sourceId = 'org.tsuyomi.fixture';
const authorityBindings = ['credentialAuthorityHmac', 'credentialRevision', 'packageIdentity', 'effectiveGrant', 'ownerGeneration', 'ownerLease'];
const defaults = {
  sourceId, requestId: 'read:1', bookId: 'book7', accountId: 'account1', threadId: 'thread77',
  credentialRevision: 3, capturedCredentialRevision: 3, fresh: true, authenticated: true,
  recognizedAccount: true, completeEvidence: true, mutationsAccepted: 1,
  packageIdentity: 'archive1', capturedPackageIdentity: 'archive1', effectiveGrant: 'grant1', capturedEffectiveGrant: 'grant1',
  ownerGeneration: 5, capturedOwnerGeneration: 5,
  credentialAuthorityHmac: 'synthetic-keyed-authority1', capturedCredentialAuthorityHmac: 'synthetic-keyed-authority1',
  ownerLease: 'lease1', capturedOwnerLease: 'lease1', siteAccountEvidence: true, accountReadGranted: true,
  accountStatusProof: {
    value: { schemaVersion: 1, sourceId, requestId: 'status:1', state: 'authenticated', account: { id: 'account1', displayName: 'Fixture account' } },
    fresh: true, credentialAuthorityHmac: 'synthetic-keyed-authority1', credentialRevision: 3,
    packageIdentity: 'archive1', effectiveGrant: 'grant1', ownerGeneration: 5, ownerLease: 'lease1',
  },
  resolvedPhysicalPage: null, admittedPostResolution: null, resolutionLease: null, resolutionRequestId: 'read:1', forumGetSteps: 1,
  resolutionEvidence: null, redirectAllowed: true, finalOrigin: origin,
  target: { kind: 'physicalPage', page: 1 },
};
const bytes = (value) => Buffer.byteLength(value, 'utf8');
const canonical = (value) => JSON.stringify(sortKeys(value));
function sortKeys(value) {
  if (Array.isArray(value)) return value.map(sortKeys);
  if (value && typeof value === 'object') return Object.fromEntries(Object.keys(value).sort().map((key) => [key, sortKeys(value[key])]));
  return value;
}
const fingerprint = (manifest, policy, publisher) => createHash('sha256').update(canonical({ manifest, policy, publisher })).digest('hex');
const duplicate = (values) => new Set(values).size !== values.length;

// Executable semantic contract oracles only, not Android transport/verifier implementations.
// Keep pre-tree byte/depth guards iterative; a recursive schema is not the resource guard.
function rawEnvelopeIssues(raw, maxBytes, maxDepth) {
  const found = [];
  if (bytes(raw) > maxBytes) found.push('size');
  let depth = 0;
  let quoted = false;
  let escaped = false;
  for (const char of raw) {
    if (quoted) {
      if (escaped) escaped = false;
      else if (char === '\\') escaped = true;
      else if (char === '"') quoted = false;
    } else if (char === '"') quoted = true;
    else if (char === '{' || char === '[') {
      if (++depth > maxDepth) { found.push('depth'); break; }
    } else if (char === '}' || char === ']') depth--;
  }
  return found;
}
const envelopeIssues = (value, maxBytes, maxDepth) => rawEnvelopeIssues(JSON.stringify(value), maxBytes, maxDepth);
function wireIssues(value, family, supplied = {}) {
  const context = { ...defaults, ...supplied };
  const physicalEnvelope = ['source-forum-v1', 'source-forum-v2', 'source-forum-v3'].includes(family) && 'document' in value;
  const found = envelopeIssues(value, physicalEnvelope ? 4 * 1024 * 1024 : 256 * 1024, physicalEnvelope ? 398 : 16);
  if (value.sourceId !== context.sourceId) found.push('source');
  if (value.requestId !== context.requestId) found.push('attempt');
  for (const identity of [value.accountId, value.threadId, value.pid, value.target?.pid]) {
    if (typeof identity === 'string' && (!identity.trim() || /[\u0000-\u001f\u007f]/.test(identity) || bytes(identity) > 1024)) found.push('identity');
  }
  if (value.kind === 'unresolved') {
    // Ledger settlement retains captured identity; it is not stale-data publication.
    if (value.bookId !== context.bookId) found.push('book');
    if (value.accountId !== context.accountId) found.push('account');
    return found;
  }
  if (context.packageIdentity !== context.capturedPackageIdentity || context.effectiveGrant !== context.capturedEffectiveGrant ||
    context.ownerGeneration !== context.capturedOwnerGeneration || context.ownerLease !== context.capturedOwnerLease) found.push('lease-retired');
  if (context.credentialAuthorityHmac !== context.capturedCredentialAuthorityHmac) found.push('credential-authority');
  if (value.kind === 'error') return found;
  const url = (text) => {
    const parsed = new URL(text);
    if (parsed.protocol !== 'https:' || parsed.username || parsed.password || parsed.hash || parsed.origin !== origin) found.push('url');
  };
  const media = (reference) => {
    const parsed = new URL(reference.url);
    if (parsed.protocol !== 'https:' || parsed.username || parsed.password || parsed.hash ||
        reference.purpose === 'source-authenticated' && parsed.origin !== origin) found.push('url');
  };
  const summary = (item) => {
    if (item.sourceId !== value.sourceId || item.authorReference && item.authorReference.sourceId !== item.sourceId) found.push('source');
    url(item.canonicalUrl);
    if (item.cover !== null) media(item.cover);
  };
  const authenticated = () => {
    if (!context.authenticated || !context.recognizedAccount) found.push('account-proof');
    if (!context.fresh) found.push('freshness');
    if (context.credentialRevision !== context.capturedCredentialRevision) found.push('credential');
    if (value.accountId !== context.accountId) found.push('account');
  };
  const readOnlyAuthenticated = () => {
    if (!context.authenticated || !context.recognizedAccount) found.push('account-proof');
    if (!context.accountReadGranted) found.push('account-grant');
    if (!context.fresh) found.push('freshness');
    if (context.credentialRevision !== context.capturedCredentialRevision) found.push('credential');
    const proof = context.accountStatusProof;
    const status = proof?.value;
    const validateStatus = ajv.getSchema('https://tsuyomi.org/schemas/source-account-v1.schema.json#/$defs/status');
    if (!status || !validateStatus(status) || status.state !== 'authenticated' ||
      !status.account?.displayName.trim() || status.sourceId !== value.sourceId || status.requestId === value.requestId) found.push('account-status-proof');
    if (!proof?.fresh) found.push('account-status-freshness');
    for (const key of authorityBindings) {
      if (!proof || proof[key] !== context[key]) found.push('account-status-binding');
    }
    if (value.accountId !== null && value.accountId !== status?.account?.id) found.push('account');
    if (typeof status?.account?.id === 'string' && !status.account.id.trim()) found.push('account-status-proof');
    for (const lease of [context.cursorLease, context.retainedObservationLease].filter(Boolean)) {
      if (['sourceId', ...authorityBindings].some((key) => lease[key] !== context[key])) found.push('read-only-scope');
    }
  };
  const boundPostResolution = (threadId, pid, physicalPage) => {
    const resolution = context.admittedPostResolution;
    const validateResolution = ajv.getSchema('https://tsuyomi.org/schemas/source-forum-v1.schema.json#/$defs/postResolution');
    if (!resolution || !validateResolution(resolution) || resolution.sourceId !== value.sourceId ||
      resolution.threadId !== threadId || resolution.pid !== pid || resolution.physicalPage !== physicalPage ||
      resolution.requestId !== context.resolutionRequestId || resolution.requestId === value.requestId) found.push('resolution-binding');
    if (!context.resolutionLease || ['sourceId', 'bookId', 'threadId', ...authorityBindings].some((key) =>
      context.resolutionLease[key] !== context[key])) found.push('resolution-lease');
  };
  for (const key of ['cursor', 'nextCursor']) {
    if (value[key] != null && (!value[key].trim() || bytes(value[key]) > 1024)) found.push('cursor');
  }
  if (family === 'source-home-v2' && 'sections' in value) {
    if (duplicate(value.filters.map((filter) => filter.id)) || duplicate(value.sections.map((section) => section.id)) ||
      duplicate(value.features.map((feature) => feature.id)) || duplicate(value.tagReferences.map((tag) => tag.id))) found.push('duplicate');
    for (const filter of value.filters) {
      if (duplicate(filter.options.map((option) => option.value))) found.push('duplicate');
      if (!filter.options.some((option) => option.value === filter.defaultValue)) found.push('selection');
    }
    const filters = new Map(value.filters.map((filter) => [filter.id, filter]));
    const visiting = new Set(); const visited = new Set();
    const dependencies = (id) => {
      if (visited.has(id)) return;
      if (visiting.has(id)) { found.push('filter-dependency'); return; }
      visiting.add(id);
      const targets = filters.get(id)?.resetFilters ?? [];
      if (duplicate(targets)) found.push('filter-dependency');
      for (const target of targets) {
        if (target === id || !filters.has(target)) found.push('filter-dependency');
        else dependencies(target);
      }
      visiting.delete(id); visited.add(id);
    };
    for (const id of filters.keys()) dependencies(id);
    for (const selections of [value.selectedFilters, ...value.features.map((feature) => feature.selectedFilters)]) {
      for (const [id, selected] of Object.entries(selections)) {
        if (!value.filters.find((filter) => filter.id === id)?.options.some((option) => option.value === selected)) found.push('selection');
      }
    }
    if (canonical(value.selectedFilters) !== canonical(supplied.selectedFilters ?? { board: 'all' })) found.push('selection');
    const items = value.sections.flatMap((section) => section.items);
    if (items.length > 100) found.push('item-limit');
    if (duplicate(items.map((item) => item.summary.remoteBookId))) found.push('duplicate');
    for (const item of items) {
      summary(item.summary);
      if (item.thread) {
        if (item.thread.threadId !== item.summary.remoteBookId) found.push('thread');
        if (item.thread.typeLabel !== null && item.thread.typeId === null) found.push('thread-type');
        if (item.thread.authorReference && item.thread.authorReference.sourceId !== value.sourceId) found.push('source');
      }
    }
  } else if (family === 'source-account-v1' && 'state' in value) {
    if (value.state === 'authenticated' && !context.recognizedAccount) found.push('account-proof');
    if (!context.fresh) found.push('freshness');
    if (context.credentialRevision !== context.capturedCredentialRevision) found.push('credential');
    if (value.state === 'authenticated' && (!value.account.displayName.trim() ||
      typeof value.account.id === 'string' && !value.account.id.trim())) found.push('account-proof');
  } else if ((family === 'source-history-v1' || family === 'source-favorites-v1') && 'items' in value) {
    readOnlyAuthenticated();
    if (family === 'source-favorites-v1' && context.writeIdentity?.version === 1 && context.writeIdentity.mode === 'credential-bound' &&
      (!context.sameObservationAccount || context.sameObservationAccountId !== context.accountStatusProof?.value.account?.id ||
        value.accountId !== context.sameObservationAccountId)) found.push('same-observation-account');
    if (duplicate(value.items.map((item) => item.summary.remoteBookId))) found.push('duplicate');
    for (const item of value.items) {
      summary(item.summary);
      if (family === 'source-history-v1') url(item.chapter.canonicalUrl);
      else if (item.summary.remoteTargetId != null) found.push('flat-target');
    }
  } else if (family === 'source-favorites-v1' && 'bookId' in value) {
    authenticated();
    const credentialBound = context.writeIdentity?.version === 1 && context.writeIdentity.mode === 'credential-bound';
    if (!credentialBound && (typeof value.accountId !== 'string' || !value.accountId.trim() || typeof context.accountId !== 'string' ||
      !context.accountId.trim())) found.push('stable-account');
    if (!context.siteAccountEvidence) found.push('state-account-proof');
    if (credentialBound && (!context.sameObservationAccount || !context.sameObservationCompleteList)) found.push('state-account-proof');
    if (value.bookId !== context.bookId) found.push('book');
    if ('observedPresent' in value && !('kind' in value) && (!value.complete || !context.completeEvidence)) found.push('state-proof');
    if (value.kind === 'confirmed' && (value.desiredPresent !== value.observedPresent || !context.completeEvidence || !context.fresh ||
      (value.changed ? context.mutationsAccepted !== 1 : context.mutationsAccepted !== 0))) found.push('confirmation');
  } else if (family === 'source-forum-v1' && 'target' in value) {
    if (value.target.kind === 'post' && value.resolvedPhysicalPage !== null) {
      boundPostResolution(value.threadId, value.target.pid, value.resolvedPhysicalPage);
    }
  } else if (family === 'source-forum-v1' && 'pid' in value && 'physicalPage' in value) {
    if (!context.fresh) found.push('freshness');
    if (context.credentialRevision !== context.capturedCredentialRevision) found.push('credential');
    if (context.target.kind !== 'post' || context.resolvedPhysicalPage !== null || context.forumGetSteps !== 1) found.push('resolution-stage');
    if (value.threadId !== context.threadId) found.push('thread');
    if (value.pid !== context.target.pid) found.push('target-pid');
    const evidence = context.resolutionEvidence;
    if (!evidence?.recognized || evidence.threadId !== value.threadId || evidence.pid !== value.pid ||
      evidence.physicalPage !== value.physicalPage) found.push('resolution-evidence');
    if (!context.redirectAllowed || context.finalOrigin !== origin) found.push('redirect');
  } else if (['source-forum-v1', 'source-forum-v2', 'source-forum-v3'].includes(family) && 'document' in value) {
    if (!context.fresh) found.push('freshness');
    if (context.credentialRevision !== context.capturedCredentialRevision) found.push('credential');
    if (value.remoteBookId !== context.bookId) found.push('book');
    if (value.threadId !== context.threadId) found.push('thread');
    if (context.target.kind === 'physicalPage' && value.physicalPage !== context.target.page) found.push('page');
    if (value.document.kind !== 'threadPage' || value.document.identity.sourceId !== value.sourceId ||
      value.document.identity.remoteBookId !== value.remoteBookId) found.push('document');
    if (value.navigation.identity.sourceId !== value.sourceId || value.navigation.identity.remoteBookId !== value.remoteBookId ||
      value.navigation.identity.threadId !== value.threadId) found.push('navigation');
    const posts = value.document.blocks.filter((block) => block.kind === 'post');
    if (posts.length !== value.document.blocks.length || posts.some((post) => !post.authorId)) found.push('post-evidence');
    if (duplicate(posts.map((post) => post.postId))) found.push('duplicate');
    if (family === 'source-forum-v3' && (value.postOrder.length !== posts.length || duplicate(value.postOrder) ||
        value.postOrder.some((pid) => !posts.some((post) => post.postId === pid)))) found.push('post-order');
    if (context.target.kind === 'post' && !posts.some((post) => post.postId === context.target.pid)) found.push('target-pid');
    if (context.target.kind === 'post') {
      boundPostResolution(context.threadId, context.target.pid, context.resolvedPhysicalPage);
      if (value.physicalPage !== context.resolvedPhysicalPage) found.push('resolved-page');
      if (context.forumGetSteps !== 2) found.push('get-limit');
    } else if (context.resolvedPhysicalPage !== null || context.forumGetSteps !== 1) found.push('get-limit');
    if (!value.pageComplete || !value.threadEnd && (value.nextPhysicalPage === null || value.nextPhysicalPage <= value.physicalPage)) found.push('page-incomplete');
    const pages = new Map();
    if (duplicate(value.navigation.catalogueEntries.map((entry) => entry.entryId))) found.push('duplicate');
    for (const entry of value.navigation.catalogueEntries) {
      const previous = pages.get(entry.physicalPage);
      if (previous && (previous.contentId !== entry.contentId || previous.canonical && entry.selectionRole === 'canonical')) found.push('alias');
      pages.set(entry.physicalPage, { contentId: entry.contentId, canonical: previous?.canonical || entry.selectionRole === 'canonical' });
      if (entry.physicalPage === value.physicalPage && entry.contentId !== value.document.identity.contentId) found.push('document');
    }
    if (!pages.has(value.physicalPage)) found.push('navigation');
    if (duplicate(value.postPresentation.map((item) => item.postId))) found.push('duplicate');
    for (const presentation of value.postPresentation) {
      if (!posts.some((post) => post.postId === presentation.postId)) found.push('presentation');
      if (presentation.avatar !== null) media(presentation.avatar);
    }
    if (duplicate(value.candidates.map((candidate) => candidate.entryId)) || duplicate(value.candidates.map((candidate) => candidate.startPid)) ||
      duplicate(value.candidates.map((candidate) => candidate.displayOrder))) found.push('duplicate');
    if (family !== 'source-forum-v1') found.push(...catalogueSourceIssues(value), ...catalogueBoundaryIssues(value.candidates));
    else for (const candidate of value.candidates) {
      if (!posts.slice(0, 2).some((post) => post.postId === candidate.provenancePostId && post.authorId === value.ownerId)) found.push('candidate-owner');
    }
    if (!value.candidatesComplete) found.push('candidate-incomplete');
    if (value.coverEvidence.state === 'present') {
      media(value.coverEvidence.resource);
      const post = posts.find((item) => item.postId === value.coverEvidence.postId);
      if (!post?.blocks.some((block) => block.kind === 'image' && canonical(block.resource) === canonical(value.coverEvidence.resource))) found.push('cover');
    } else if (value.coverEvidence.state === 'absent' && !value.pageComplete) found.push('cover');
    found.push(...readerBudgetIssues(value.document.blocks, value.postPresentation.flatMap((item) => item.signature ?? [])));
  }
  return [...new Set(found)];
}
function catalogueBoundaryIssues(candidates) {
  if (!candidates.length) return [];
  const byPid = new Map(candidates.map((candidate) => [candidate.startPid, candidate]));
  const incoming = new Map(candidates.map((candidate) => [candidate.startPid, 0]));
  if (candidates.filter(({ nextStartPid }) => nextStartPid === null).length !== 1) return ['catalogue-boundary'];
  for (const { startPid, nextStartPid } of candidates) {
    if (nextStartPid === null) continue;
    if (nextStartPid === startPid || !byPid.has(nextStartPid) || incoming.get(nextStartPid) !== 0) return ['catalogue-boundary'];
    incoming.set(nextStartPid, 1);
  }
  const heads = candidates.filter(({ startPid }) => incoming.get(startPid) === 0);
  if (heads.length !== 1) return ['catalogue-boundary'];
  const visited = new Set(); let pid = heads[0].startPid;
  while (pid !== null) {
    if (visited.has(pid)) return ['catalogue-boundary'];
    visited.add(pid); pid = byPid.get(pid).nextStartPid;
  }
  return visited.size === candidates.length ? [] : ['catalogue-boundary'];
}

function catalogueSourceIssues(value) {
  const selected = value.catalogueSource;
  if (!value.candidates.length || value.physicalPage !== 1)
    return selected === null && !value.candidates.length ? [] : ['catalogue-null'];
  if (!selected || selected.authorId !== value.ownerId ||
      value.candidates.some((candidate) => candidate.provenancePostId !== selected.postId)) return ['catalogue-source'];
  const post = value.document.blocks.find((block) => block.kind === 'post' && block.postId === selected.postId);
  return post && post.authorId !== selected.authorId ? ['catalogue-source'] : [];
}
function readerBudgetIssues(blocks, decorations = []) {
  const pending = [...blocks, ...decorations].map((block) => [block, 1]);
  const ids = new Set();
  let count = 0;
  while (pending.length) {
    const [block, depth] = pending.pop();
    if (++count > 50000 || depth > 96) return ['reader-budget'];
    if (ids.has(block.id)) return ['block-id'];
    ids.add(block.id);
    for (const child of block.blocks ?? []) pending.push([child, depth + 1]);
    for (const item of block.items ?? []) for (const child of item.blocks) pending.push([child, depth + 1]);
  }
  return [];
}

for (const item of wire.cases) {
  test(`source wire ${item.expect}: ${item.name}`, () => {
    const validate = validators[item.schema];
    assert.equal(validate(item.value), item.expect !== 'invalid', ajv.errorsText(validate.errors));
    if (item.expect === 'valid') assert.deepEqual(wireIssues(item.value, item.schema, item.context), []);
    if (item.expect === 'semantic-invalid') {
      const found = wireIssues(item.value, item.schema, item.context);
      for (const issue of item.issues) assert.ok(found.includes(issue), `${issue} missing in ${found}`);
    }
  });
}

const fixture = (name) => structuredClone(wire.cases.find((item) => item.name === name).value);
const fullPolicy = () => structuredClone(policies.cases[0].value);
const policyDefaults = { sourceId, hostMinimum: '1.4.0', homeEnabled: true, legacyRead: false, legacyWrites: [], origins: [origin] };
function policyIssues(policy, supplied = {}) {
  const context = { ...policyDefaults, ...supplied };
  const found = envelopeIssues(policy, 256 * 1024, 16);
  if (policy.sourceId !== context.sourceId) found.push('source');
  const minimum = /^(\d+)\.(\d+)\.(\d+)(?:-([^+]+))?/.exec(context.hostMinimum);
  if (!minimum || Number(minimum[1]) < 1 || Number(minimum[1]) === 1 &&
      (Number(minimum[2]) < 4 || Number(minimum[2]) === 4 && Number(minimum[3]) === 0 && minimum[4])) found.push('host-api');
  if (policy.forum?.limits.maxCandidates > 256 && (policy.forum.pageVersion === 1 || !minimum ||
      Number(minimum[1]) < 1 || Number(minimum[1]) === 1 && (Number(minimum[2]) < 5 ||
      Number(minimum[2]) === 5 && Number(minimum[3]) === 0 && minimum[4]))) found.push('host-api');
  if (policy.forum?.pageVersion === 3 && (!minimum || Number(minimum[1]) < 1 || Number(minimum[1]) === 1 &&
      (Number(minimum[2]) < 6 || Number(minimum[2]) === 6 && Number(minimum[3]) === 0 && minimum[4]))) found.push('host-api');
  if (policy.home && !context.homeEnabled) found.push('home-capability');
  if (policy.favorites && (context.legacyRead || context.legacyWrites.length)) found.push('legacy-root');
  if ((policy.history || policy.favorites) && !policy.account) found.push('account-prerequisite');
  const admitOrigin = (value) => {
    const parsed = new URL(value);
    if (parsed.protocol !== 'https:' || parsed.username || parsed.password || parsed.hash || parsed.origin !== value || !context.origins.includes(value)) found.push('origin');
  };
  const reads = [policy.account?.read, policy.history?.read, policy.favorites?.read].filter(Boolean);
  for (const sequence of [policy.favorites?.add, policy.favorites?.remove].filter(Boolean)) {
    admitOrigin(sequence.mutate.origin); reads.push(sequence.stateRead, sequence.verifyRead);
    if (sequence.preflight) reads.push(sequence.preflight.request);
  }
  for (const route of policy.nativeReads?.routes ?? []) {
    if (route.operation === 'chapter.read') admitOrigin(route.read.origin); else reads.push(route.read);
  }
  for (const read of reads) for (const uri of [read, ...(read.referrer ? [read.referrer] : []), ...read.redirects.map(({ destination }) => destination)]) {
    admitOrigin(uri.origin);
    if (duplicate(uri.query.map(({ name }) => name))) found.push('duplicate-query');
    if (uri.query.some(({ presence, value }) => presence === 'when-present' && (value.kind !== 'binding' || value.name !== 'cursor'))) found.push('cursor-presence');
  }
  return [...new Set(found)];
}
for (const item of policies.cases) test(`source policy ${item.expect}: ${item.name}`, () => {
  const validate = validators['source-policy-v1'];
  assert.equal(validate(item.value), item.expect !== 'invalid', ajv.errorsText(validate.errors));
  if (item.expect === 'valid') assert.deepEqual(policyIssues(item.value, item.context), []);
  if (item.expect === 'semantic-invalid') for (const issue of item.issues)
    assert.ok(policyIssues(item.value, item.context).includes(issue), issue);
});

test('forum policy keeps V1 at 256 and negotiates V2 complete candidates up to 4096 on Host API 1.5', () => {
  const validate = validators['source-policy-v1'];
  for (const [pageVersion, maxCandidates, valid] of [
    [1, 256, true], [1, 257, false], [2, 257, true], [2, 4096, true], [2, 4097, false],
  ]) {
    const policy = fullPolicy(); Object.assign(policy.forum, { pageVersion }); policy.forum.limits.maxCandidates = maxCandidates;
    assert.equal(validate(policy), valid, ajv.errorsText(validate.errors));
    if (valid) assert.deepEqual(policyIssues(policy, { hostMinimum: maxCandidates > 256 ? '1.5.0' : '1.4.0' }), []);
  }
  const policy = fullPolicy(); policy.forum.pageVersion = 2; policy.forum.limits.maxCandidates = 4096;
  for (const hostMinimum of ['1.4.0', '1.4.99', '1.5.0-alpha'])
    assert.ok(policyIssues(policy, { hostMinimum }).includes('host-api'));
  policy.forum.limits.maxCandidates = 256;
  assert.deepEqual(policyIssues(policy, { hostMinimum: '1.4.0' }), []);
  delete policy.forum.pageVersion;
  assert.equal(validate(policy), false);
});

test('forum V3 requires Host API 1.6 without narrowing declared V1/V2 compatibility', () => {
  const policy = fullPolicy(); policy.forum.pageVersion = 3;
  for (const count of [1, 256, 4096]) {
    policy.forum.limits.maxCandidates = count;
    assert.equal(validators['source-policy-v1'](policy), true);
    for (const hostMinimum of ['1.4.0', '1.5.0', '1.5.99', '1.6.0-alpha'])
      assert.ok(policyIssues(policy, { hostMinimum }).includes('host-api'));
    for (const hostMinimum of ['1.6.0', '1.6.1-alpha', '1.7.0', '2.0.0'])
      assert.deepEqual(policyIssues(policy, { hostMinimum }), []);
  }
  policy.forum.limits.maxCandidates = 4097;
  assert.equal(validators['source-policy-v1'](policy), false);
  policy.forum.limits.maxCandidates = 256;
  for (const pageVersion of [1, 2]) {
    policy.forum.pageVersion = pageVersion;
    for (const hostMinimum of ['1.4.0', '1.6.0', '2.0.0'])
      assert.deepEqual(policyIssues(policy, { hostMinimum }), []);
  }
  policy.forum.pageVersion = 4;
  assert.equal(validators['source-policy-v1'](policy), false);
});

test('forum V3 admits the complete opaque all-author permutation up to the existing 2000-post ceiling', () => {
  const page = fixture('forum-v3-retains-nonowner-declared-divider-delimiter');
  for (let index = page.document.blocks.length; index < 2000; index++) {
    const postId = `opaque:post-${index}`;
    page.document.blocks.push({ id: `post:${index}`, kind: 'post', postId, authorId: index % 2 ? 'owner1' : 'reader2',
      blocks: [{ id: `divider:${index}`, kind: 'divider' }] });
  }
  page.postOrder = page.document.blocks.map((post) => post.postId).reverse();
  assert.equal(validators['source-forum-v3'](page), true, ajv.errorsText(validators['source-forum-v3'].errors));
  assert.deepEqual(wireIssues(page, 'source-forum-v3'), []);
  page.postOrder.push('foreign:overflow');
  assert.equal(validators['source-forum-v3'](page), false);
  page.postOrder.pop();
  page.postOrder[0] = 'x'.repeat(1025);
  assert.equal(validators['source-forum-v3'](page), false);
});

test('complete V2 candidate envelope preserves authored order, exact provenance and one chronology chain above 256', () => {
  const makePage = (count) => {
    const page = fixture('forum-v2-first');
    const chronological = Array.from({ length: count }, (_, index) => String(9007199254740992n + BigInt(index)));
    const authored = [...chronological].reverse();
    page.candidates = authored.map((startPid, displayOrder) => ({ entryId: `synthetic-${startPid}`,
      label: `Synthetic chapter ${displayOrder + 1}`, startPid, provenancePostId: page.catalogueSource.postId,
      displayOrder, nextStartPid: chronological[count - displayOrder] ?? null }));
    return page;
  };
  for (const count of [257, 4096]) {
    const page = makePage(count);
    assert.equal(validators['source-forum-v2'](page), true, ajv.errorsText(validators['source-forum-v2'].errors));
    assert.deepEqual(wireIssues(page, 'source-forum-v2'), []);
    assert.equal(page.candidates[0].nextStartPid, null);
    assert.equal(page.candidates.at(-1).nextStartPid, page.candidates.at(-2).startPid);
    const duplicate = structuredClone(page); duplicate.candidates[1].startPid = duplicate.candidates[0].startPid;
    assert.ok(wireIssues(duplicate, 'source-forum-v2').includes('duplicate'));
    const foreign = structuredClone(page); foreign.candidates.at(-1).provenancePostId = 'foreign-owner-post';
    assert.ok(wireIssues(foreign, 'source-forum-v2').includes('catalogue-source'));
  }
  assert.equal(validators['source-forum-v2'](makePage(4097)), false);
  for (const [count, valid] of [[256, true], [257, false]]) {
    const page = fixture('forum-page');
    page.candidates = makePage(count).candidates.map(({ nextStartPid, ...candidate }) => candidate);
    assert.equal(validators['source-forum-v1'](page), valid, ajv.errorsText(validators['source-forum-v1'].errors));
  }
  const limits = { ...fullPolicy().forum.limits, maxCandidates: 4096 };
  const usage = { candidates: 4096, distinctPages: 1, spanPages: 1, posts: 3, normalizedBytes: 1048576, elapsedMs: 1 };
  assert.equal(operationBudget(limits, usage), 'complete');
  assert.equal(operationBudget(limits, { ...usage, candidates: 4097 }), 'capped');
  assert.equal(operationBudget({ ...limits, maxCandidates: 300 }, usage), 'capped');
});

test('revision2 fingerprint covers effective reads, mutation origin/method, limits and publisher', () => {
  const policy = fullPolicy(); const manifest = { sourceId, network: [origin], home: true };
  const original = fingerprint(manifest, policy, 'publisher-a');
  for (const mutate of [
    (value) => { value.favorites.add.mutate.method = 'GET'; },
    (value) => { value.favorites.add.mutate.origin = 'https://other.example'; },
    (value) => { value.forum.limits.deadlineMs = 60000; },
    (value) => { value.nativeReads.routes[1].read.decode = 'gb18030'; },
  ]) { const changed = structuredClone(policy); mutate(changed); assert.notEqual(fingerprint(manifest, changed, 'publisher-a'), original); }
  assert.notEqual(fingerprint(manifest, policy, 'publisher-b'), original);
});
test('new metadata failures remain closed and rate advice has exact bounds', () => {
  for (const family of families.filter((name) => !['source-policy-v1', 'source-common-v1'].includes(name))) {
    for (const code of ['invalid-input', 'unsupported', 'upgrade-required', 'login-required', 'session-expired',
      'verification-required', 'access-denied', 'method-rejected', 'rate-limited', 'server-unavailable',
      'maintenance', 'malformed', 'empty-content', 'cursor-expired', 'incomplete', 'capped', 'cancelled']) {
      assert.equal(validators[family]({ kind: 'error', sourceId, requestId: 'read:1', code }), true);
    }
    for (const value of [0, 120001, '1000']) assert.equal(validators[family]({ kind: 'error', sourceId, requestId: 'read:1', code: 'rate-limited', retryAfterMs: value }), false);
    assert.equal(validators[family]({ kind: 'error', sourceId, requestId: 'read:1', code: 'guessed-success' }), false);
  }
});

test('Home thread identity must match its summary remote book identity', () => {
  const base = wire.cases.find(item => item.name === 'home-type-id-with-unavailable-label');
  assert.deepEqual(wireIssues(base.value, base.schema, base.context), []);
  const wrong = structuredClone(base.value);
  wrong.sections[0].items[0].thread.threadId = 'other-thread';
  assert.equal(validators[base.schema](wrong), true);
  assert.ok(wireIssues(wrong, base.schema, base.context).includes('thread'));
});

test('per-array limits do not replace aggregate Home or UTF-8 metadata ceilings', () => {
  const page = fixture('home-page');
  const many = Array.from({ length: 100 }, (_, index) => ({ summary: { ...page.sections[0].items[0].summary, remoteBookId: `b${index}` }, thread: null }));
  page.sections = [{ id: 'one', title: 'One', items: many }, { id: 'two', title: 'Two', items: [page.sections[0].items[0]] }];
  assert.equal(validators['source-home-v2'](page), true);
  assert.ok(wireIssues(page, 'source-home-v2').includes('item-limit'));
  page.sections = [{ id: 'one', title: 'One', items: many.map((item) => ({ ...item, summary: { ...item.summary, title: '界'.repeat(512), author: '界'.repeat(256), canonicalUrl: `${origin}/${'x'.repeat(2000)}` } })) }];
  assert.equal(validators['source-home-v2'](page), true);
  assert.ok(wireIssues(page, 'source-home-v2').includes('size'));
  assert.ok(wireIssues({ ...fixture('favorites-request'), cursor: '界'.repeat(400) }, 'source-favorites-v1').includes('cursor'));
});

test('favorite absence needs full fresh authenticated evidence, never capped/ambiguous index inference', () => {
  const absent = fixture('state-absent');
  for (const context of [{ fresh: false }, { authenticated: false }, { recognizedAccount: false },
    { completeEvidence: false }, { credentialRevision: 4 }, { accountId: 'replacement' }, { bookId: 'different' }]) {
    assert.notDeepEqual(wireIssues(absent, 'source-favorites-v1', context), []);
  }
  assert.deepEqual(wireIssues(absent, 'source-favorites-v1'), []);
  const skipped = { ...fixture('favorite-confirmed'), changed: false };
  assert.deepEqual(wireIssues(skipped, 'source-favorites-v1', { mutationsAccepted: 0 }), []);
  assert.ok(wireIssues(skipped, 'source-favorites-v1').includes('confirmation'));
});

test('one initial physical-page result contains both Reader content and navigation', () => {
  const request = fixture('forum-request');
  const page = fixture('forum-page');
  assert.deepEqual(request.target, { kind: 'physicalPage', page: 1 });
  assert.equal(validators['source-forum-v1'](page), true);
  assert.deepEqual(wireIssues(page, 'source-forum-v1'), []);
  const incomplete = { ...page, pageComplete: false };
  assert.ok(wireIssues(incomplete, 'source-forum-v1').includes('page-incomplete'));
  const quote = { id: 'quote:p20', kind: 'quote', text: 'Synthetic quote-only post.' };
  page.document.blocks[1].blocks = [quote];
  page.coverEvidence = { state: 'unresolved' };
  assert.deepEqual(wireIssues(page, 'source-forum-v1'), []);
});

test('forum wrapper guard preserves standalone Reader depth and combined decoration budget', () => {
  let body = { id: 'leaf', kind: 'paragraph', text: 'Synthetic maximum-depth body.' };
  for (let i = 0; i < 95; i++) body = { id: `list${i}`, kind: 'list', ordered: false, items: [{ itemId: `item${i}`, blocks: [body] }] };
  assert.deepEqual(readerBudgetIssues([body]), []);
  const page = fixture('forum-page');
  // This deliberately exercises the byte/depth wrapper separately, not forum post semantics.
  page.document.blocks = [body];
  assert.deepEqual(envelopeIssues(page, 4 * 1024 * 1024, 398), []);
  assert.deepEqual(envelopeIssues(page.document, 4 * 1024 * 1024, 390), []);
  const tooDeep = { id: 'extra', kind: 'note', noteId: 'n', blocks: [body] };
  assert.deepEqual(readerBudgetIssues([tooDeep]), ['reader-budget']);
  assert.deepEqual(readerBudgetIssues([{ id: 'duplicate', kind: 'paragraph', text: 'A' }], [{ id: 'duplicate', kind: 'paragraph', text: 'B' }]), ['block-id']);
  const oversized = { ...fixture('forum-page'), padding: 'x'.repeat(4 * 1024 * 1024) };
  assert.ok(envelopeIssues(oversized, 4 * 1024 * 1024, 398).includes('size'));
  let nested = {};
  for (let i = 0; i < 398; i++) nested = { child: nested };
  assert.ok(envelopeIssues(nested, 4 * 1024 * 1024, 398).includes('depth'));
  assert.deepEqual(rawEnvelopeIssues(JSON.stringify({ text: '\\"[{}]\\"' }), 4096, 1), []);
});

const segmentValue = (value, captured) => {
  const raw = (part) => {
    if (part.kind === 'template') return part.parts.map(raw).join('');
    if (part.kind === 'literal') return part.value;
    const input = part.kind === 'filterValue' ? captured.selectedFilters?.[part.id] ?? part.defaultValue : captured[part.name];
    if (part.type === 'positiveInteger') {
      if (!Number.isSafeInteger(input) || input < 1 || input > 1000000000) throw new Error('invalid-bound-segment');
      return String(input);
    }
    if (typeof input !== 'string' || !input.trim() || bytes(input) > 1024 || /[\x00-\x1f\x7f]/.test(input)) throw new Error('invalid-bound-segment');
    if (part.type === 'action' && !['add', 'remove'].includes(input)) throw new Error('invalid-bound-action');
    if (part.name === 'directoryGroup' && !/^[0-9]{1,6}$/.test(input) ||
      ['directoryBookId', 'directoryChapterId'].includes(part.name) && !/^[0-9]{1,20}$/.test(input)) throw new Error('invalid-external-id');
    return input;
  };
  const input = raw(value);
  if (bytes(input) > 1024 || /[/\\?#%]/.test(input) || ['.', '..'].includes(input)) throw new Error('invalid-bound-segment');
  return encodeURIComponent(input).replace(/[!'()*]/g, (char) => `%${char.charCodeAt(0).toString(16).toUpperCase()}`);
};
function expandedUri(rule, captured) {
  const query = [];
  for (const field of rule.query) {
    if (field.presence === 'when-present' && captured[field.value.name] == null) continue;
    const value = field.value.kind === 'literal' ? field.value.value : field.value.kind === 'filterValue' ?
      captured.selectedFilters?.[field.value.id] ?? field.value.defaultValue : captured[field.value.name];
    if (value == null || typeof value === 'string' && !value.trim()) throw new Error('invalid-bound-query');
    if (field.value.kind === 'binding' && field.value.type === 'positiveInteger' &&
      (!Number.isSafeInteger(value) || value < 1 || value > 1000000000)) throw new Error('invalid-bound-query');
    if (field.value.kind !== 'literal' && field.value.type !== 'positiveInteger' &&
      (typeof value !== 'string' || bytes(value) > 1024 || /[\x00-\x1f\x7f]/.test(value))) throw new Error('invalid-bound-query');
    query.push([field.name, String(value)]);
  }
  // These fixture requests are UTF-8. The existing network codec owns legacy encodings.
  if (rule.queryEncoding !== 'utf-8') throw new Error('non-fixture-codec');
  const encoded = new URLSearchParams(query).toString();
  return `${rule.origin}/${rule.path.map((value) => segmentValue(value, captured)).join('/')}${encoded ? `?${encoded}` : ''}`;
}
test('typed segments and conditional cursor use only exact captured host values', () => {
  const read = fullPolicy().favorites.read;
  assert.equal(expandedUri(read, { page: 2, cursor: null }), `${origin}/favorites/2`);
  assert.equal(expandedUri(read, { page: 2, cursor: 'next token' }), `${origin}/favorites/2?cursor=next+token`);
  for (const page of [0, -1, '2', '02', 1.5]) assert.throws(() => expandedUri(read, { page, cursor: null }));
  const path = { ...read, path: [{ kind: 'binding', name: 'bookId', type: 'id' }], query: [] };
  for (const bookId of ['a/b', '..', 'a%2Fb', 'a?x', 'a#x', 'a\\b', '']) assert.throws(() => expandedUri(path, { bookId }));
  assert.equal(expandedUri(path, { bookId: '界' }), `${origin}/%E7%95%8C`);
  assert.throws(() => expandedUri(read, { page: 1, cursor: '' }));
});

// JSON extraction demonstrates exact fields, duplicates and identity substitution;
function settleSequence(trace) {
  if (trace.acceptedMutations > 1) return 'rejected';
  if (!trace.freshState || !trace.completeState || !trace.authenticated || !trace.sameLease) return trace.acceptedMutations ? 'unresolved' : 'blocked';
  if (typeof trace.stableAccountId !== 'string' || !trace.stableAccountId.trim() || !trace.sameObservationAccountProof) return trace.acceptedMutations ? 'unresolved' : 'blocked';
  if (trace.cancelled) return trace.acceptedMutations ? 'unresolved' : 'cancelled';
  if (trace.acceptedMutations === 0) return trace.initialPresent === trace.desiredPresent ? 'confirmed-unchanged' : 'blocked';
  if (!trace.independentReadback || trace.stateRequestId === trace.readbackRequestId || !trace.freshReadback ||
    !trace.completeReadback || !trace.sameReadbackIdentity) return 'unresolved';
  return trace.observedPresent === trace.desiredPresent ? 'confirmed-changed' : 'unresolved';
}
test('one mutation acceptance and independent fresh readback are necessary for confirmation', () => {
  const trace = { desiredPresent: true, initialPresent: false, observedPresent: true, acceptedMutations: 1,
    freshState: true, completeState: true, authenticated: true, sameLease: true,
    stableAccountId: 'account1', sameObservationAccountProof: true,
    stateRequestId: 'state:1', readbackRequestId: 'verify:2',
    independentReadback: true, freshReadback: true, completeReadback: true, sameReadbackIdentity: true, cancelled: false };
  assert.equal(settleSequence(trace), 'confirmed-changed');
  assert.equal(settleSequence({ ...trace, acceptedMutations: 0, initialPresent: true }), 'confirmed-unchanged');
  assert.equal(settleSequence({ ...trace, acceptedMutations: 0, cancelled: true }), 'cancelled');
  assert.equal(settleSequence({ ...trace, cancelled: true }), 'unresolved');
  assert.equal(settleSequence({ ...trace, acceptedMutations: 2 }), 'rejected');
  assert.equal(settleSequence({ ...trace, readbackRequestId: trace.stateRequestId }), 'unresolved');
  for (const key of ['freshReadback', 'completeReadback', 'sameReadbackIdentity', 'independentReadback', 'sameLease']) {
    assert.equal(settleSequence({ ...trace, [key]: false }), 'unresolved');
  }
  assert.equal(settleSequence({ ...trace, observedPresent: false }), 'unresolved');
  // Lost responses and verification return have no retry/inversion arm.
  assert.equal(settleSequence({ ...trace, freshReadback: false }), 'unresolved');
  for (const context of [{ stableAccountId: null }, { stableAccountId: ' ' }, { sameObservationAccountProof: false }]) {
    assert.equal(settleSequence({ ...trace, ...context, acceptedMutations: 0, initialPresent: true }), 'blocked');
    assert.equal(settleSequence({ ...trace, ...context }), 'unresolved');
  }
});

function operationBudget(limits, usage) {
  return usage.candidates <= limits.maxCandidates && usage.distinctPages <= limits.maxDistinctPagesPerBuild &&
    usage.spanPages <= limits.maxPhysicalPagesPerSpan && usage.posts <= limits.maxPostsPerOperation &&
    usage.normalizedBytes <= limits.maxNormalizedBytesPerOperation && usage.elapsedMs < limits.deadlineMs ? 'complete' : 'capped';
}
test('every forum hard or smaller signed cap produces explicit capped, never accepted partial work', () => {
  const limits = fullPolicy().forum.limits;
  const usage = { candidates: 256, distinctPages: 256, spanPages: 128, posts: 2000, normalizedBytes: 16777216, elapsedMs: 119999 };
  assert.equal(operationBudget(limits, usage), 'complete');
  for (const key of Object.keys(usage)) assert.equal(operationBudget(limits, { ...usage, [key]: usage[key] + 1 }), 'capped');
  assert.equal(operationBudget({ ...limits, maxCandidates: 2 }, usage), 'capped');
});

function resolveSpan(posts, startPid, endExclusivePid, threadEndProved, ownerId = 'owner1') {
  const distinct = [];
  const evidence = new Map();
  for (const post of posts) {
    if (evidence.has(post.postId)) {
      if (canonical(evidence.get(post.postId)) !== canonical(post)) throw new Error('conflicting-post');
      continue;
    }
    evidence.set(post.postId, post); distinct.push(post);
  }
  const start = distinct.findIndex((post) => post.postId === startPid);
  if (start < 0 || !distinct[start].body) throw new Error('unproved-start');
  const chapterAuthor = distinct[start].authorId ?? ownerId;
  const allowedAuthors = new Set([ownerId, chapterAuthor]);
  if (endExclusivePid !== null) {
    const end = distinct.findIndex((post) => post.postId === endExclusivePid);
    if (end <= start) throw new Error('unproved-boundary');
    return distinct.slice(start, end).filter((post) => Boolean(post.body) && allowedAuthors.has(post.authorId ?? ownerId)).map((post) => post.postId);
  }
  if (chapterAuthor !== ownerId) {
    const members = [];
    for (let index = start; index < distinct.length; index++) {
      const post = distinct[index];
      const author = post.authorId ?? ownerId;
      if (!allowedAuthors.has(author)) break;
      if (post.body) members.push(post.postId);
    }
    return members;
  }
  if (!threadEndProved) throw new Error('unproved-boundary');
  return distinct.slice(start).filter((post) => Boolean(post.body) && (post.authorId ?? ownerId) === ownerId).map((post) => post.postId);
}
test('host span chronology is start-inclusive/next-start-exclusive and admits nominated co-translator chapters without absorbing reader comments', () => {
  const posts = [
    { postId: 'p10', authorId: 'owner1', body: 'A' }, { postId: 'p20', authorId: 'owner1', body: 'B' },
    { postId: 'p20', authorId: 'owner1', body: 'B' }, { postId: 'p30', authorId: 'owner1', body: 'C' },
  ];
  assert.deepEqual(resolveSpan(posts, 'p10', 'p30', false), ['p10', 'p20']);
  assert.deepEqual(resolveSpan(posts, 'p30', null, true), ['p30']);
  assert.throws(() => resolveSpan(posts, 'p30', null, false));
  assert.throws(() => resolveSpan(posts, 'missing', 'p30', false));
  assert.throws(() => resolveSpan(posts, 'p30', 'p10', false));
  assert.throws(() => resolveSpan([...posts, { postId: 'p20', authorId: 'owner1', body: 'different' }], 'p10', 'p30', false));
  const collaborative = [
    { postId: 'p100', authorId: 'cotranslator2', body: 'Ch19 part 1' },
    { postId: 'p101', authorId: 'reader9', body: 'Thanks for translating!' },
    { postId: 'p102', authorId: 'cotranslator2', body: 'Ch19 part 2' },
    { postId: 'p103', authorId: 'owner1', body: 'Editor note' },
    { postId: 'p104', authorId: 'reader8', body: 'Delimiter floor' },
  ];
  assert.deepEqual(resolveSpan(collaborative, 'p100', 'p104', false, 'owner1'), ['p100', 'p102', 'p103']);
  const finalCollaborative = [
    { postId: 'p200', authorId: 'cotranslator2', body: 'Final ch part 1' },
    { postId: 'p201', authorId: 'cotranslator2', body: 'Final ch part 2' },
    { postId: 'p202', authorId: 'reader9', body: 'Congrats on finishing!' },
    { postId: 'p203', authorId: 'cotranslator2', body: 'Reply to reader' },
  ];
  assert.deepEqual(resolveSpan(finalCollaborative, 'p200', null, false, 'owner1'), ['p200', 'p201']);
});

test('stale owner/package/grant results cannot publish any modern projection', () => {
  for (const [name, family] of [['home-page', 'source-home-v2'], ['account-status', 'source-account-v1'],
    ['history-page', 'source-history-v1'], ['favorites-page', 'source-favorites-v1'], ['forum-page', 'source-forum-v1']]) {
    for (const context of [{ ownerGeneration: 6 }, { packageIdentity: 'archive2' }, { effectiveGrant: 'grant2' }]) {
      assert.ok(wireIssues(fixture(name), family, context).includes('lease-retired'));
    }
  }
  assert.ok(wireIssues({ ...fixture('favorite-confirmed'), changed: false }, 'source-favorites-v1',
    { mutationsAccepted: 0, completeEvidence: false }).includes('confirmation'));
});
function historyDecision(local, observation, explicitAdoption, currentLease = true) {
  if (!currentLease) return { kind: 'retained', local };
  if (local && !explicitAdoption) return { kind: 'retained', local };
  if (local?.chapterId === observation.chapter.chapterId && local.locator) return { kind: 'adopted', chapterId: local.chapterId, locator: local.locator };
  return { kind: 'adopted', chapterId: observation.chapter.chapterId, locator: 'chapter-start', precision: 'degraded' };
}
test('undated website history is local-first with explicit same-chapter locator reuse', () => {
  const observation = fixture('history-page').items[0];
  const local = { chapterId: 'other-chapter', locator: 'exact-local-position', updatedAt: '2020-01-01T00:00:00Z' };
  assert.equal(observation.remoteReadAt, null);
  assert.deepEqual(historyDecision(local, observation, false), { kind: 'retained', local });
  const firstFill = historyDecision(null, observation, false);
  const filledLocal = { chapterId: firstFill.chapterId, locator: firstFill.locator, updatedAt: local.updatedAt };
  assert.deepEqual(historyDecision(filledLocal, observation, false), { kind: 'retained', local: filledLocal });
  assert.deepEqual(historyDecision(null, observation, false), { kind: 'adopted', chapterId: 'chapter1', locator: 'chapter-start', precision: 'degraded' });
  assert.deepEqual(historyDecision(local, observation, true), { kind: 'adopted', chapterId: 'chapter1', locator: 'chapter-start', precision: 'degraded' });
  const matching = { ...local, chapterId: 'chapter1' };
  assert.deepEqual(historyDecision(matching, observation, true), { kind: 'adopted', chapterId: 'chapter1', locator: matching.locator });
  assert.deepEqual(historyDecision(local, observation, true, false), { kind: 'retained', local });
});

test('family schemas never replace exact parser-operation response admission', () => {
  for (const [family, definition, response, request] of [
    ['source-home-v2', 'page', 'home-page', 'home-request'],
    ['source-account-v1', 'status', 'account-status', 'account-request'],
    ['source-history-v1', 'page', 'history-page', 'history-request'],
    ['source-favorites-v1', 'page', 'favorites-page', 'favorites-request'],
    ['source-favorites-v1', 'state', 'state-present', 'state-request'],
    ['source-forum-v1', 'page', 'forum-page', 'forum-request'],
    ['source-forum-v1', 'postResolution', 'forum-post-resolution', 'forum-post-request'],
  ]) {
    const admitted = ajv.compile({ oneOf: [
      { $ref: `https://tsuyomi.org/schemas/${family}.schema.json#/$defs/${definition}` },
      { $ref: 'https://tsuyomi.org/schemas/source-common-v1.schema.json#/$defs/failure' },
    ] });
    assert.equal(admitted(fixture(response)), true);
    assert.equal(admitted(fixture(request)), false);
    assert.equal(admitted(fixture('favorite-confirmed')), false);
    assert.equal(admitted(fixture('favorite-unresolved')), false);
    if (family === 'source-forum-v1') {
      assert.equal(admitted(fixture(definition === 'page' ? 'forum-post-resolution' : 'forum-page')), false);
    }
    assert.equal(admitted({ kind: 'error', sourceId, requestId: 'read:1', code: 'malformed' }), true);
  }
});

test('unresolved settlement survives authority retirement without manufacturing confirmation', () => {
  const retired = { credentialRevision: 4, packageIdentity: 'archive2', ownerGeneration: 6, fresh: false };
  assert.deepEqual(wireIssues(fixture('favorite-unresolved'), 'source-favorites-v1', retired), []);
  assert.notDeepEqual(wireIssues(fixture('favorite-confirmed'), 'source-favorites-v1', retired), []);
});

test('display-only status supports read-only lists but never credential or owner reuse', () => {
  for (const name of ['history-credential-owned', 'favorites-credential-owned']) {
    const vector = wire.cases.find((entry) => entry.name === name);
    const page = structuredClone(vector.value);
    const context = structuredClone(vector.context);
    assert.equal(page.accountId, null);
    assert.equal(context.accountStatusProof.value.account.id, null);
    assert.deepEqual(wireIssues(page, vector.schema, context), []);
    const proof = context.accountStatusProof;
    for (const invalid of [
      { accountReadGranted: false }, { fresh: false }, { authenticated: false }, { recognizedAccount: false },
      { accountStatusProof: null },
      { accountStatusProof: { ...proof, fresh: false } },
      { accountStatusProof: { ...proof, value: { ...proof.value, requestId: page.requestId } } },
      { accountStatusProof: { ...proof, value: { ...proof.value, state: 'anonymous', account: null } } },
      { accountStatusProof: { ...proof, value: { ...proof.value, sourceId: 'org.tsuyomi.other' } } },
      { accountStatusProof: { ...proof, value: { ...proof.value, account: { id: null, displayName: ' ' } } } },
      { accountStatusProof: { ...proof, value: { ...proof.value, cookie: 'not-account-proof' } } },
    ]) assert.notDeepEqual(wireIssues(page, vector.schema, { ...context, ...invalid }), []);
    for (const key of authorityBindings) {
      assert.ok(wireIssues(page, vector.schema, {
        ...context, accountStatusProof: { ...proof, [key]: `${proof[key]}:replacement` },
      }).includes('account-status-binding'));
      for (const custody of ['cursorLease', 'retainedObservationLease']) {
        assert.ok(wireIssues(page, vector.schema, {
          ...context, [custody]: { sourceId, ...Object.fromEntries(authorityBindings.map((binding) => [binding, defaults[binding]])), [key]: `${defaults[key]}:replacement` },
        }).includes('read-only-scope'));
      }
    }
    assert.ok(wireIssues({ ...page, accountId: proof.value.account.displayName }, vector.schema, context).includes('account'));
    assert.ok(wireIssues({ ...page, accountId: 'synthetic-keyed-authority1' }, vector.schema, context).includes('account'));
  }
});

test('post jump keeps original PID intent and binds two distinct attempts to one live lease', () => {
  const first = fixture('forum-post-request');
  const resolutionVector = wire.cases.find((entry) => entry.name === 'forum-post-resolution');
  const secondVector = wire.cases.find((entry) => entry.name === 'forum-resolved-post-request');
  const finalVector = wire.cases.find((entry) => entry.name === 'forum-post-result');
  assert.equal(first.resolvedPhysicalPage, null);
  assert.deepEqual(first.target, { kind: 'post', pid: 'p30' });
  assert.equal(resolutionVector.value.physicalPage, 2);
  assert.deepEqual(wireIssues(resolutionVector.value, 'source-forum-v1', resolutionVector.context), []);
  assert.deepEqual(secondVector.value.target, first.target);
  assert.notEqual(secondVector.value.requestId, first.requestId);
  assert.equal(secondVector.value.resolvedPhysicalPage, resolutionVector.value.physicalPage);
  assert.deepEqual(wireIssues(secondVector.value, 'source-forum-v1', secondVector.context), []);
  assert.equal(finalVector.value.physicalPage, 2);
  assert.equal(fixture('forum-page').document.blocks.some((post) => post.postId === first.target.pid), false);
  assert.equal(finalVector.value.document.blocks.some((post) => post.postId === first.target.pid), true);
  assert.deepEqual(wireIssues(finalVector.value, 'source-forum-v1', finalVector.context), []);
  assert.ok(wireIssues(finalVector.value, 'source-forum-v1', {
    ...finalVector.context, requestId: first.requestId, resolutionRequestId: first.requestId,
  }).includes('attempt'));
  assert.ok(wireIssues({ ...finalVector.value, requestId: first.requestId }, 'source-forum-v1', {
    ...finalVector.context, requestId: first.requestId,
  }).includes('resolution-binding'));
  for (const key of ['sourceId', 'bookId', 'threadId', ...authorityBindings]) {
    assert.ok(wireIssues(finalVector.value, 'source-forum-v1', {
      ...finalVector.context, resolutionLease: { ...finalVector.context.resolutionLease, [key]: `${defaults[key]}:replacement` },
    }).includes('resolution-lease'));
  }
  for (const forumGetSteps of [0, 1, 3]) {
    assert.ok(wireIssues(finalVector.value, 'source-forum-v1', { ...finalVector.context, forumGetSteps }).includes('get-limit'));
  }
  assert.ok(wireIssues(fixture('forum-page'), 'source-forum-v1', { forumGetSteps: 2 }).includes('get-limit'));
  for (const resolvedPhysicalPage of [0, 1.5, 1000000001, '2']) {
    assert.equal(validators['source-forum-v1']({ ...secondVector.value, resolvedPhysicalPage }), false);
  }
  const unproved = fixture('forum-post-request');
  unproved.resolvedPhysicalPage = 1000000000;
  assert.equal(validators['source-forum-v1'](unproved), true);
  assert.ok(wireIssues(unproved, 'source-forum-v1').includes('resolution-binding'));
});

test('small resolution envelopes and terminal failures do not gain physical-page admission', () => {
  const resolution = fixture('forum-post-resolution');
  const success = ajv.getSchema('https://tsuyomi.org/schemas/source-forum-v1.schema.json#/$defs/postResolution');
  assert.equal(success(resolution), true);
  for (const code of ['unsupported', 'malformed', 'empty-content', 'incomplete', 'capped', 'cancelled', 'verification-required']) {
    const failure = { kind: 'error', sourceId, requestId: 'read:1', code };
    assert.equal(validators['source-forum-v1'](failure), true);
    assert.equal(success(failure), false);
    assert.equal('physicalPage' in failure, false);
  }
  assert.ok(wireIssues({ ...resolution, padding: 'x'.repeat(256 * 1024) }, 'source-forum-v1').includes('size'));
  let padding = {};
  for (let index = 0; index < 16; index++) padding = { child: padding };
  assert.ok(wireIssues({ ...resolution, padding }, 'source-forum-v1').includes('depth'));
});

