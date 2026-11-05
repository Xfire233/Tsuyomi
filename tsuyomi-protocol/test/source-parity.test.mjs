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
  'source-favorites-v1', 'source-forum-v1', 'source-forum-v2', 'source-policy-v1'];
for (const name of ['source-search-v1', 'reader-document-v2', 'forum-navigation-v1', ...families]) {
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
  const physicalEnvelope = ['source-forum-v1', 'source-forum-v2'].includes(family) && 'document' in value;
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
  const summary = (item) => {
    if (item.sourceId !== value.sourceId || item.authorReference && item.authorReference.sourceId !== item.sourceId) found.push('source');
    url(item.canonicalUrl);
    if (item.coverUrl !== null) url(item.coverUrl);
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
  } else if (['source-forum-v1', 'source-forum-v2'].includes(family) && 'document' in value) {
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
      if (presentation.avatarUrl !== null) url(presentation.avatarUrl);
    }
    if (duplicate(value.candidates.map((candidate) => candidate.entryId)) || duplicate(value.candidates.map((candidate) => candidate.startPid)) ||
      duplicate(value.candidates.map((candidate) => candidate.displayOrder))) found.push('duplicate');
    if (family === 'source-forum-v2') found.push(...catalogueSourceIssues(value, context.nativeForumResponse));
    else for (const candidate of value.candidates) {
      if (!posts.slice(0, 2).some((post) => post.postId === candidate.provenancePostId && post.authorId === value.ownerId)) found.push('candidate-owner');
    }
    if (!value.candidatesComplete) found.push('candidate-incomplete');
    if (value.coverEvidence.state === 'present') {
      url(value.coverEvidence.url);
      const post = posts.find((item) => item.postId === value.coverEvidence.postId);
      if (!post?.blocks.some((block) => block.kind === 'image' && block.url === value.coverEvidence.url)) found.push('cover');
    } else if (value.coverEvidence.state === 'absent' && !value.pageComplete) found.push('cover');
    found.push(...readerBudgetIssues(value.document.blocks, value.postPresentation.flatMap((item) => item.signature ?? [])));
  }
  return [...new Set(found)];
}
function catalogueSourceIssues(value, native) {
  const selected = value.catalogueSource;
  if (!value.candidates.length || value.physicalPage !== 1) {
    return selected === null && !value.candidates.length ? [] : ['catalogue-null'];
  }
  if (!selected || selected.authorId !== value.ownerId || value.candidates.some((item) => item.provenancePostId !== selected.postId)) return ['catalogue-source'];
  try {
    const variables = native.Variables;
    const scalar = (input) => {
      assert.ok(typeof input === 'string' || typeof input === 'number' && Number.isSafeInteger(input));
      return String(input);
    };
    const id = (input) => {
      const result = scalar(input);
      assert.ok(result.trim() && bytes(result) <= 1024 && !/[\u0000-\u001f\u007f]/.test(result));
      return result;
    };
    const positive = (input) => {
      const result = scalar(input);
      assert.match(result, /^[1-9][0-9]*$/);
      assert.ok(Number.isSafeInteger(Number(result)) && Number(result) <= 1000000000);
      return Number(result);
    };
    assert.deepEqual(envelopeIssues(native, 4 * 1024 * 1024, 16), []);
    assert.equal(id(variables.thread.tid), value.threadId);
    assert.equal(id(variables.thread.authorid), value.ownerId);
    if (variables.page !== undefined) assert.equal(positive(variables.page), 1);
    assert.ok(Array.isArray(variables.postlist) && variables.postlist.length <= 2000);
    const seen = new Set();
    const rows = variables.postlist.map((row) => {
      for (const aliases of [['pid', 'id'], ['number', 'position', 'floor']]) {
        const values = aliases.flatMap((name) => row[name] === undefined || row[name] === null || row[name] === '' ? [] : [scalar(row[name])]);
        assert.ok(values.every((item) => item === values[0]));
      }
      const pid = id(row.pid ?? row.id); const author = id(row.authorid);
      assert.ok(!seen.has(pid)); seen.add(pid);
      if (row.tid !== undefined) assert.equal(id(row.tid), value.threadId);
      for (const name of ['number', 'position', 'floor']) if (row[name] !== undefined && row[name] !== null && row[name] !== '') {
        const floor = positive(row[name]); if (floor === 1) assert.equal(author, value.ownerId);
      }
      const declaration = row.number ?? row.floor;
      return { pid, author, floor: declaration === undefined || declaration === null || declaration === '' ? null : positive(declaration),
        noDeclaration: [row.number, row.floor].every((item) => item === undefined || item === null || !scalar(item).trim()) };
    });
    const first = rows[0]; const source = rows[selected.listedIndex];
    assert.equal(source.pid, selected.postId); assert.equal(source.author, selected.authorId); assert.equal(source.floor, selected.floor);
    const firstQualified = first.author === value.ownerId && (first.noDeclaration || first.floor === 1);
    if (selected.kind === 'first') assert.ok(selected.listedIndex === 0 && firstQualified);
    else if (selected.kind === 'listedSecond') assert.ok(selected.listedIndex === 1 && firstQualified && source.floor !== 2);
    else assert.ok(selected.kind === 'declaredFloorTwo' && source.floor === 2 && rows.filter((row) => row.author === value.ownerId && row.floor === 2).length === 1);
    return [];
  } catch {
    return ['catalogue-native'];
  }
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

const policyLeaves = (value) => value.kind === 'template' ? value.parts : [value];
const uriValues = (uri) => [...uri.path.flatMap(policyLeaves), ...uri.query.map((field) => field.value)];
const policyUri = ({ origin, path, query, queryEncoding }) => ({ origin, path, query, queryEncoding });
function policySurfacesOverlap(left, right) {
  if (left.origin !== right.origin || left.path.length !== right.path.length) return false;
  const accepts = (binding, literal) => {
    if (binding.type === 'positiveInteger') return /^[1-9][0-9]*$/.test(literal) && Number(literal) <= 1000000000;
    if (binding.type === 'action') return literal === 'add' || literal === 'remove';
    return literal.trim().length > 0 && bytes(literal) <= 1024 && !/[\x00-\x1f\x7f/\\?#%]/.test(literal) && !['.', '..'].includes(literal);
  };
  const affixes = (value) => {
    const parts = policyLeaves(value);
    let prefix = '', suffix = '';
    for (const part of parts) {
      if (part.kind !== 'literal') break;
      prefix += part.value;
    }
    for (const part of [...parts].reverse()) {
      if (part.kind !== 'literal') break;
      suffix = part.value + suffix;
    }
    return [prefix, suffix];
  };
  return left.path.every((part, index) => {
    const other = right.path[index];
    if (part.kind === 'template' || other.kind === 'template') {
      // Only incompatible fixed edges prove disjointness; variable interiors remain conservative.
      const [prefix, suffix] = affixes(part), [otherPrefix, otherSuffix] = affixes(other);
      if (part.kind === 'literal') return part.value.startsWith(otherPrefix) && part.value.endsWith(otherSuffix);
      if (other.kind === 'literal') return other.value.startsWith(prefix) && other.value.endsWith(suffix);
      return (prefix.startsWith(otherPrefix) || otherPrefix.startsWith(prefix)) &&
        (suffix.endsWith(otherSuffix) || otherSuffix.endsWith(suffix));
    }
    if (part.kind === 'literal' && other.kind === 'literal') return part.value === other.value;
    if (part.kind === 'literal') return accepts(other, part.value);
    if (other.kind === 'literal') return accepts(part, other.value);
    return !([part.type, other.type].includes('positiveInteger') && [part.type, other.type].includes('action'));
  });
}
const policyRuleSurfaces = (rule) => [
  { role: 'primary', uri: rule },
  ...(rule.referrer ? [{ role: 'referrer', uri: rule.referrer }] : []),
  ...rule.redirects.map((redirect) => ({ role: 'redirect', uri: redirect.destination })),
];
const immutablePolicyUri = (uri) => uri.path.every((part) => part.kind === 'literal') &&
  uri.query.every((field) => field.value.kind === 'literal' && field.presence === 'required');
const sameReadObservation = (left, right) => left.method === 'GET' && right.method === 'GET' &&
  left.body === null && right.body === null && !left.headers.length && !right.headers.length &&
  left.decode === right.decode && (left.accept ?? null) === (right.accept ?? null) && left.queryEncoding === right.queryEncoding &&
  canonical(left.publicResponseView ?? null) === canonical(right.publicResponseView ?? null) &&
  canonical(left.referrer) === canonical(right.referrer) && canonical(left.redirects) === canonical(right.redirects);
const policyQueriesOverlap = (left, right) => {
  if ([...left.query, ...right.query].some((field) => field.presence === 'when-present')) return true;
  return left.query.length === right.query.length && left.query.every((field, index) => {
    const other = right.query[index];
    return field.name === other.name && policySurfacesOverlap(
      { origin: left.origin, path: [field.value] }, { origin: right.origin, path: [other.value] });
  });
};

const policyDefaults = {
  sourceId, hostMinimum: '1.4.0', homeEnabled: true, legacyRead: false, legacyWrites: [],
  signed: true, delivery: 'local', exactConsent: true, origins: [origin],
};
const publicBookValueAccepts = (value, text) => {
  const prefix = value.prefix ?? '', suffix = value.suffix ?? '';
  return text.startsWith(prefix) && text.endsWith(suffix) && text.length > prefix.length + suffix.length &&
    /^[1-9][0-9]{0,19}$/.test(text.slice(prefix.length, text.length - suffix.length));
};
const publicBookValuesOverlap = (a, b) => {
  if (a.kind === 'literal' && b.kind === 'literal') return a.value === b.value;
  if (a.kind === 'bookId' && b.kind === 'literal') return publicBookValueAccepts(a, b.value);
  if (b.kind === 'bookId' && a.kind === 'literal') return publicBookValueAccepts(b, a.value);
  const ap = a.prefix ?? '', bp = b.prefix ?? '', as = a.suffix ?? '', bs = b.suffix ?? '';
  return (ap.startsWith(bp) || bp.startsWith(ap)) && (as.endsWith(bs) || bs.endsWith(as));
};
const publicBookPolicyValue = (value) => {
  if (value.kind === 'literal') return value;
  const binding = { kind: 'binding', name: 'bookId', type: 'id' };
  return value.prefix || value.suffix ? {
    kind: 'template', parts: [...(value.prefix ? [{ kind: 'literal', value: value.prefix }] : []),
      binding, ...(value.suffix ? [{ kind: 'literal', value: value.suffix }] : [])],
  } : binding;
};
function publicBookPolicyIssues(policy, context) {
  const found = [];
  const routes = policy.recognizedBookUrls?.routes ?? [];
  const privateReads = [policy.account?.read, policy.history?.read, policy.favorites?.read,
    ...[policy.favorites?.add, policy.favorites?.remove].filter(Boolean)
      .flatMap((sequence) => [sequence.stateRead, sequence.verifyRead, sequence.preflight?.request, sequence.mutate])].filter(Boolean);
  for (const route of routes) {
    if (!context.origins.includes(route.origin) || new URL(route.origin).origin !== route.origin) found.push('policy-origin');
    if ([...route.path, ...route.query.map((field) => field.value)].filter((value) => value.kind === 'bookId').length !== 1) found.push('recognition-binding');
    if (route.path.some((value) => value.kind === 'literal' && ['.', '..'].includes(value.value))) found.push('path');
    if (duplicate(route.query.map((field) => field.name))) found.push('duplicate-field');
    for (const read of privateReads) for (const { uri } of policyRuleSurfaces(read)) {
      const overlap = route.origin === uri.origin && route.path.length === uri.path.length && route.path.every((value, index) => {
        const protectedValue = uri.path[index];
        if (protectedValue.kind === 'literal') return value.kind === 'literal' ? value.value === protectedValue.value : publicBookValueAccepts(value, protectedValue.value);
        if (protectedValue.kind === 'filterValue') return true;
        if (protectedValue.kind === 'template') return policySurfacesOverlap(
          { origin: route.origin, path: [publicBookPolicyValue(value)] }, { origin: uri.origin, path: [protectedValue] });
        if (value.kind === 'literal') return policySurfacesOverlap({ origin: route.origin, path: [value] }, { origin: uri.origin, path: [protectedValue] });
        return protectedValue.type !== 'action' && (protectedValue.type !== 'positiveInteger' || /^[0-9]*$/.test(value.prefix + value.suffix));
      });
      const credentialPublicPreflight = credentialFavoriteShape(policy) && read === uri &&
        [policy.favorites.add, policy.favorites.remove].some((sequence) => sequence?.preflight?.request === read) &&
        credentialPublicDetailUri(read, { ...route, path: route.path.map(publicBookPolicyValue), queryEncoding: 'utf-8' });
      if (overlap && !credentialPublicPreflight) found.push('recognition-private');
    }
  }
  for (let first = 0; first < routes.length; first++) for (let second = first + 1; second < routes.length; second++) {
    const a = routes[first], b = routes[second];
    const overlap = a.origin === b.origin && a.path.length === b.path.length && a.path.every((value, index) => publicBookValuesOverlap(value, b.path[index])) &&
      a.query.length === b.query.length && a.query.every((field, index) => field.name === b.query[index].name && publicBookValuesOverlap(field.value, b.query[index].value));
    if (overlap) found.push('recognition-overlap');
  }
  return found;
}

// Contract fixture recognizer, not a browser or the host's native implementation.
function extractBoundFormHiddenField(extract, html, captured, maxBytes) {
  if (extract.kind !== 'htmlBoundFormHiddenField' || typeof html !== 'string' || bytes(html) > maxBytes) throw new Error('bound-form-budget');
  const bound = captured[extract.formId.binding];
  if (typeof bound !== 'string' || !bound.trim() || bytes(bound) > 1024 || /[\x00-\x1f\x7f]/.test(bound)) throw new Error('bound-form-binding');
  const target = extract.formId.prefix + bound + extract.formId.suffix;
  const decode = (text) => text.replace(/&([^;\s&]+);/g, (_, entity) => {
    const named = { amp: '&', quot: '"', apos: "'", lt: '<', gt: '>', nbsp: '\u00a0' };
    if (Object.hasOwn(named, entity)) return named[entity];
    if (!/^#(?:[0-9]+|x[0-9a-f]+)$/i.test(entity)) throw new Error('bound-form-entity');
    const code = Number.parseInt(entity.slice(/^#x/i.test(entity) ? 2 : 1), /^#x/i.test(entity) ? 16 : 10);
    if (!Number.isInteger(code) || code <= 0 || code > 0x10ffff || code >= 0xd800 && code <= 0xdfff) throw new Error('bound-form-entity');
    return String.fromCodePoint(code);
  });
  let offset = 0, currentForm = null, forms = 0, fields = 0, result = null;
  while (offset < html.length) {
    const start = html.indexOf('<', offset);
    if (start < 0) break;
    if (html.startsWith('<!--', start)) {
      const end = html.indexOf('-->', start + 4);
      if (end < 0 || html.slice(start + 4, end).includes('--')) throw new Error('bound-form-comment');
      offset = end + 3; continue;
    }
    if (/^<!doctype\s+html\s*>/i.test(html.slice(start))) {
      offset = html.indexOf('>', start) + 1; continue;
    }
    const open = /^<(\/?)([A-Za-z][A-Za-z0-9:-]*)/.exec(html.slice(start));
    if (!open) throw new Error('bound-form-markup');
    const closing = !!open[1], tag = open[2].toLowerCase(), attributes = new Map();
    let position = start + open[0].length, selfClosing = false;
    for (;;) {
      const space = /^[\t\n\f\r ]*/.exec(html.slice(position))[0]; position += space.length;
      if (html[position] === '>') { position++; break; }
      if (html.startsWith('/>', position)) { selfClosing = true; position += 2; break; }
      if (closing || !space.length) throw new Error('bound-form-attribute');
      const attribute = /^[A-Za-z_:][A-Za-z0-9_.:-]*/.exec(html.slice(position));
      if (!attribute) throw new Error('bound-form-attribute');
      const name = attribute[0].toLowerCase(); position += attribute[0].length;
      if (attributes.has(name)) throw new Error('bound-form-attribute');
      const beforeEquals = position;
      position += /^[\t\n\f\r ]*/.exec(html.slice(position))[0].length;
      let value = '';
      if (html[position] === '=') {
        position++; position += /^[\t\n\f\r ]*/.exec(html.slice(position))[0].length;
        const quote = html[position];
        if (quote === '"' || quote === "'") {
          const end = html.indexOf(quote, position + 1);
          if (end < 0 || html.slice(position + 1, end).includes('<')) throw new Error('bound-form-attribute');
          value = html.slice(position + 1, end); position = end + 1;
        } else {
          const raw = /^[^\t\n\f\r >"'`=<>]+/.exec(html.slice(position));
          if (!raw) throw new Error('bound-form-attribute');
          value = raw[0]; position += raw[0].length;
        }
      }
      else position = beforeEquals;
      attributes.set(name, decode(value));
    }
    offset = position;
    if (['template', 'noscript', 'iframe', 'object', 'xmp', 'noembed', 'plaintext', 'title', 'select', 'svg', 'math'].includes(tag)) throw new Error('bound-form-inert');
    if (['script', 'style', 'textarea'].includes(tag)) {
      if (closing || selfClosing) throw new Error('bound-form-raw-text');
      const end = new RegExp(`</${tag}[\\t\\n\\f\\r ]*>`, 'ig'); end.lastIndex = offset;
      const match = end.exec(html);
      if (!match) throw new Error('bound-form-raw-text');
      offset = match.index + match[0].length; continue;
    }
    if (tag === 'form') {
      if (selfClosing) throw new Error('bound-form-structure');
      if (closing) {
        if (currentForm === null) throw new Error('bound-form-structure');
        currentForm = null;
      } else {
        if (currentForm !== null) throw new Error('bound-form-structure');
        currentForm = attributes.get('id') ?? '';
        if (currentForm === target && ++forms !== 1) throw new Error('bound-form-duplicate');
      }
    } else if (attributes.get('id') === target) throw new Error('bound-form-duplicate');
    if (tag === 'input' && attributes.get('form') === target) throw new Error('bound-form-field');
    if (tag === 'input' && currentForm === target && attributes.get('name') === extract.name) {
      if (closing || attributes.has('form') || ++fields !== 1 || attributes.get('type')?.toLowerCase() !== 'hidden' || !attributes.has('value')) throw new Error('bound-form-field');
      result = attributes.get('value');
    }
  }
  if (currentForm !== null || forms !== 1 || fields !== 1 || !result || /[\x00-\x1f\x7f]/.test(result)) throw new Error('bound-form-structure');
  return result;
}

function credentialFavoriteShape(policy) {
  const favorite = policy.favorites;
  if (!favorite?.writeIdentity) return false;
  if (favorite.nativeRouting?.version !== 1) return false;
  const normalizedSequence = (sequence) => ({ ...sequence, mutate: { ...sequence.mutate,
    headers: sequence.mutate.headers.map((header) => ({ ...header, name: header.name.toLowerCase() })) } });
  if (favorite.add && favorite.remove && canonical(normalizedSequence(favorite.add)) !== canonical(normalizedSequence(favorite.remove))) return false;
  const root = favorite.read.referrer;
  if (!root || root.origin !== favorite.read.origin || root.path.length || root.query.length || root.queryEncoding !== 'utf-8') return false;
  const bookPath = [{ kind: 'literal', value: 'detail' }, { kind: 'binding', name: 'bookId', type: 'id' }];
  const mutatePath = ['inc', 'mem_favorite.php'].map((value) => ({ kind: 'literal', value }));
  return [favorite.add, favorite.remove].filter(Boolean).every((sequence) => {
    const preflight = sequence.preflight, request = preflight?.request, response = preflight?.response;
    const mutation = sequence.mutate, slot = response?.slots[0];
    const fixedPost = (rule) => rule?.method === 'POST' && rule.origin === favorite.read.origin &&
      !rule.query.length && rule.queryEncoding === 'utf-8' && rule.decode === 'utf-8' && rule.cache === 'network-only' &&
      canonical(rule.referrer) === canonical(root) && !rule.redirects.length;
    return canonical(sequence.stateRead) === canonical(favorite.read) && canonical(sequence.verifyRead) === canonical(favorite.read) &&
      fixedPost(request) && !request.headers.length && canonical(request.path) === canonical(bookPath) &&
      canonical(request.body) === canonical({ encoding: 'multipart-utf8', fields: [{ name: 'plxf', value: { kind: 'literal', value: 'getAuthToken' } }] }) &&
      canonical(response.statuses) === '[200]' && response.mediaType === 'text/html' && response.slots.length === 1 && !response.identityAssertions.length &&
      canonical(slot.extract) === canonical({ kind: 'literalMarkers', before: '<JinJing>', after: '</JinJing>' }) &&
      fixedPost(mutation) && mutation.origin === request.origin && canonical(mutation.path) === canonical(mutatePath) && mutation.body === null &&
      mutation.headers.length === 1 && mutation.headers[0].name.toLowerCase() === 'authorization' && mutation.headers[0].prefix === '' && mutation.headers[0].slot === slot.id;
  });
}

function credentialPublicDetailUri(preflight, candidate) {
  // One closed counterpart, not proof that opaque IDs and decorated families are disjoint.
  const publicPath = [{ kind: 'literal', value: 'detail' }, { kind: 'template', parts: [
    { kind: 'binding', name: 'bookId', type: 'id' }, { kind: 'literal', value: '.html' }] }];
  return candidate.origin === preflight.origin && candidate.queryEncoding === 'utf-8' && !candidate.query.length &&
    (canonical(policyUri(candidate)) === canonical(policyUri(preflight)) || canonical(candidate.path) === canonical(publicPath));
}

function jsonFavoriteReadPreflight(favorite, sequence) {
  if (!favorite?.nativeRouting || favorite.writeIdentity || !sequence?.preflight ||
    canonical(favorite.read.publicResponseView ?? null) !== canonical({ version: 1, profile: 'discuz-mobile' }) ||
    canonical(sequence.stateRead) !== canonical(favorite.read) || canonical(sequence.verifyRead) !== canonical(favorite.read)) return false;
  const read = favorite.read;
  if (policyRuleSurfaces(read).some(({ uri }) => uri.path.some((value) => value.kind === 'template') || uri.query.some((field) => field.presence !== 'required') ||
    uriValues(uri).some((value) => value.kind !== 'literal' && (value.kind !== 'binding' ||
      !['accountId', 'page'].includes(value.name) || value.type !== (value.name === 'page' ? 'positiveInteger' : 'id'))))) return false;
  const firstPage = (value) => value.kind === 'binding' && value.name === 'page' ? { kind: 'literal', value: '1' } : value;
  const firstUri = (uri) => ({ ...uri, path: uri.path.map(firstPage), query: uri.query.map((field) => ({ ...field, value: firstPage(field.value) })) });
  const expected = { ...read, ...firstUri(policyUri(read)), referrer: read.referrer && firstUri(read.referrer),
    redirects: read.redirects.map((redirect) => ({ ...redirect, destination: firstUri(redirect.destination) })) };
  delete expected.accept; delete expected.publicResponseView;
  const response = sequence.preflight.response;
  return canonical(sequence.preflight.request) === canonical(expected) && response.mediaType === 'application/json' &&
    canonical(response.statuses) === '[200]' && response.maxFields === 2 &&
    response.slots.length === 1 && canonical(response.slots[0].extract) === canonical({ kind: 'jsonStringField', path: ['Variables', 'formhash'] }) &&
    response.identityAssertions.length === 1 && response.identityAssertions[0].binding === 'accountId' &&
    canonical(response.identityAssertions[0].extract) === canonical({ kind: 'jsonStringField', path: ['Variables', 'member_uid'] });
}
function policyIssues(policy, supplied = {}) {
  const context = { ...policyDefaults, ...supplied };
  const found = envelopeIssues(policy, 256 * 1024, 16);
  const stages = [];
  const credentialBound = policy.favorites?.writeIdentity?.version === 1 && policy.favorites.writeIdentity.mode === 'credential-bound';
  const closedCredentialShape = credentialBound && credentialFavoriteShape(policy);
  if (credentialBound && !closedCredentialShape) found.push('credential-write-shape');
  if (policy.sourceId !== context.sourceId) found.push('policy-source');
  const [core, prerelease] = context.hostMinimum.split('+')[0].split('-');
  const minimum = core.split('.').map(Number);
  if (minimum[0] < 1 || minimum[0] === 1 && (minimum[1] < 4 || minimum[1] === 4 && minimum[2] === 0 && prerelease)) found.push('host-floor');
  if (policy.home && !context.homeEnabled) found.push('home-grant');
  if (policy.favorites && (context.legacyRead || context.legacyWrites.length)) found.push('legacy-overlap');
  if (!context.signed && (context.delivery !== 'local' || !context.exactConsent)) found.push('unsigned-trust');
  if (![policy.home, policy.account, policy.history, policy.favorites, policy.forum, policy.nativeReads, policy.recognizedBookUrls].some(Boolean)) found.push('empty-policy');
  if ((policy.history || policy.favorites) && !policy.account) found.push('account-grant');
  const updates = (policy.nativeReads?.routes ?? []).filter((route) => route.operation === 'update.check');
  const updateRouting = context.updateCheck?.nativeRouting?.version === 1;
  if (updateRouting ? updates.length !== 1 : updates.length !== 0) found.push('native-update-routing');
  for (const update of updates) {
    if (update.read.redirects.length || (policy.nativeReads.routes.filter((route) => route.operation === 'directory.read' &&
      canonical(route.read) === canonical(update.read))).length !== 1) found.push('native-update-routing');
  }
  const bindingTypes = { bookId: 'id', chapterId: 'id', recordId: 'id', accountId: 'id', authorId: 'id', cursor: 'cursor', page: 'positiveInteger', threadId: 'id', ownerId: 'id', pid: 'id', action: 'action', directoryGroup: 'id', directoryBookId: 'id', directoryChapterId: 'id' };
  const binding = (value) => {
    if (value.kind === 'binding' && bindingTypes[value.name] !== value.type) found.push('binding-type');
    if (value.kind === 'literal' && bytes(value.value) > 1024) found.push('literal-bytes');
  };
  const uri = (value, templates = false) => {
    if (!context.origins.includes(value.origin)) found.push('policy-origin');
    const parsed = new URL(value.origin);
    if (parsed.origin !== value.origin || parsed.username || parsed.password || parsed.hash) found.push('policy-origin');
    for (const segment of value.path) {
      for (const part of policyLeaves(segment)) binding(part);
      if (segment.kind === 'template' && (!templates || !segment.parts.some((part) => ['binding', 'filterValue'].includes(part.kind)) ||
        segment.parts.some((part) => part.kind === 'literal' && !/^[A-Za-z0-9._~-]{1,64}$/.test(part.value)) ||
        segment.parts.slice(1).some((part, index) => part.kind !== 'literal' && segment.parts[index].kind !== 'literal' &&
          (part.kind !== 'filterValue' || segment.parts[index].kind !== 'filterValue')))) found.push('native-binding');
      if (segment.kind === 'literal' && ['.', '..'].includes(segment.value)) found.push('path');
    }
    if (duplicate(value.query.map((field) => field.name))) found.push('duplicate-field');
    for (const field of value.query) {
      binding(field.value);
      if (field.presence === 'when-present' && !(field.value.kind === 'binding' && field.value.name === 'cursor')) found.push('presence');
    }
  };
  const request = (operation, rule, readEvidence = false, nativeRead = false, route = null, action = null, writeRole = null) => {
    const sequence = action && policy.favorites?.[action];
    const readPreflight = writeRole === 'preflight' && jsonFavoriteReadPreflight(policy.favorites, sequence) ? sequence.preflight : null;
    stages.push({ rule, readEvidence, nativeRead, route, action, writeRole, readPreflight });
    const templates = !!route;
    uri(rule, templates);
    if (rule.referrer) uri(rule.referrer, templates);
    for (const redirect of rule.redirects) uri(redirect.destination, templates);
    if (!route && policyRuleSurfaces(rule).some(({ uri: surface }) => uriValues(surface).some((value) => value.kind === 'binding' && value.name === 'authorId'))) found.push('native-binding');
    const mobilePath = ['api', 'mobile', 'index.php'].map((value) => ({ kind: 'literal', value }));
    const profileSurfaces = policyRuleSurfaces(rule).filter(({ role, uri: surface }) => role !== 'referrer' &&
      policySurfacesOverlap(surface, { origin: surface.origin, path: mobilePath }) && surface.query.some((field) =>
        field.name === 'module' && policySurfacesOverlap({ origin: surface.origin, path: [field.value] },
          { origin: surface.origin, path: [{ kind: 'literal', value: 'profile' }] })));
    if (profileSurfaces.length && (operation !== 'account.read' || profileSurfaces.some(({ role }) => role !== 'primary') ||
      !rule.publicResponseView || canonical(rule.query) !== canonical([
        { name: 'module', value: { kind: 'literal', value: 'profile' }, presence: 'required' },
        { name: 'version', value: { kind: 'literal', value: '1' }, presence: 'required' },
      ]))) found.push('public-response-view');
    if (rule.publicResponseView) {
      const requiredLiteral = (name, values) => rule.query.filter((field) => field.name === name).length === 1 &&
        rule.query.some((field) => field.name === name && field.presence === 'required' && field.value.kind === 'literal' && values.includes(field.value.value));
      if (rule.method !== 'GET' || rule.body !== null || rule.headers.length || rule.redirects.length ||
        canonical(rule.path) !== canonical(mobilePath) ||
        rule.accept !== 'application/json' || !['auto', 'utf-8'].includes(rule.decode) || rule.queryEncoding !== 'utf-8' ||
        !requiredLiteral('module', ['forumdisplay', 'myfavthread', 'viewthread', 'profile']) ||
        !(requiredLiteral('version', ['1']) || requiredLiteral('module', ['forumdisplay']) && requiredLiteral('version', ['4']))) found.push('public-response-view');
    }
    if (rule.body) {
      if (duplicate(rule.body.fields.map((field) => field.name.replace(/\[\]$/, '')))) found.push('duplicate-field');
      for (const field of rule.body.fields) binding(field.value);
    }
    if (duplicate(rule.headers.map((header) => header.name.toLowerCase()))) found.push('header');
    for (const header of rule.headers) {
      if (header.name.toLowerCase() === 'authorization' && !context.signed && !closedCredentialShape) found.push('header');
      if (/^(cookie|set-cookie|host|origin|referer|user-agent|content-length|content-type|connection|proxy-.*|sec-.*|transfer-encoding|te|trailer|upgrade|keep-alive)$/i.test(header.name) ||
        /[\r\n\0]/.test(header.prefix)) found.push('header');
    }
  };
  const secretUses = (rule) => [...rule.headers.map((header) => header.slot), ...(rule.body?.fields ?? [])
    .filter((field) => field.value.kind === 'secret').map((field) => field.value.slot)];
  for (const [operation, read, readEvidence] of [['account.read', policy.account?.read, false],
    ['history.read', policy.history?.read, false], ['favorites.read', policy.favorites?.read, true]]) {
    if (read) request(operation, read, readEvidence, true);
  }
  const nativeBindings = {
    'home.read': ['page', 'cursor'], 'detail.read': ['bookId'], 'directory.read': ['bookId'], 'update.check': ['bookId'],
    'search.read': ['page'], 'search.author': ['authorId', 'page'],
    'chapter.read': ['bookId', 'chapterId', 'page'], 'forum.page': ['bookId', 'threadId', 'page'],
    'forum.resolve': ['bookId', 'threadId', 'pid'],
    'forum.boundary': ['bookId', 'threadId', 'ownerId', 'page'],
  };
  const homeDefaults = new Map();
  for (const route of policy.nativeReads?.routes ?? []) {
    request(route.operation, route.read, false, true, route);
    const hasFilters = ['home.read', 'search.read'].includes(route.operation);
    if (route.operation === 'home.read' && !policy.home || route.operation.startsWith('forum.') && !policy.forum) found.push('native-grant');
    if (duplicate(route.filters.map((filter) => filter.id)) || !hasFilters && route.filters.length) found.push('native-binding');
    const names = uriValues(route.read).filter((value) => value.kind === 'binding').map((value) => value.name);
    const required = {
      'detail.read': ['bookId'], 'directory.read': ['bookId'], 'update.check': ['bookId'], 'chapter.read': ['bookId'],
      'search.author': ['authorId', 'page'],
      'forum.page': ['threadId', 'page'], 'forum.resolve': ['threadId', 'pid'],
      'forum.boundary': ['threadId', 'ownerId', 'page'],
    };
    if (route.directoryChapter) {
      if (!policy.nativeReads.routes.some((other) => other.operation === 'directory.read' &&
          (route.directoryChapter.family !== 'esjzone' || other.read.origin === route.read.origin)) ||
        route.read.referrer?.origin !== route.read.origin) found.push('native-binding');
    } else if ((required[route.operation] ?? []).some((name) => !names.includes(name)) ||
      route.operation === 'home.read' && !names.some((name) => ['page', 'cursor'].includes(name)) ||
      route.operation === 'chapter.read' && !names.some((name) => ['page', 'chapterId'].includes(name))) found.push('native-binding');
    if (route.operation === 'search.read' && (!names.includes('page') || !route.read.path.some((part) => part.kind === 'literal' && part.value === route.searchValue) ||
      ['.', '..'].includes(route.searchValue) || !policy.nativeReads.routes.some((other) => other.operation === 'home.read' && canonical(other.read) === canonical(route.read)))) found.push('native-binding');
    const defaults = [...route.filters.map((filter) => [filter.id, filter.defaultValue]),
      ...policyRuleSurfaces(route.read).flatMap(({ uri }) => uriValues(uri))
        .filter((value) => value.kind === 'filterValue').map((value) => [value.id, value.defaultValue])];
    const byId = new Map();
    for (const [id, value] of defaults) {
      if (byId.has(id) && byId.get(id) !== value) found.push('native-binding');
      byId.set(id, value);
    }
    if (byId.size > 16) found.push('native-binding');
    if (route.operation === 'home.read') for (const [id, value] of byId) {
      if (homeDefaults.has(id) && homeDefaults.get(id) !== value) found.push('native-binding');
      homeDefaults.set(id, value);
    }
    for (const { uri: surface } of policyRuleSurfaces(route.read)) {
      for (const value of uriValues(surface)) {
        const available = route.directoryChapter?.family === 'esjzone' ? ['bookId', 'directoryBookId', 'chapterId'] :
          route.directoryChapter ? ['directoryGroup', 'directoryBookId', 'directoryChapterId'] : nativeBindings[route.operation];
        if (value.kind === 'binding' && !available.includes(value.name) ||
          value.kind === 'filterValue' && !hasFilters) found.push('native-binding');
      }
    }
  }
  if (credentialBound && [policy.favorites.read, ...[policy.favorites.add, policy.favorites.remove].filter(Boolean)
    .flatMap((sequence) => [sequence.stateRead, sequence.verifyRead, sequence.preflight?.request, sequence.mutate]).filter(Boolean)]
    .some((rule) => [...policyRuleSurfaces(rule).flatMap(({ uri }) => uriValues(uri)), ...(rule.body?.fields ?? []).map((field) => field.value)]
      .some((value) => value.kind === 'binding' && value.name === 'accountId'))) found.push('credential-write-shape');
  for (const [action, sequence] of [['add', policy.favorites?.add], ['remove', policy.favorites?.remove]].filter(([, sequence]) => sequence)) {
    const inherited = (rule) => policy.favorites.nativeRouting?.version === 1 && canonical(rule) === canonical(policy.favorites.read);
    request(`favorites.${action}.stateRead`, sequence.stateRead, true, inherited(sequence.stateRead));
    request(`favorites.${action}.verifyRead`, sequence.verifyRead, true, inherited(sequence.verifyRead));
    request(`favorites.${action}.mutate`, sequence.mutate, false, false, null, action, 'mutate');
    const used = secretUses(sequence.mutate);
    const slots = sequence.preflight?.response.slots ?? [];
    if (duplicate(slots.map((slot) => slot.id)) || duplicate(used) || used.length !== slots.length ||
      slots.some((slot) => !used.includes(slot.id))) found.push('slot-use');
    if (sequence.preflight) {
      request(`favorites.${action}.preflight`, sequence.preflight.request, false, false, null, action, 'preflight');
      if (secretUses(sequence.preflight.request).length) found.push('preflight-secret');
      if (slots.length + sequence.preflight.response.identityAssertions.length > sequence.preflight.response.maxFields) found.push('extraction-fields');
      if (duplicate(sequence.preflight.response.identityAssertions.map((item) => item.binding))) found.push('extraction-fields');
      const response = sequence.preflight.response;
      if (credentialBound ? response.identityAssertions.length !== 0 :
        !response.identityAssertions.some((item) => item.binding === 'accountId')) found.push('extraction-fields');
      for (const item of [...slots, ...response.identityAssertions]) {
        if (item.extract.kind === 'jsonStringField' && response.mediaType !== 'application/json' ||
          ['htmlHiddenField', 'htmlBoundFormHiddenField'].includes(item.extract.kind) && response.mediaType !== 'text/html') found.push('extract-format');
      }
    }
  }
  for (const stage of stages.filter((stage) => !stage.nativeRead || !policy.nativeReads?.routes.some((route) => route.read === stage.rule))) {
    if (policyRuleSurfaces(stage.rule).some(({ uri: surface }) => [...surface.path, ...surface.query.map((field) => field.value)].some((value) => value.kind === 'filterValue'))) found.push('native-binding');
  }
  for (let first = 0; first < stages.length; first++) {
    for (let second = first + 1; second < stages.length; second++) {
      const left = stages[first];
      const right = stages[second];
      for (const a of policyRuleSurfaces(left.rule)) for (const b of policyRuleSurfaces(right.rule)) {
        if (!policySurfacesOverlap(a.uri, b.uri)) continue;
        if (left.route?.directoryChapter?.family === 'wenku8' || right.route?.directoryChapter?.family === 'wenku8') { found.push('surface-overlap'); continue; }
        const favoriteReuse = left.readEvidence && right.readEvidence && canonical(left.rule) === canonical(right.rule);
        const sharedReferrer = (left.nativeRead || left.readEvidence) && (right.nativeRead || right.readEvidence) &&
          a.role === 'referrer' && b.role === 'referrer' && immutablePolicyUri(a.uri) && canonical(a.uri) === canonical(b.uri);
        const sharedPrimary = left.nativeRead && right.nativeRead && a.role === 'primary' && b.role === 'primary' &&
          (!policyQueriesOverlap(a.uri, b.uri) || sameReadObservation(left.rule, right.rule));
        const sameBookReferrer = ((left.route?.operation === 'chapter.read' && a.role === 'referrer' &&
          ['detail.read', 'directory.read', 'update.check'].includes(right.route?.operation) && b.role === 'primary') ||
          (right.route?.operation === 'chapter.read' && b.role === 'referrer' &&
            ['detail.read', 'directory.read', 'update.check'].includes(left.route?.operation) && a.role === 'primary')) &&
          !left.rule.redirects.length && !right.rule.redirects.length && canonical(policyUri(a.uri)) === canonical(policyUri(b.uri)) &&
          a.uri.query.every((field) => field.presence === 'required') &&
          uriValues(a.uri).filter((value) => value.kind !== 'literal').length === 1 &&
          uriValues(a.uri).some((value) => value.kind === 'binding' && value.name === 'bookId');
        const nativeWritePrimary = policy.favorites?.nativeRouting?.version === 1 && left.writeRole && right.writeRole &&
          a.role === 'primary' && b.role === 'primary' && (left.action !== right.action
            ? [...a.uri.query, ...b.uri.query].every((field) => field.presence === 'required') && !policyQueriesOverlap(a.uri, b.uri)
            : left.writeRole !== right.writeRole && (() => {
              const preflight = left.writeRole === 'preflight' ? left.rule : right.rule;
              const mutation = left.writeRole === 'mutate' ? left.rule : right.rule;
              return preflight.method === 'GET' && mutation.method === 'POST' && preflight.body === null && !preflight.headers.length &&
                !preflight.redirects.length && canonical(policyUri(preflight)) === canonical(policyUri(mutation)) &&
                preflight.decode === mutation.decode && preflight.cache === mutation.cache && canonical(preflight.referrer) === canonical(mutation.referrer);
            })());
        const authorWritePrimary = policy.favorites?.nativeRouting?.version === 1 && a.role === 'primary' && b.role === 'primary' &&
          ((left.nativeRead && left.route?.operation === 'search.author' && right.writeRole && !right.readPreflight) ||
            (right.nativeRead && right.route?.operation === 'search.author' && left.writeRole && !left.readPreflight)) &&
          [...a.uri.query, ...b.uri.query].every((field) => field.presence === 'required') &&
          a.uri.query.some((field) => field.value.kind === 'literal' && b.uri.query.some((other) =>
            other.name === field.name && other.value.kind === 'literal' && other.value.value !== field.value.value));
        const credentialBookRead = (preflight, read) => closedCredentialShape && preflight.writeRole === 'preflight' && read.nativeRead &&
          ['detail.read', 'directory.read', 'update.check'].includes(read.route?.operation) && read.rule.method === 'GET' &&
          read.rule.body === null && !read.rule.headers.length && !read.rule.redirects.length &&
          (read.rule.referrer === null || read.rule.referrer.origin === read.rule.origin && !read.rule.referrer.path.length &&
            !read.rule.referrer.query.length && read.rule.referrer.queryEncoding === 'utf-8') &&
          credentialPublicDetailUri(preflight.rule, read.rule);
        const credentialPrimary = closedCredentialShape && a.role === 'primary' && b.role === 'primary' &&
          (left.writeRole && right.writeRole && left.action !== right.action && left.rule.method === right.rule.method &&
            canonical(policyUri(left.rule)) === canonical(policyUri(right.rule)) || credentialBookRead(left, right) || credentialBookRead(right, left));
        const credentialChapterReferrer = (preflight, read) => closedCredentialShape && preflight.writeRole === 'preflight' && read.nativeRead &&
          read.route?.operation === 'chapter.read' && read.route.directoryChapter?.family !== 'wenku8' && read.rule.method === 'GET' && read.rule.body === null &&
          !read.rule.headers.length && !read.rule.redirects.length && read.rule.referrer !== null &&
          credentialPublicDetailUri(preflight.rule, read.rule.referrer);
        const credentialReferrer = a.role === 'primary' && b.role === 'referrer' && credentialChapterReferrer(left, right) ||
          b.role === 'primary' && a.role === 'referrer' && credentialChapterReferrer(right, left);
        const credentialRoot = closedCredentialShape && a.role === 'referrer' && b.role === 'referrer' &&
          (left.writeRole || right.writeRole) && (left.nativeRead || left.readEvidence || left.writeRole) &&
          (right.nativeRead || right.readEvidence || right.writeRole) &&
          canonical(a.uri) === canonical(policy.favorites.read.referrer) && canonical(a.uri) === canonical(b.uri);
        const jsonReadFamily = (preflight, read) => preflight.readPreflight && read.nativeRead &&
          policySurfacesOverlap(policy.favorites.read, read.rule) &&
          (!policyQueriesOverlap(policy.favorites.read, read.rule) || sameReadObservation(policy.favorites.read, read.rule));
        const jsonReadPrimary = a.role === 'primary' && b.role === 'primary' &&
          (jsonReadFamily(left, right) || jsonReadFamily(right, left) || left.readPreflight && right.readPreflight &&
            canonical(left.readPreflight) === canonical(right.readPreflight));
        const jsonReadRoot = (preflight, read, first, second) => preflight.readPreflight &&
          first.origin === policy.favorites.read.origin && !first.path.length && !first.query.length && first.queryEncoding === 'utf-8' &&
          canonical(first) === canonical(policy.favorites.read.referrer) && canonical(first) === canonical(second) &&
          (read.nativeRead || read.readEvidence || read.readPreflight && canonical(preflight.readPreflight) === canonical(read.readPreflight));
        const jsonRootReferrer = a.role === 'referrer' && b.role === 'referrer' &&
          (jsonReadRoot(left, right, a.uri, b.uri) || jsonReadRoot(right, left, b.uri, a.uri));
        if (!(favoriteReuse || sharedReferrer || sharedPrimary || sameBookReferrer || nativeWritePrimary || authorWritePrimary || credentialPrimary || credentialReferrer || credentialRoot || jsonReadPrimary || jsonRootReferrer)) found.push('surface-overlap');
      }
    }
  }
  found.push(...publicBookPolicyIssues(policy, context));
  if (context.nativeAuthorObservation) {
    const { captured, requestInputs, lineage, requestUrl } = context.nativeAuthorObservation;
    const rule = policy.nativeReads.routes.find((route) => route.operation === 'search.author').read;
    const request = { method: 'GET', url: requestUrl ?? expandedUri(rule, requestInputs), cache: 'network-only', decode: rule.decode,
      referrer: rule.referrer ? expandedUri(rule.referrer, requestInputs) : null, encoding: null, fields: null,
      headers: rule.accept ? [['accept', rule.accept]] : [] };
    if (!nativeReadMatch(policy, 'search.author', captured, request)) found.push('native-author-observation');
    const cursor = captured.cursor ?? null;
    if (cursor === null ? captured.page !== 1 : !lineage || lineage.cursor !== cursor || lineage.page !== captured.page ||
      lineage.sourceId !== policy.sourceId || lineage.kind !== 'author' || lineage.authorId !== captured.authorId ||
      lineage.ownerLease !== captured.ownerLease || lineage.requestId !== captured.lineageRequestId || lineage.consumed) found.push('native-author-observation');
  }
  if (context.boundFormObservation) {
    const { action, html, captured, expected } = context.boundFormObservation;
    const response = policy.favorites[action].preflight.response;
    try {
      const value = extractBoundFormHiddenField(response.slots[0].extract, html, captured, response.maxBytes);
      if (value !== expected) found.push('bound-form-observation');
    } catch { found.push('bound-form-observation'); }
  }
  if (context.ordinaryAuthorRequest && !ordinarySourcePolicyAllows(policy, context.ordinaryAuthorRequest)) found.push('ordinary-author-observation');
  return [...new Set(found)];
}
for (const item of policies.cases) {
  test(`source policy ${item.expect}: ${item.name}`, () => {
    const validate = validators['source-policy-v1'];
    assert.equal(validate(item.value), item.expect !== 'invalid', ajv.errorsText(validate.errors));
    if (item.expect === 'valid') assert.deepEqual(policyIssues(item.value, item.context), []);
    if (item.expect === 'semantic-invalid') {
      const found = policyIssues(item.value, item.context);
      for (const issue of item.issues) assert.ok(found.includes(issue), `${issue} missing in ${found}`);
    }
  });
}
const fixture = (name) => structuredClone(wire.cases.find((item) => item.name === name).value);
const fullPolicy = () => structuredClone(policies.cases[0].value);

const currentMemberProfileRead = () => structuredClone(policies.cases.find((item) =>
  item.name === 'native-current-member-profile-account-read').value.account.read);
for (const path of [['history', 'read'], ['favorites', 'read'],
  ...['add', 'remove'].flatMap((action) => ['stateRead', 'verifyRead'].map((role) => ['favorites', action, role]))]) {
  for (const withView of [true, false]) test(`current-member profile denies ${path.join('.')} ${withView ? 'with' : 'without'} view`, () => {
    const policy = fullPolicy(); const read = currentMemberProfileRead();
    if (!withView) delete read.publicResponseView;
    path.slice(0, -1).reduce((parent, key) => parent[key], policy)[path.at(-1)] = read;
    assert.equal(validators['source-policy-v1'](policy), true);
    assert.ok(policyIssues(policy).includes('public-response-view'));
  });
}
for (const operation of ['home.read', 'search.read', 'search.author', 'detail.read', 'directory.read', 'update.check',
  'chapter.read', 'forum.page', 'forum.resolve', 'forum.boundary']) {
  for (const withView of [true, false]) test(`current-member profile denies native ${operation} ${withView ? 'with' : 'without'} view`, () => {
    const policy = fullPolicy(); const read = currentMemberProfileRead();
    if (!withView) delete read.publicResponseView;
    const route = { operation, read, filters: [] };
    if (operation === 'search.read') Object.assign(route, { searchKinds: ['keyword'], searchValue: 'api' });
    policy.nativeReads = { version: 1, routes: [route] };
    assert.equal(validators['source-policy-v1'](policy), true);
    assert.ok(policyIssues(policy).includes('public-response-view'));
  });
}
for (const action of ['add', 'remove']) for (const role of ['preflight', 'mutate']) {
  test(`current-member profile denies raw favorites.${action}.${role}`, () => {
    const policy = fullPolicy(); const read = currentMemberProfileRead();
    delete read.accept; delete read.publicResponseView;
    if (role === 'preflight') policy.favorites[action].preflight.request = read;
    else {
      const mutation = policy.favorites[action].mutate;
      Object.assign(mutation, policyUri(read), { decode: read.decode, referrer: read.referrer, redirects: read.redirects });
    }
    assert.equal(validators['source-policy-v1'](policy), true);
    assert.ok(policyIssues(policy).includes('public-response-view'));
  });
}
for (const role of ['referrer', 'redirect']) for (const bound of [false, true]) {
  test(`current-member profile ${role === 'referrer' ? 'preserves nonfetching' : 'denies raw'} ${role} with ${bound ? 'bound' : 'literal'} module`, () => {
    const policy = fullPolicy(); const uri = policyUri(currentMemberProfileRead());
    if (bound) uri.query[0].value = { kind: 'binding', name: 'accountId', type: 'id' };
    if (role === 'referrer') policy.account.read.referrer = uri;
    else policy.account.read.redirects = [{ method: 'GET', destination: uri }];
    assert.equal(validators['source-policy-v1'](policy), true);
    const issues = policyIssues(policy);
    if (role === 'referrer') assert.deepEqual(issues, []);
    else assert.ok(issues.includes('public-response-view'));
  });
}
test('current-member profile preserves existing three-module public-view admission and API bounds', () => {
  const base = policies.cases.find((item) => item.name === 'native-discuz-public-response-view').value;
  assert.deepEqual(policyIssues(base), []);
  for (const module of ['forumdisplay', 'myfavthread', 'viewthread']) for (const version of ['1', '2', '4']) {
    const policy = fullPolicy(); const read = currentMemberProfileRead();
    read.query[0].value.value = module; read.query[1].value.value = version;
    policy.account.read = read;
    assert.equal(validators['source-policy-v1'](policy), true);
    const issues = policyIssues(policy);
    if (version === '1' || module === 'forumdisplay' && version === '4') assert.deepEqual(issues, []);
    else assert.ok(issues.includes('public-response-view'));
  }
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

test('effective grant fingerprint covers all policies, limits, extraction and publisher, not asset filename', () => {
  const policy = fullPolicy();
  const manifest = { sourceId, network: [origin], home: true };
  const original = fingerprint(manifest, policy, 'publisher-a');
  const reversed = Object.fromEntries(Object.entries(policy).reverse());
  assert.equal(fingerprint(manifest, reversed, 'publisher-a'), original);
  const changes = [
    (value) => { value.favorites.remove = null; },
    (value) => { value.favorites.add.mutate.path[0].value = 'other'; },
    (value) => { value.favorites.add.preflight.response.slots[0].lifetimeMs++; },
    (value) => { value.favorites.add.preflight.response.slots[0].extract.path = ['different']; },
    (value) => { value.forum.limits.deadlineMs--; },
    (value) => { value.favorites.add.verifyRead.query[0].value.name = 'accountId'; },
  ];
  for (const change of changes) {
    const changed = structuredClone(policy); change(changed);
    assert.notEqual(fingerprint(manifest, changed, 'publisher-a'), original);
  }
  assert.notEqual(fingerprint(manifest, policy, 'publisher-b'), original);
  assert.notEqual(fingerprint({ ...manifest, network: [origin, 'https://other.example'] }, policy, 'publisher-a'), original);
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
function reservedSurface(rule, rawUrl) {
  if (/%(?:2f|5c|25)/i.test(rawUrl) || /(?:^|\/)\.{1,2}(?:\/|\?|$)/.test(rawUrl)) return true;
  const url = new URL(rawUrl);
  if (url.origin !== rule.origin) return false;
  const segments = url.pathname.slice(1).split('/').map((part) => decodeURIComponent(part));
  if (rule.path.length === 0) return url.pathname === '/';
  return segments.length === rule.path.length && rule.path.every((part, index) =>
    part.kind === 'literal' ? segments[index] === part.value : segments[index].length > 0);
}
test('protected typed routes deny ordinary calls even with alternate methods or unrelated bound book', () => {
  const read = fullPolicy().favorites.read;
  for (const method of ['GET', 'HEAD', 'POST']) {
    assert.equal(reservedSurface(read, `${origin}/favorites/42?extra=escape`), true, method);
  }
  const mutate = fullPolicy().favorites.add.mutate;
  assert.equal(reservedSurface(mutate, `${origin}/favorite-add?method=get`), true);
  assert.equal(reservedSurface(mutate, `${origin}/favorite-add`), true);
  assert.equal(reservedSurface(read, `${origin}/favorites/a%2Fb`), true);
  assert.equal(reservedSurface(mutate, `${origin}/%66avorite-add`), true);
  assert.equal(reservedSurface(mutate, `${origin}/%2566avorite-add`), true);
  assert.equal(reservedSurface(mutate, `${origin}/search`), false);
});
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
// actual host HTML extraction and secret zeroization require downstream evidence.
function extractJsonSlots(sequence, response, captured, lease) {
  const rule = sequence.preflight.response;
  if (!rule.statuses.includes(response.status) || response.mediaType !== rule.mediaType || bytes(response.text) > rule.maxBytes) throw new Error('response-rule');
  if (lease.credentialRevision !== captured.credentialRevision || lease.accountId !== captured.accountId ||
    lease.bookId !== captured.bookId || lease.sourceId !== captured.sourceId || lease.action !== captured.action ||
    lease.packageId !== captured.packageId || lease.grant !== captured.grant || lease.nonce !== captured.nonce) throw new Error('retired-lease');
  // These vectors intentionally use a flat JSON object. A real parser must reject
  // duplicate keys at every level before building its tree.
  const keys = [...response.text.matchAll(/"((?:[^"\\]|\\.)*)"\s*:/g)].map((match) => JSON.parse(`"${match[1]}"`));
  if (duplicate(keys)) throw new Error('duplicate-json-field');
  const value = JSON.parse(response.text);
  const field = (extract, maximum) => {
    if (extract.kind !== 'jsonStringField') throw new Error('non-fixture-extractor');
    let selected = value;
    for (const key of extract.path) {
      if (!selected || typeof selected !== 'object' || Array.isArray(selected) || !Object.hasOwn(selected, key)) throw new Error('missing-field');
      selected = selected[key];
    }
    if (typeof selected !== 'string' || !selected || /[\r\n\0]/.test(selected) || bytes(selected) > maximum) throw new Error('field-limit');
    return selected;
  };
  for (const assertion of rule.identityAssertions) if (field(assertion.extract, assertion.maxBytes) !== captured[assertion.binding]) throw new Error('identity-assertion');
  return new Map(rule.slots.map((slot) => [slot.id, { value: field(slot.extract, slot.maxBytes), expiresAt: response.now + slot.lifetimeMs, used: false }]));
}
test('native slots reject swapped identities, excess bytes, duplicate fields and expired/single-use replay', () => {
  const sequence = fullPolicy().favorites.add;
  const captured = { sourceId, bookId: 'book7', accountId: 'account1', action: 'add', packageId: 'archive1', grant: 'grant1', nonce: 'nonce1', credentialRevision: 3 };
  const response = { status: 200, mediaType: 'application/json', now: 1000, text: '{"token":"synthetic-slot","book":"book7","account":"account1"}' };
  const slots = extractJsonSlots(sequence, response, captured, captured);
  assert.equal(slots.get('csrf').value, 'synthetic-slot');
  for (const text of [
    '{"token":"one","token":"two","book":"book7","account":"account1"}',
    '{"token":"x","book":"book8","account":"account1"}',
    '{"token":"x","book":"book7","account":"other"}',
    JSON.stringify({ token: '界'.repeat(100), book: 'book7', account: 'account1' }),
  ]) assert.throws(() => extractJsonSlots(sequence, { ...response, text }, captured, captured));
  for (const key of ['sourceId', 'bookId', 'accountId', 'action', 'packageId', 'grant', 'nonce', 'credentialRevision']) {
    assert.throws(() => extractJsonSlots(sequence, response, captured, { ...captured, [key]: 'replacement' }));
  }
  const consume = (now, registry = slots) => {
    const slot = registry.get('csrf');
    if (slot.used || now >= slot.expiresAt) {
      slot.used = true;
      slot.value = '';
      throw new Error('slot-retired');
    }
    const value = slot.value;
    slot.used = true;
    slot.value = '';
    return value;
  };
  assert.equal(consume(1001), 'synthetic-slot');
  assert.throws(() => consume(1002));
  assert.equal(slots.get('csrf').value, '');
  const expired = extractJsonSlots(sequence, response, captured, captured);
  assert.throws(() => consume(31000, expired));
  assert.throws(() => consume(1001, expired));
  assert.equal(expired.get('csrf').value, '');
});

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

function resolveSpan(posts, startPid, endExclusivePid, threadEndProved) {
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
  const end = endExclusivePid === null ? distinct.length : distinct.findIndex((post) => post.postId === endExclusivePid);
  if (start < 0 || end <= start || endExclusivePid === null && !threadEndProved) throw new Error('unproved-boundary');
  return distinct.slice(start, end).map((post) => post.postId);
}
test('host span chronology is start-inclusive/next-start-exclusive, not source display order or floor', () => {
  const posts = [
    { postId: 'p10', body: 'A' }, { postId: 'p20', body: 'B' },
    { postId: 'p20', body: 'B' }, { postId: 'p30', body: 'C' },
  ];
  assert.deepEqual(resolveSpan(posts, 'p10', 'p30', false), ['p10', 'p20']);
  assert.deepEqual(resolveSpan(posts, 'p30', null, true), ['p30']);
  assert.throws(() => resolveSpan(posts, 'p30', null, false));
  assert.throws(() => resolveSpan(posts, 'missing', 'p30', false));
  assert.throws(() => resolveSpan(posts, 'p30', 'p10', false));
  assert.throws(() => resolveSpan([...posts, { postId: 'p20', body: 'different' }], 'p10', 'p30', false));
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

function exactRequestMatch(rule, request, captured, slots = {}) {
  const value = (field) => field.kind === 'literal' ? field.value : field.kind === 'binding' ? captured[field.name] : slots[field.slot];
  const fields = rule.body ? rule.body.fields.map((field) => [field.name, value(field.value)]) : null;
  const headers = [...(rule.accept ? [['accept', rule.accept]] : []),
    ...rule.headers.map((header) => [header.name.toLowerCase(), header.prefix + slots[header.slot]])];
  return request.method === rule.method && request.url === expandedUri(rule, captured) && request.cache === 'network-only' &&
    request.decode === rule.decode && request.referrer === (rule.referrer ? expandedUri(rule.referrer, captured) : null) &&
    request.encoding === (rule.body?.encoding ?? null) && canonical(request.fields) === canonical(fields) &&
    canonical(request.headers) === canonical(headers);
}
test('exact operation transport rejects wrong method/query/body/referrer/secret slot before any handoff', () => {
  const rule = fullPolicy().favorites.add.mutate;
  const captured = { bookId: 'book7', action: 'add' };
  const slots = { csrf: 'synthetic-slot' };
  const request = { method: 'POST', url: `${origin}/favorite-add`, cache: 'network-only', decode: 'utf-8', referrer: null,
    encoding: 'urlencoded-utf8', fields: [['book', 'book7'], ['action', 'add'], ['csrf', 'synthetic-slot']], headers: [] };
  assert.equal(exactRequestMatch(rule, request, captured, slots), true);
  for (const changed of [
    { method: 'GET' }, { url: `${origin}/favorite-add?undeclared=1` }, { url: 'https://other.example/favorite-add' },
    { cache: 'default' }, { decode: 'auto' }, { referrer: `${origin}/unreviewed` }, { encoding: 'multipart-utf8' },
    { fields: [['book', 'book8'], ['action', 'add'], ['csrf', 'synthetic-slot']] },
    { fields: [['book', 'book7'], ['action', 'remove'], ['csrf', 'synthetic-slot']] },
    { fields: [['book', 'book7'], ['action', 'add'], ['csrf', 'substituted']] },
    { headers: [['authorization', 'unreviewed']] },
  ]) {
    let calls = 0;
    if (exactRequestMatch(rule, { ...request, ...changed }, captured, slots)) calls++;
    assert.equal(calls, 0);
  }
  const read = fullPolicy().favorites.add.stateRead;
  const readRequest = { method: 'GET', url: `${origin}/favorites?book=book7`, cache: 'network-only', decode: 'utf-8',
    referrer: null, encoding: null, fields: null, headers: [] };
  assert.equal(exactRequestMatch(read, readRequest, captured), true);
  assert.equal(exactRequestMatch(read, { ...readRequest, url: `${origin}/favorites?book=book8` }, captured), false);
  assert.equal(exactRequestMatch(read, { ...readRequest, url: `${origin}/favorites?book=book7&book=book7` }, captured), false);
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
  assert.ok(policyIssues(fullPolicy(), { hostMinimum: '1.4.0-alpha' }).includes('host-floor'));
  assert.deepEqual(policyIssues(fullPolicy(), { hostMinimum: '1.4.0+metadata' }), []);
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

test('only exact complete favorites read/state/verify rules may reuse a protected family', () => {
  const policy = fullPolicy();
  assert.deepEqual(policyIssues(policy), []);
  assert.equal(policy.favorites.add.preflight.request.path[0].value, 'add-preflight');
  assert.equal(policy.favorites.remove.preflight.request.path[0].value, 'remove-preflight');
  assert.equal(policy.favorites.add.mutate.path[0].value, 'favorite-add');
  assert.equal(policy.favorites.remove.mutate.path[0].value, 'favorite-remove');
  policy.favorites.read = structuredClone(policy.favorites.add.stateRead);
  assert.deepEqual(policyIssues(policy), []);
  for (const change of [
    (value) => { value.favorites.remove.preflight.request.path = structuredClone(value.favorites.add.preflight.request.path); },
    (value) => { value.favorites.remove.mutate.path = structuredClone(value.favorites.add.mutate.path); },
    (value) => { value.favorites.add.preflight.request.path = structuredClone(value.favorites.add.mutate.path); },
    (value) => { value.favorites.remove.mutate.path = structuredClone(value.favorites.add.stateRead.path); },
    (value) => { value.favorites.remove.verifyRead.query[0].name = 'different'; },
    (value) => { value.favorites.remove.verifyRead.decode = 'auto'; },
    (value) => { value.favorites.remove.preflight.request.referrer = { origin, path: [{ kind: 'literal', value: 'favorite-add' }], query: [], queryEncoding: 'utf-8' }; },
    (value) => { value.favorites.remove.stateRead.redirects = [{ method: 'GET', destination: { origin, path: [{ kind: 'literal', value: 'favorite-add' }], query: [], queryEncoding: 'utf-8' } }]; },
  ]) {
    const changed = fullPolicy();
    change(changed);
    assert.equal(validators['source-policy-v1'](changed), true);
    assert.ok(policyIssues(changed).includes('surface-overlap'));
  }
  const numeric = { origin, path: [{ kind: 'binding', name: 'page', type: 'positiveInteger' }] };
  assert.equal(policySurfacesOverlap(numeric, { origin, path: [{ kind: 'literal', value: '1000000000' }] }), true);
  assert.equal(policySurfacesOverlap(numeric, { origin, path: [{ kind: 'literal', value: '1000000001' }] }), false);
  assert.equal(policySurfacesOverlap(numeric, { origin, path: [{ kind: 'literal', value: '01' }] }), false);
});

const policyFixture = (name) => structuredClone(policies.cases.find((item) => item.name === name).value);
function jsonFavoritePolicy() {
  const policy = policyFixture('native-discuz-public-response-view');
  const original = policyFixture('synthetic-full-policy');
  policy.favorites.nativeRouting = { version: 1 };
  for (const action of ['add', 'remove']) {
    const sequence = original.favorites[action];
    sequence.stateRead = structuredClone(policy.favorites.read); sequence.verifyRead = structuredClone(policy.favorites.read);
    const request = structuredClone(policy.favorites.read);
    request.query.find((field) => field.name === 'page').value = { kind: 'literal', value: '1' };
    delete request.accept; delete request.publicResponseView;
    const response = sequence.preflight.response;
    response.maxFields = 2;
    response.slots[0].extract = { kind: 'jsonStringField', path: ['Variables', 'formhash'] };
    response.identityAssertions = [{ ...response.identityAssertions.find((item) => item.binding === 'accountId'),
      extract: { kind: 'jsonStringField', path: ['Variables', 'member_uid'] } }];
    sequence.preflight = { nonMutating: true, request, response };
    const secret = sequence.mutate.body.fields.find((field) => field.value.kind === 'secret');
    sequence.mutate.body.fields = action === 'add' ? [secret] : [secret,
      { name: 'delfavorite', value: { kind: 'literal', value: 'true' } },
      { name: 'favorite[]', value: { kind: 'binding', name: 'recordId', type: 'id' } }];
    policy.favorites[action] = sequence;
  }
  return policy;
}
function nativeReadMatch(policy, operation, captured, request) {
  // Models SDK-owned tag/capture selection, not a JavaScript-supplied context or a host transport implementation.
  return (policy.nativeReads?.routes ?? []).some((route) => {
    if (route.directoryChapter) return false; // A native map is NOT independently admitted directory proof.
    if (route.operation === 'search.read' && (!route.searchKinds.includes(captured.searchKind) || route.searchValue !== captured.searchValue?.trim())) return false;
    if (route.operation === 'search.author' && (captured.searchKind !== 'author' || !captured.descriptor?.queryKinds.includes('author') ||
      captured.descriptor.sourceId !== policy.sourceId || captured.authorSourceId !== policy.sourceId ||
      typeof captured.authorId !== 'string' || !captured.authorId.trim() || captured.retired ||
      !captured.requestId || captured.requestId !== captured.currentRequestId)) return false;
    if (route.operation !== operation || route.filters.some((filter) =>
      (captured.selectedFilters?.[filter.id] ?? filter.defaultValue) !== filter.value)) return false;
    const bound = policyRuleSurfaces(route.read).flatMap(({ uri }) => uriValues(uri))
      .filter((value) => value.kind === 'filterValue').map((value) => value.id);
    if (Object.keys(captured.selectedFilters ?? {}).some((key) => !bound.includes(key) && !route.filters.some((filter) => filter.id === key))) return false;
    try { return exactRequestMatch(route.read, request, captured); } catch { return false; }
  });
}
test('co-located mobile GETs require immutable native tag and exact host-bound query, never an ordinary bypass', () => {
  const policy = policyFixture('shared-mobile-native-read-routing');
  const captured = { selectedFilters: { board: '49', type: 'all' }, page: 1, cursor: null };
  const home = policy.nativeReads.routes[0].read;
  const request = { method: 'GET', url: expandedUri(home, captured), cache: 'network-only', decode: 'utf-8',
    referrer: `${origin}/`, encoding: null, fields: null, headers: [] };
  assert.equal(nativeReadMatch(policy, 'home.read', captured, request), true);
  assert.equal(request.url, expandedUri(policy.account.read, {}));
  assert.equal(nativeReadMatch(policy, 'ordinary', captured, request), false);
  for (const changed of [
    { method: 'POST' }, { method: 'HEAD' }, { url: request.url + '&extra=escape' },
    { url: request.url.replace('forumdisplay', 'myfavthread') }, { url: request.url.replace('version=1', 'version=2') },
    { url: request.url.replace('fid=49', 'fid=55') }, { url: request.url.replace('page=1', 'page=2') },
    { url: `${origin}/` }, { referrer: null }, { cache: 'default' }, { headers: [['authorization', 'secret']] },
  ]) assert.equal(nativeReadMatch(policy, 'home.read', captured, { ...request, ...changed }), false);
  for (const inputs of [{ ...captured, page: '1' }, { ...captured, page: 0 }, { ...captured, page: 1000000001 },
    { ...captured, selectedFilters: { board: '55', type: 'all' } }, { ...captured, selectedFilters: { board: '49', type: '7' } },
    { ...captured, selectedFilters: { board: '49', type: 'all', injected: '1' } }]) {
    assert.equal(nativeReadMatch(policy, 'home.read', inputs, request), false);
  }
  const filtered = { ...captured, selectedFilters: { board: '55', type: '7' }, page: 2 };
  const filteredRequest = { ...request, url: expandedUri(policy.nativeReads.routes[1].read, filtered) };
  assert.equal(nativeReadMatch(policy, 'home.read', filtered, filteredRequest), true);
  const allSurfaces = [policy.account.read, policy.favorites.read, ...policy.nativeReads.routes.map((route) => route.read)]
    .flatMap((rule) => policyRuleSurfaces(rule).map(({ uri }) => uri));
  for (const url of [request.url, `${origin}/api/mobile/index.php?module=write&extra=escape`, `${origin}/forum.php?mod=write`, `${origin}/`]) {
    assert.ok(allSurfaces.some((surface) => reservedSurface(surface, url)));
  }
  const detail = policy.nativeReads.routes.find((route) => route.operation === 'detail.read').read;
  const book = { bookId: '42' };
  const detailRequest = { ...request, url: expandedUri(detail, book) };
  assert.equal(nativeReadMatch(policy, 'detail.read', book, detailRequest), true);
  assert.equal(nativeReadMatch(policy, 'detail.read', { bookId: '43' }, detailRequest), false);
  assert.equal(nativeReadMatch(policy, 'forum.page', { threadId: '42', page: 1 }, detailRequest), false);
  for (const [operation, inputs] of [['directory.read', book], ['chapter.read', { ...book, chapterId: 'opaque-page-2', page: 2 }],
    ['forum.page', { threadId: '42', page: 2 }], ['forum.resolve', { threadId: '42', pid: '1001' }]]) {
    const rule = policy.nativeReads.routes.find((route) => route.operation === operation).read;
    const exact = { ...request, url: expandedUri(rule, inputs) };
    assert.equal(nativeReadMatch(policy, operation, inputs, exact), true);
    assert.equal(nativeReadMatch(policy, operation, inputs, { ...exact, url: exact.url + '&undeclared=1' }), false);
    assert.equal(nativeReadMatch(policy, operation, inputs, { ...exact, method: 'POST' }), false);
    assert.equal(nativeReadMatch(policy, 'ordinary', inputs, exact), false);
  }
});

test('identical account/history observations and root Referer reuse preserve separate native grants and fresh account proof', () => {
  const policy = policyFixture('same-account-history-get-shared-root-referrer');
  assert.deepEqual(policy.account.read, policy.history.read);
  assert.equal(expandedUri(policy.account.read, {}), `${origin}/my/view`);
  assert.equal(expandedUri(policy.favorites.read, { page: 2 }), `${origin}/my/favorite/udate/2`);
  assert.equal(expandedUri(policy.account.read.referrer, {}), `${origin}/`);
  assert.ok(policyIssues({ ...policy, account: null }).includes('account-grant'));
  assert.ok(reservedSurface(policy.account.read.referrer, `${origin}/?ordinary=1`));
});

test('declared JSON Accept is exact non-secret read metadata, not an ordinary header or unsigned Authorization grant', () => {
  const policy = policyFixture('shared-mobile-native-read-routing-json-accept');
  const captured = { selectedFilters: { board: '49', type: 'all' }, page: 1 };
  const read = policy.nativeReads.routes[0].read;
  const exact = { method: 'GET', url: expandedUri(read, captured), cache: 'network-only', decode: 'utf-8',
    referrer: `${origin}/`, encoding: null, fields: null, headers: [['accept', 'application/json']] };
  assert.equal(nativeReadMatch(policy, 'home.read', captured, exact), true);
  assert.deepEqual(policyIssues(policy, { signed: false, delivery: 'local', exactConsent: true }), []);
  const authorizationPolicy = policyFixture('synthetic-header-slot');
  assert.ok(policyIssues(authorizationPolicy, { signed: false, delivery: 'local', exactConsent: true }).includes('header'));
  for (const headers of [[], [['accept', 'text/html']], [['accept', 'application/json'], ['accept', 'application/json']],
    [['accept', 'application/json'], ['authorization', 'Bearer secret']]]) {
    assert.equal(nativeReadMatch(policy, 'home.read', captured, { ...exact, headers }), false);
  }
  assert.equal(nativeReadMatch(policyFixture('shared-mobile-native-read-routing'), 'home.read', captured, exact), false);
});

function ordinarySourcePolicyAllows(policy, request) {
  const reads = [policy.account?.read, policy.history?.read, policy.favorites?.read,
    ...(policy.nativeReads?.routes ?? []).map((route) => route.read),
    ...[policy.favorites?.add, policy.favorites?.remove].filter(Boolean).flatMap((sequence) => [sequence.stateRead, sequence.verifyRead])].filter(Boolean);
  const writes = [policy.favorites?.add, policy.favorites?.remove].filter(Boolean)
    .flatMap((sequence) => [sequence.preflight?.request, sequence.mutate]).filter(Boolean);
  const surfaces = [...reads, ...writes].flatMap((rule) => policyRuleSurfaces(rule).map(({ uri }) => uri));
  if ([request.url, ...(request.redirects ?? [])].some((url) => surfaces.some((surface) => reservedSurface(surface, url)))) return false;
  if (!request.referrer || !surfaces.some((surface) => reservedSurface(surface, request.referrer))) return true;
  return reads.some((read) => read.referrer && read.referrer.origin === read.origin && new URL(request.url).origin === read.origin &&
    read.referrer.path.length === 0 && read.referrer.query.length === 0 &&
    request.referrer === expandedUri(read.referrer, {}));
}

test('credential-bound multipart token and bodyless mutation share only the exact read root header', () => {
  const policy = policyFixture('native-credential-favorite-toggle');
  const captured = { bookId: '24680', page: 1 };
  const sequence = policy.favorites.add;
  const preflight = { method: 'POST', url: `${origin}/detail/24680`, cache: 'network-only', decode: 'utf-8',
    referrer: `${origin}/`, encoding: 'multipart-utf8', fields: [['plxf', 'getAuthToken']], headers: [] };
  const mutation = { ...preflight, url: `${origin}/inc/mem_favorite.php`, encoding: null, fields: null,
    headers: [['authorization', 'synthetic-slot']] };
  const slots = { authToken: 'synthetic-slot' };
  assert.deepEqual(policyIssues(policy), []);
  assert.equal(exactRequestMatch(sequence.preflight.request, preflight, captured), true);
  assert.equal(exactRequestMatch(sequence.mutate, mutation, captured, slots), true);
  const publicRead = { method: 'GET', url: `${origin}/detail/24680.html`, cache: 'network-only', decode: 'auto',
    referrer: `${origin}/`, encoding: null, fields: null, headers: [['accept', 'text/html,application/xhtml+xml']] };
  for (const operation of ['detail.read', 'directory.read']) {
    assert.equal(nativeReadMatch(policy, operation, captured, publicRead), true);
    assert.equal(nativeReadMatch(policy, operation, captured, { ...publicRead, url: preflight.url }), false);
  }
  for (const changed of [
    { url: `${origin}/detail/24680.html` }, { url: `${origin}/detail/999` }, { encoding: 'urlencoded-utf8' },
    { fields: [['plxf', 'getAuthToken'], ['book', '24680']] }, { fields: [['plxf', 'toggle']] },
    { headers: [['authorization', 'synthetic-slot']] }, { method: 'GET' },
  ]) assert.equal(exactRequestMatch(sequence.preflight.request, { ...preflight, ...changed }, captured), false);
  for (const request of [preflight, mutation]) {
    const rule = request === preflight ? sequence.preflight.request : sequence.mutate;
    for (const referrer of [null, `${origin}/?alias=1`, `${origin}/detail/24680.html`, 'https://foreign.example/']) {
      assert.equal(exactRequestMatch(rule, { ...request, referrer }, captured, slots), false);
    }
    for (const method of ['GET', 'HEAD', 'POST']) {
      assert.equal(ordinarySourcePolicyAllows(policy, { ...request, method }), false);
      assert.equal(ordinarySourcePolicyAllows(policy, { url: `${origin}/unrelated`, redirects: [request.url], method }), false);
    }
    for (const operation of ['detail.read', 'directory.read', 'chapter.read', 'ordinary']) {
      assert.equal(nativeReadMatch(policy, operation, captured, request), false);
    }
  }
  for (const changed of [{ fields: [] }, { encoding: 'multipart-utf8' }, { headers: [] },
    { headers: [['authorization', 'Bearer synthetic-slot']] }, { headers: [['authorization', 'another-slot']] },
    { headers: [['authorization', 'synthetic-slot'], ['content-type', 'text/plain']] }]) {
    assert.equal(exactRequestMatch(sequence.mutate, { ...mutation, ...changed }, captured, slots), false);
  }
  const unrelated = { method: 'POST', url: `${origin}/search`, referrer: `${origin}/` };
  assert.equal(ordinarySourcePolicyAllows(policy, unrelated), true);
  for (const url of [`${origin}/`, `${origin}/?alias=1`]) {
    assert.equal(ordinarySourcePolicyAllows(policy, { ...unrelated, url }), false);
    assert.equal(ordinarySourcePolicyAllows(policy, { ...unrelated, redirects: [url] }), false);
  }
});

test('closed public Detail counterpart retains opaque-ID overlap and exact read authority', () => {
  const policy = policyFixture('native-credential-favorite-toggle');
  const preflight = policy.favorites.add.preflight.request;
  const publicRead = policy.nativeReads.routes[0].read;
  assert.equal(credentialPublicDetailUri(preflight, publicRead), true);
  assert.equal(credentialPublicDetailUri(preflight, preflight), true);
  assert.equal(policySurfacesOverlap(preflight, publicRead), true);
  for (const candidate of [
    { ...publicRead, origin: 'https://foreign.example' }, { ...publicRead, queryEncoding: 'gb18030' },
    { ...publicRead, query: [{ name: 'alias', value: { kind: 'literal', value: '1' }, presence: 'required' }] },
  ]) assert.equal(credentialPublicDetailUri(preflight, candidate), false);
  const captured = { bookId: 'opaque.html' };
  const privateUrl = expandedUri(preflight, captured);
  assert.equal(privateUrl, `${origin}/detail/opaque.html`);
  assert.equal(expandedUri(publicRead, captured), `${origin}/detail/opaque.html.html`);
  const request = { method: 'GET', url: privateUrl, cache: 'network-only', decode: publicRead.decode,
    referrer: `${origin}/`, encoding: null, fields: null, headers: [['accept', publicRead.accept]] };
  for (const operation of ['detail.read', 'directory.read']) assert.equal(nativeReadMatch(policy, operation, captured, request), false);
  for (const method of ['GET', 'HEAD', 'POST']) {
    assert.equal(ordinarySourcePolicyAllows(policy, { ...request, method }), false);
    assert.equal(ordinarySourcePolicyAllows(policy, { ...request, url: `${origin}/unrelated`, redirects: [privateUrl], method }), false);
  }
});
test('closed JSON favorites-read preflight preserves native public custody and one-item body grammar', () => {
  const policy = jsonFavoritePolicy(); const validate = validators['source-policy-v1'];
  assert.equal(validate(policy), true, ajv.errorsText(validate.errors));
  assert.deepEqual(policyIssues(policy), []);
  assert.deepEqual(policy.favorites.add.preflight, policy.favorites.remove.preflight);
  for (const mutate of [
    (p) => { delete p.favorites.nativeRouting; },
    (p) => { p.favorites.add.preflight.request.path[2].value = 'other.php'; },
    (p) => { p.favorites.add.preflight.request.query.find((field) => field.name === 'module').value.value = 'viewthread'; },
    (p) => { p.favorites.add.preflight.request.query.find((field) => field.name === 'page').value.value = '2'; },
    (p) => { p.favorites.add.preflight.request.query.find((field) => field.name === 'version').value.value = '4'; },
    (p) => { p.favorites.add.preflight.request.query.reverse(); },
    (p) => { p.favorites.add.preflight.request.referrer = null; },
    (p) => { p.favorites.add.preflight.request.decode = 'auto'; },
    (p) => { p.favorites.add.preflight.response.identityAssertions[0].binding = 'bookId'; },
    (p) => { p.favorites.add.preflight.response.identityAssertions[0].extract.path = ['Variables', 'username']; },
    (p) => { p.favorites.add.preflight.response.slots[0].extract.path = ['Variables', 'member_username']; },
    (p) => { p.favorites.add.preflight.response.statuses = [201]; },
    (p) => { p.favorites.add.preflight.response.maxFields = 3; },
    (p) => { p.favorites.remove.preflight.response.slots[0].lifetimeMs -= 1; },
    (p) => { p.favorites.remove.mutate.referrer = structuredClone(p.favorites.read.referrer); },
    (p) => { p.favorites.remove.mutate = structuredClone(p.favorites.add.mutate); },
    (p) => { p.favorites.remove.mutate.body.fields.push(structuredClone(p.favorites.remove.mutate.body.fields[2])); },
    (p) => { p.favorites.remove.mutate.body.fields.push({ name: 'favorite', value: { kind: 'binding', name: 'recordId', type: 'id' } }); },
  ]) {
    const unsafe = structuredClone(policy); mutate(unsafe);
    assert.equal(validate(unsafe), true, ajv.errorsText(validate.errors));
    assert.notDeepEqual(policyIssues(unsafe), []);
  }
  for (const mutate of [
    (p) => { p.favorites.add.preflight.request.accept = 'application/json'; },
    (p) => { p.favorites.add.preflight.request.publicResponseView = structuredClone(p.favorites.read.publicResponseView); },
    (p) => { p.favorites.remove.maxMutations = 2; },
    (p) => { p.favorites.remove.mutate.body.fields[2].value = ['record1', 'record2']; },
    (p) => { p.favorites.add.preflight.request.query[0].name = 'module[]'; },
  ]) {
    const unsafe = structuredClone(policy); mutate(unsafe); assert.equal(validate(unsafe), false);
  }
  for (const name of ['[]', 'favorite[0]', 'favorite[][]', 'favorite[x]', '[favorite]', 'favorite%5B%5D', 'favorite[]\n', 'favorite[]\u2028']) {
    const unsafe = structuredClone(policy); unsafe.favorites.remove.mutate.body.fields[2].name = name;
    assert.equal(validate(unsafe), false, name);
  }
  for (const method of ['GET', 'HEAD', 'POST']) {
    const request = { method, url: expandedUri(policy.favorites.add.preflight.request, {}), referrer: `${origin}/`, redirects: [] };
    assert.equal(ordinarySourcePolicyAllows(policy, request), false);
    assert.equal(ordinarySourcePolicyAllows(policy, { ...request, url: `${origin}/api/mobile/index.php?module=unrelated` }), false);
    assert.equal(ordinarySourcePolicyAllows(policy, { ...request, url: `${origin}/unrelated`, redirects: [request.url] }), false);
  }
});

test('immutable root Referer may accompany unrelated ordinary search but never authorize protected target or redirect', () => {
  const policy = policyFixture('shared-mobile-builder-read-routing');
  for (const method of ['GET', 'POST']) {
    const unrelated = { method, url: `${origin}/search.php?query=read-only`, referrer: `${origin}/`, redirects: [] };
    assert.equal(ordinarySourcePolicyAllows(policy, unrelated), true);
    assert.equal(ordinarySourcePolicyAllows(policy, { ...unrelated, url: 'https://foreign.example/search.php' }), false);
    for (const url of [`${origin}/`, `${origin}/?extra=escape`, `${origin}/api/mobile/index.php?module=myfavthread`,
      `${origin}/api/mobile/index.php?module=unrelated`, `${origin}/forum.php?mod=redirect`]) {
      assert.equal(ordinarySourcePolicyAllows(policy, { ...unrelated, url }), false);
      assert.equal(ordinarySourcePolicyAllows(policy, { ...unrelated, redirects: [url] }), false);
    }
    for (const referrer of [`${origin}/?alias=1`, `${origin}/%2e/`, `${origin}/ignored/../`]) {
      assert.equal(ordinarySourcePolicyAllows(policy, { ...unrelated, referrer }), false);
    }
    const withoutReadDeclaration = { ...policy, account: null, favorites: null, nativeReads: undefined };
    // A mutation/preflight root header cannot introduce the exemption.
    const writePolicy = fullPolicy();
    writePolicy.favorites.add.preflight.request.referrer = { origin, path: [], query: [], queryEncoding: 'utf-8' };
    assert.equal(ordinarySourcePolicyAllows(writePolicy, unrelated), false);
    assert.equal(ordinarySourcePolicyAllows(withoutReadDeclaration, unrelated), true);
    assert.equal(nativeReadMatch(policy, 'ordinary', { selectedFilters: { board: '49', type: 'all' }, page: 1 }, unrelated), false);
  }
});

function recognizedPublicBookUrl(policy, raw) {
  // Contract-only inverse recognition: no builder/parser/GET is invoked by this gate.
  if (typeof raw !== 'string' || raw.length > 4096 || /[^\x21-\x7e]|[%\\#]/.test(raw)) return null;
  let parsed;
  try { parsed = new URL(raw); } catch { return null; }
  if (parsed.protocol !== 'https:' || parsed.username || parsed.password || parsed.href !== raw) return null;
  const segments = parsed.pathname.slice(1).split('/');
  const pairs = parsed.search ? parsed.search.slice(1).split('&').map((pair) => pair.split('=')) : [];
  const matches = [];
  for (const route of policy.recognizedBookUrls?.routes ?? []) {
    if (route.origin !== parsed.origin || segments.length !== route.path.length || pairs.length !== route.query.length) continue;
    let bookId = null;
    const matchValue = (value, text) => {
      if (value.kind === 'literal') return text === value.value;
      if (!publicBookValueAccepts(value, text)) return false;
      const id = text.slice((value.prefix ?? '').length, text.length - (value.suffix ?? '').length);
      if (bookId !== null) return false;
      bookId = id; return true;
    };
    if (!route.path.every((value, index) => matchValue(value, segments[index])) ||
      !route.query.every((field, index) => pairs[index].length === 2 && pairs[index][0] === field.name && matchValue(field.value, pairs[index][1])) ||
      bookId === null) continue;
    const expand = (value) => value.kind === 'literal' ? value.value : (value.prefix ?? '') + bookId + (value.suffix ?? '');
    const query = route.query.map((field) => field.name + '=' + expand(field.value)).join('&');
    const canonicalUrl = route.origin + '/' + route.path.map(expand).join('/') + (query ? '?' + query : '');
    if (canonicalUrl === raw) matches.push({ bookId, canonicalUrl });
  }
  return matches.length === 1 ? matches[0] : null;
}
test('host-only public URL recognition admits evidenced fixed shapes before unchanged BOOK_URL proof', () => {
  const policy = policyFixture('public-book-url-recognition');
  for (const [url, bookId] of [
    [`${origin}/detail/24680.html`, '24680'], [`${origin}/thread-86420-1-1.html`, '86420'],
    [`${origin}/forum.php?mod=viewthread&tid=86420`, '86420'],
    [`${origin}/forum.php?mod=viewthread&tid=86420&mobile=2`, '86420'],
    [`${origin}/detail/12345678901234567890.html`, '12345678901234567890'],
  ]) assert.deepEqual(recognizedPublicBookUrl(policy, url), { bookId, canonicalUrl: url });
  assert.equal(recognizedPublicBookUrl(fullPolicy(), `${origin}/detail/24680.html`), null);
  for (const url of [
    `${origin}/my/view?token=secret`, `${origin}/my/login?token=24680`, `${origin}/account?id=24680`,
    `${origin}/favorites/24680`, `${origin}/favorite-add?id=24680`, `${origin}/detail/24680.html?token=secret`,
    `${origin}/detail/24680.html#secret`, `${origin}/detail/%32%34%36%38%30.html`, `${origin}/../detail/24680.html`,
    `${origin}/detail/024680.html`, `${origin}/detail/0.html`, `${origin}/detail/123456789012345678901.html`,
    `${origin}/detail/24680.html?`, `${origin}/detail/24680.html/`, `${origin}/detail/24680.html\n`,
    `https://user:secret@source.example/detail/24680.html`, `http://source.example/detail/24680.html`,
    `https://source.example:443/detail/24680.html`, `https://foreign.example/detail/24680.html`,
    `${origin}/forum.php?tid=86420&mod=viewthread`, `${origin}/forum.php?mod=viewthread&tid=86420&tid=86421`,
    `${origin}/forum.php?mod=viewthread&tid=86420&page=2`, `${origin}/forum.php?mod=viewthread&tid=86420&mobile=1`,
    `${origin}/forum.php?mod=viewthread&tid=86420&token=12345`, `${origin}/thread-86420-2-1.html`,
  ]) {
    let submittedToJavaScript = 0;
    if (recognizedPublicBookUrl(policy, url)) submittedToJavaScript++;
    assert.equal(submittedToJavaScript, 0, url);
  }
  const onlyRecognition = policyFixture('host-only-book-url-recognition');
  assert.equal(ordinarySourcePolicyAllows(onlyRecognition, { url: `${origin}/detail/24680.html` }), true);
  assert.equal(nativeReadMatch(onlyRecognition, 'detail.read', { bookId: '24680' }, { url: `${origin}/detail/24680.html` }), false);
  // A syntactic numeric ID is not source/book namespace proof; #66 must independently verify its returned source and book.
  const changed = structuredClone(policy);
  changed.recognizedBookUrls.routes[0].path[1].suffix = '.htm';
  assert.notEqual(fingerprint({ sourceId, network: [origin] }, policy, 'publisher-a'),
    fingerprint({ sourceId, network: [origin] }, changed, 'publisher-a'));
});

const externalChapters = await load('fixtures/source/external-chapter-cases.json');
function extractDirectoryExternalChapter(chapter) {
  const match = /^(https:\/\/(?:www\.)?wenku8\.(?:net|cc))\/novel\/([0-9]{1,6})\/([0-9]{1,20})\/([0-9]{1,20})\.htm$/.exec(chapter.url);
  if (!match || chapter.url.length > 128 || chapter.chapterId !== `wenku8:${encodeURIComponent(chapter.url)}`) throw new Error('external-identity');
  return { directoryGroup: match[2], directoryBookId: match[3], directoryChapterId: match[4], origin: match[1] };
}
// Fixture oracle for the closed recognized balanced region, not a browser/HTML implementation.
function observedDirectoryLinks(html, finalUrl, nativeOrigin = null) {
  if (!html || html.length > 16 * 1024 * 1024) throw new Error('directory-html-budget');
  const visible = html.replace(/<!--[\s\S]*?-->/g, '').replace(/<(script|style|iframe|object|form|noscript|template|textarea|title|xmp|noembed|plaintext|select)\b[^>]*>[\s\S]*?<\/\1\s*>/gi, '');
  const stack = [], urls = new Set();
  let regions = 0, anchors = 0, complete = false;
  const decode = (value) => value.replace(/&(#x[0-9a-f]+|#[0-9]+|amp|quot|apos|colon|sol|period);/gi, (_, entity) =>
    entity.startsWith('#') ? String.fromCodePoint(parseInt(entity.slice(entity[1].toLowerCase() === 'x' ? 2 : 1), entity[1].toLowerCase() === 'x' ? 16 : 10)) :
      ({amp:'&',quot:'"',apos:"'",colon:':',sol:'/',period:'.'})[entity.toLowerCase()]);
  const resolve = (href) => href.startsWith('https://') ? href : href.startsWith('//') ? new URL(finalUrl).protocol + href : new URL(href, finalUrl).href;
  for (const token of visible.matchAll(/<(\/?)([A-Za-z][A-Za-z0-9:-]*)([^<>]*)>/g)) {
    const closing = !!token[1], name = token[2].toLowerCase(), attributes = new Map();
    for (const attr of token[3].matchAll(/([A-Za-z][A-Za-z0-9:-]*)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))/g)) {
      const key = attr[1].toLowerCase();
      if (attributes.has(key)) throw new Error('duplicate-attributes');
      attributes.set(key, decode(attr[2] ?? attr[3] ?? attr[4]));
    }
    if (!closing && (name === 'link' && attributes.get('rel') === 'canonical' || name === 'meta' && attributes.get('property') === 'og:url')) {
      if (resolve(attributes.get(name === 'link' ? 'href' : 'content')) !== finalUrl) throw new Error('directory-page-identity');
    }
    if (!closing && attributes.get('id') === 'chapterList') {
      if (++regions !== 1 || complete || stack.length || name !== 'div') throw new Error('ambiguous-region');
      stack.push(name); continue;
    }
    if (!stack.length) continue;
    if (closing) {
      if (stack.pop() !== name) throw new Error('partial-region');
      if (!stack.length) complete = true;
    } else {
      if (name === 'a') {
        if (stack.includes('a')) throw new Error('nested-anchor');
        if (++anchors > 20000) throw new Error('directory-anchor-budget');
        const href = attributes.get('href');
        let nativeFragment = false;
        if (nativeOrigin && href?.includes('/forum/')) {
          let transport = href.split('#', 1)[0];
          if (transport.endsWith('?') && transport.indexOf('?') === transport.length - 1) transport = transport.slice(0, -1);
          const native = /^(?:(?:https:)?\/\/[^/?#]+)?(\/forum\/[0-9]{1,20}\/[0-9]{1,20}\.html)$/.exec(transport);
          const url = native && nativeOrigin + native[1];
          if (!native || ![url, native[1], nativeOrigin.slice('https:'.length) + native[1]].includes(transport)) throw new Error('noncanonical-native-href');
          urls.add(url);
          nativeFragment = href.includes('#');
        }
        if (!nativeFragment && href && /wenku8|\/novel\//i.test(href)) {
          const value = href.replace(/^[\u0009-\u000D ]+|[\u0009-\u000D ]+$/g, '');
          if (/[^\x21-\x7e]|\\/.test(value) || !value.startsWith('https://')) throw new Error('noncanonical-href');
          // Validate the once-decoded raw absolute href, never a URL-normalized alias.
          const url = value;
          extractDirectoryExternalChapter({url,chapterId:`wenku8:${encodeURIComponent(url)}`});
          // Every occurrence is validated; exact transport repeats contribute one member.
          urls.add(url);
        }
      }
      if (!['area','base','br','col','embed','hr','img','input','link','meta','param','source','track','wbr'].includes(name)) stack.push(name);
    }
  }
  if (regions !== 1 || !complete || stack.length) throw new Error('missing-or-partial-region');
  return urls;
}
function externalDirectoryIssues(state) {
  const capturedBook = externalChapters.base.bookId;
  if (state.directory.sourceId !== sourceId || state.directory.bookId !== capturedBook) throw new Error('directory-identity');
  const route = externalChapters.policy.nativeReads.routes.find((route) => route.operation === 'directory.read');
  const expected = expandedUri(route.read, { bookId: capturedBook });
  if (state.directoryRequestUrl !== expected || state.directoryFinalUrl !== expected || state.directoryCacheState !== 'BYPASSED') throw new Error('independent-directory-get');
  const chapters = new Map();
  for (const chapter of state.directory.chapters) {
    extractDirectoryExternalChapter(chapter);
    if (chapters.has(chapter.chapterId)) throw new Error('duplicate-directory-chapter');
    chapters.set(chapter.chapterId, chapter.url);
  }
  if (!chapters.size || chapters.size > 20000) throw new Error('incomplete-directory');
  const observed = observedDirectoryLinks(state.directoryHtml, state.directoryFinalUrl);
  if (observed.size !== chapters.size || [...chapters.values()].some((url) => !observed.has(url))) throw new Error('producer-fabricated-directory-links');
  // This oracle receives the independent DIRECTORY transport observation, not just JS directory output.
  return Object.freeze({ bookId: capturedBook, chapters, authority: structuredClone(state.capturedAuthority) });
}
function exactExternalChapterRead(state, evidence) {
  if (state.retired || state.foreignOwner || canonical(state.currentAuthority) !== canonical(evidence.authority)) throw new Error('lease');
  if (state.bookId !== evidence.bookId || evidence.chapters.get(state.chapter.chapterId) !== state.chapter.url) throw new Error('same-book-membership');
  const captured = extractDirectoryExternalChapter(state.chapter);
  const route = externalChapters.policy.nativeReads.routes.find((route) => route.directoryChapter && route.read.origin === captured.origin);
  if (!route || state.request.url !== expandedUri(route.read, captured) ||
    state.request.referrer !== expandedUri(route.read.referrer, captured) || state.request.decode !== route.read.decode || state.request.accept !== route.read.accept) throw new Error('exact-request');
  if (state.response.finalUrl !== state.chapter.url || state.response.decode !== route.read.decode || state.response.cacheState !== 'BYPASSED') throw new Error('exact-response-no-redirect');
  return true;
}
test('closed external policy validates all four origins and rejects wrong referrer, missing directory and competing family grants', () => {
  const policy = externalChapters.policy;
  assert.equal(validators['source-policy-v1'](policy), true, ajv.errorsText(validators['source-policy-v1'].errors));
  assert.deepEqual(policyIssues(policy, { origins: externalChapters.origins }), []);
  const wrongReferrer = structuredClone(policy);
  wrongReferrer.nativeReads.routes[1].read.referrer.origin = 'https://wenku8.net';
  assert.equal(validators['source-policy-v1'](wrongReferrer), true);
  assert.ok(policyIssues(wrongReferrer, { origins: externalChapters.origins }).includes('native-binding'));
  const missingDirectory = structuredClone(policy);
  missingDirectory.nativeReads.routes.shift();
  assert.ok(policyIssues(missingDirectory, { origins: externalChapters.origins }).includes('native-binding'));
  const overlap = structuredClone(policy);
  const extra = structuredClone(overlap.nativeReads.routes[1]);
  delete extra.directoryChapter;
  extra.read.path = [{ kind:'literal',value:'novel' }, { kind:'binding',name:'bookId',type:'id' }, { kind:'literal',value:'3256' }, { kind:'binding',name:'chapterId',type:'id' }];
  extra.read.referrer = null;
  overlap.nativeReads.routes.push(extra);
  assert.ok(policyIssues(overlap, { origins: externalChapters.origins }).includes('surface-overlap'));
  for (const route of policy.nativeReads.routes.filter((route) => route.directoryChapter)) {
    for (const path of ['/novel/1/3256/125789.htm','/novel/foreign/book/anything','/novel/1/3256/index.htm'])
      assert.ok(reservedSurface(route.read, `${route.read.origin}${path}?method=escape`));
    assert.equal(nativeReadMatch(policy, 'chapter.read', { directoryGroup:'1',directoryBookId:'3256',directoryChapterId:'125789' }, {}), false);
  }
});
test('closed native directory policy separates originating book from transport parent and rejects grammar aliases', () => {
  const policy = externalChapters.nativePolicy;
  assert.equal(validators['source-policy-v1'](policy), true, ajv.errorsText(validators['source-policy-v1'].errors));
  assert.deepEqual(policyIssues(policy, { origins: externalChapters.origins }), []);
  const route = policy.nativeReads.routes[1];
  const captured = { bookId: '24680', directoryBookId: '13579', chapterId: '00091' };
  assert.equal(expandedUri(route.read, captured), 'https://www.esjzone.one/forum/13579/00091.html');
  assert.equal(expandedUri(route.read.referrer, captured), 'https://www.esjzone.one/detail/24680.html');
  assert.equal(nativeReadMatch(policy, 'chapter.read', captured, {}), false);
  for (const mutation of externalChapters.nativeInvalid) {
    const invalid = structuredClone(policy);
    let parent = invalid;
    for (const part of mutation.path.slice(0, -1)) parent = parent[part];
    parent[mutation.path.at(-1)] = mutation.value;
    assert.equal(validators['source-policy-v1'](invalid), false, mutation.path.join('.'));
  }
});
for (const vector of externalChapters.nativeHrefs.cases) test(`closed native directory href ${vector.expect}: ${vector.name}`, () => {
  const fixture = externalChapters.nativeHrefs;
  const origin = externalChapters.nativePolicy.nativeReads.routes[0].read.origin;
  const finalUrl = `${origin}/detail/${fixture.bookId}.html`;
  const anchors = vector.hrefs.map((href) => `<a href="${href}">Offline chapter</a>`).join('');
  const html = `<html><head><link rel="canonical" href="${finalUrl}"></head><body><div id="chapterList">${anchors}</div></body></html>`;
  const observe = () => {
    const observed = observedDirectoryLinks(html, finalUrl, origin);
    if (observed.size !== 1 || !observed.has(fixture.url)) throw new Error('producer-fabricated-directory-links');
    const route = externalChapters.nativePolicy.nativeReads.routes[1];
    const parent = /\/forum\/([0-9]{1,20})\//.exec(fixture.url)[1];
    const captured = { bookId: fixture.bookId, directoryBookId: parent, chapterId: fixture.chapterId };
    assert.equal(expandedUri(route.read, captured), fixture.url);
    assert.equal(expandedUri(route.read.referrer, captured), finalUrl);
    return true;
  };
  if (vector.expect === 'admitted') assert.equal(observe(), true);
  else assert.throws(observe);
});
test('external directory hrefs never acquire native empty-query normalization', () => {
  const state = structuredClone(externalChapters.base);
  for (const suffix of ['?', '?#content', '??#content', '?escape=1#content', '?escape=1?#content', '?%3F#content', '%3F#content']) {
    state.directoryHtml = externalChapters.base.directoryHtml.replace(state.chapter.url, state.chapter.url + suffix);
    assert.throws(() => externalDirectoryIssues(state), suffix);
  }
});
for (const vector of externalChapters.cases) test(`external directory provenance ${vector.expect}: ${vector.name}`, () => {
  const state = structuredClone(externalChapters.base);
  for (const change of vector.changes) {
    let parent = state;
    for (const part of change.path.slice(0, -1)) parent = parent[part];
    parent[change.path.at(-1)] = change.value;
  }
  const observe = () => exactExternalChapterRead(state, externalDirectoryIssues(state));
  if (vector.expect === 'admitted') assert.equal(observe(), true);
  else assert.throws(observe);
});
test('external directory provenance bounds lexical anchors before URL coalescing', () => {
  const state = structuredClone(externalChapters.base);
  const html = state.directoryHtml;
  const anchor = `<a href="${state.chapter.url}">Offline chapter</a>`;
  state.directoryHtml = html.replace(anchor, anchor.repeat(20000));
  assert.equal(exactExternalChapterRead(state, externalDirectoryIssues(state)), true);
  state.directoryHtml = html.replace(anchor, anchor.repeat(20001));
  assert.throws(() => externalDirectoryIssues(state), /directory-anchor-budget/);
});

test('decorated ESJ Home, Detail/directory, same-book chapter referrer and finite keyword/TAG collisions exact-match captured inputs', () => {
  const policy = policyFixture('esj-decorated-native-reading');
  assert.deepEqual(policyIssues(policy), []);
  const collision = structuredClone(policy);
  collision.nativeReads.routes[0].read.path[0] = { kind:'template',parts:[
    { kind:'literal',value:'det' }, { kind:'filterValue',id:'type',defaultValue:'0' }, { kind:'literal',value:'ail' },
  ] };
  assert.ok(policyIssues(collision).includes('surface-overlap'));
  const raw = { method:'GET', cache:'network-only',decode:'auto',referrer:`${origin}/`,encoding:null,fields:null,headers:[['accept','text/html,application/xhtml+xml']] };
  const home = { ...raw, url:`${origin}/list-01/2.html` };
  assert.equal(nativeReadMatch(policy,'home.read',{page:2,selectedFilters:{type:'0',sort:'1',tag:'all'}},home),true);
  const tag = { ...raw,url:`${origin}/tags-01/%E7%95%B0%E4%B8%96%E7%95%8C/2.html` };
  assert.equal(nativeReadMatch(policy,'home.read',{page:2,selectedFilters:{tag:'tag-0'}},tag),true);
  for (const kind of ['keyword','tag']) {
    assert.equal(nativeReadMatch(policy,'search.read',{page:2,searchKind:kind,searchValue:'\uFEFF 異世界\u00A0',selectedFilters:{type:'0',sort:'1'}},tag),true);
    assert.equal(nativeReadMatch(policy,'search.read',{page:999,searchKind:kind,searchValue:'異世界'},tag),false);
  }
  assert.equal(nativeReadMatch(policy,'search.read',{page:2,searchKind:'keyword',searchValue:' A/航线? '},tag),false);
  assert.equal(nativeReadMatch(policy,'search.read',{page:2,searchKind:'bookUrl',searchValue:'異世界'},tag),false);
  for (const operation of ['detail.read','directory.read']) {
    const book = { ...raw,url:`${origin}/detail/1571234567.html` };
    assert.equal(nativeReadMatch(policy,operation,{bookId:'1571234567'},book),true);
    assert.equal(nativeReadMatch(policy,operation,{bookId:'999'},book),false);
  }
  const chapter = { ...raw,url:`${origin}/forum/1571234567/125789.html`,referrer:`${origin}/detail/1571234567.html` };
  assert.equal(nativeReadMatch(policy,'chapter.read',{bookId:'1571234567',chapterId:'125789'},chapter),true);
  assert.equal(nativeReadMatch(policy,'chapter.read',{bookId:'1571234567',chapterId:'125789'},{...chapter,referrer:`${origin}/detail/999.html`}),false);
  assert.equal(nativeReadMatch(policy,'home.read',{page:2,selectedFilters:{tag:'tag-0'}},{...tag,url:tag.url.replace('%E7','%e7')}),false);
});

test('public forum recognition coexists with findpost but never grants forum/account transport or changes plain search', () => {
  const policy = policyFixture('public-forum-recognition-with-native-findpost');
  assert.deepEqual(policyIssues(policy), []);
  const without = structuredClone(policy); delete without.recognizedBookUrls;
  for (const path of ['/thread-123-1-1.html','/forum.php?mod=viewthread&tid=123','/forum.php?mod=viewthread&tid=123&mobile=2'])
    assert.deepEqual(recognizedPublicBookUrl(policy,origin+path),{bookId:'123',canonicalUrl:origin+path});
  const request = {method:'GET',cache:'network-only',decode:'auto',referrer:origin+'/',encoding:null,fields:null,
    headers:[['accept','text/html,application/xhtml+xml']],url:origin+'/forum.php?mod=redirect&goto=findpost&ptid=123&pid=99'};
  assert.equal(nativeReadMatch(policy,'forum.resolve',{bookId:'123',threadId:'123',pid:'99'},request),true);
  assert.equal(nativeReadMatch(policy,'forum.resolve',{bookId:'123',threadId:'123',pid:'99'},
    {...request,url:origin+'/forum.php?mod=viewthread&tid=123'}),false);
  assert.equal(recognizedPublicBookUrl(policy,request.url),null);
  for (const path of ['/forum.php?mod=spacecp&uid=123','/forum.php?mod=viewthread&tid=123&token=secret',
    '/forum.php?tid=123&mod=viewthread','/forum.php?mod=viewthread&tid=123&mobile=1',
    '/forum.php?mod=viewthread&tid=123&mobile=2&page=2','/thread-%31%32%33-1-1.html',
    '/api/mobile/index.php?module=forumdisplay&version=1&fid=49&page=1'])
    assert.equal(recognizedPublicBookUrl(policy,origin+path),null);
  for (const candidate of [policy,without]) {
    assert.equal(ordinarySourcePolicyAllows(candidate,{method:'GET',url:origin+'/forum.php?mod=viewthread&tid=123'}),false);
    assert.equal(ordinarySourcePolicyAllows(candidate,{method:'GET',url:origin+'/search.php?mod=forum'}),true);
  }
});
