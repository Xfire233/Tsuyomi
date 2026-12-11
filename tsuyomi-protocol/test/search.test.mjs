// SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
// SPDX-License-Identifier: Apache-2.0

import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';
import Ajv2020 from 'ajv/dist/2020.js';
import addFormats from 'ajv-formats';

const load = async (name) => JSON.parse(await readFile(new URL(`../fixtures/search/${name}.json`, import.meta.url)));
const schema = JSON.parse(await readFile(new URL('../schemas/source-search-v1.schema.json', import.meta.url)));
const ajv = new Ajv2020({ strict: true, allErrors: true });
addFormats(ajv);
const validate = ajv.compile(schema);
const descriptor = await load('valid-descriptor');
const request = await load('valid-request');
const period = ['all', 'day', 'week', 'month', 'year'];
const origins = new Set(['https://bbs.yamibo.com']);

// Schema cannot express UTF-8 byte ceilings, identity binding or descriptor membership.
const issues = (value, expected = request) => {
  const found = [];
  if (Buffer.byteLength(JSON.stringify(value), 'utf8') > 256 * 1024) found.push('size');
  const depth = (node, n = 0) => {
    if (node && typeof node === 'object') {
      if (n + 1 > 16) found.push('depth');
      for (const child of Object.values(node)) depth(child, n + 1);
    }
  };
  depth(value);
  const cursor = (token) => {
    if (token !== null && (!token.trim() || Buffer.byteLength(token, 'utf8') > 1024)) found.push('cursor');
  };
  const url = (text) => {
    const uri = new URL(text);
    if (uri.protocol !== 'https:' || uri.username || uri.password || uri.hash || !origins.has(uri.origin)) found.push('url');
  };
  if ('queryKinds' in value) {
    if (value.sourceId !== descriptor.sourceId) found.push('descriptor-source');
    if (value.authorRequiresId && !value.queryKinds.includes('author')) found.push('author-capability');
    const ids = new Set();
    for (const filter of value.filters) {
      if (ids.has(filter.id)) found.push('duplicate-filter');
      ids.add(filter.id);
      const options = filter.options.map((option) => option.value);
      if (new Set(options).size !== options.length || !options.includes(filter.defaultValue)) found.push('options');
      if (filter.scope === 'common' && (filter.id !== 'period' || filter.defaultValue !== 'all' ||
        options.length !== period.length || period.some((option) => !options.includes(option)))) found.push('common');
    }
  } else if ('value' in value) {
    if (value.sourceId !== descriptor.sourceId || !descriptor.queryKinds.includes(value.kind)) found.push('request-capability');
    if (!value.value.trim()) found.push('query');
    if (value.authorId !== null && value.kind !== 'author') found.push('author-kind');
    if (value.kind === 'author' && descriptor.authorRequiresId && value.authorId === null) found.push('author-id');
    for (const [id, option] of Object.entries(value.filters)) {
      if (!descriptor.filters.find((filter) => filter.id === id)?.options.some((item) => item.value === option)) found.push('selection');
    }
    cursor(value.cursor);
    if (value.kind === 'bookUrl') url(value.value);
  } else if ('items' in value) {
    if (value.sourceId !== expected.sourceId || value.requestId !== expected.requestId) found.push('page-attempt');
    const identities = new Set();
    for (const item of value.items) {
      const identity = JSON.stringify([item.sourceId, item.remoteBookId]);
      if (item.sourceId !== value.sourceId || identities.has(identity)) found.push('identity');
      identities.add(identity);
      url(item.canonicalUrl);
      if (item.coverUrl !== null) url(item.coverUrl);
      if (item.authorReference && (item.authorReference.sourceId !== item.sourceId ||
        descriptor.authorRequiresId && item.authorReference.id === null)) found.push('author-source');
    }
    cursor(value.nextCursor);
  } else if (value.kind === 'page') {
    found.push(...issues(value.page, expected));
  } else if (value.kind === 'request') {
    url(value.request.url);
  }
  return found;
};

for (const name of ['valid-descriptor', 'valid-request', 'valid-page', 'valid-step-page', 'valid-step-request', 'valid-error']) {
  test(`search-v1 accepts ${name}`, async () => {
    const value = await load(name);
    assert.equal(validate(value), true, ajv.errorsText(validate.errors));
    assert.deepEqual(issues(value), []);
  });
}
for (const name of ['invalid-error-extra', 'invalid-error-code', 'invalid-post', 'invalid-kind', 'invalid-extra-field',
  'invalid-descriptor-version', 'invalid-selection-shape']) {
  test(`search-v1 schema rejects ${name}`, async () => assert.equal(validate(await load(name)), false));
}
for (const name of ['semantic-invalid-page-attempt', 'semantic-invalid-page-source', 'semantic-invalid-duplicate',
  'semantic-invalid-author-source', 'semantic-invalid-filter-default', 'semantic-invalid-common-semantics',
  'semantic-invalid-credential-url', 'semantic-invalid-utf8-cursor', 'semantic-invalid-selection']) {
  test(`search-v1 consumer rejects ${name}`, async () => {
    const value = await load(name);
    assert.equal(validate(value), true, ajv.errorsText(validate.errors));
    assert.notDeepEqual(issues(value), []);
  });
}

test('search-v1 field and count ceilings reject boundary excess', async () => {
  const page = await load('valid-page');
  for (const value of [
    { ...page, items: Array(101).fill(page.items[0]) },
    { ...page, nextCursor: 'x'.repeat(1025) },
    { ...request, value: 'x'.repeat(513) },
    { ...request, requestId: 'x'.repeat(129) },
    { ...descriptor, filters: Array(17).fill(descriptor.filters[0]) },
    { ...descriptor, queryKinds: ['keyword', 'keyword'] },
    { ...descriptor, filters: [{ ...descriptor.filters[0], options: Array(33).fill(descriptor.filters[0].options[0]) }] },
  ]) assert.equal(validate(value), false);
  assert.notDeepEqual(issues({ ...request, value: ' ' }), []);
  assert.notDeepEqual(issues({ ...page, items: [{ ...page.items[0], canonicalUrl: 'https://foreign.example/book' }] }), []);
  const oversized = { ...page, items: Array.from({ length: 100 }, (_, i) => ({ ...page.items[0], remoteBookId: String(i), title: '界'.repeat(512), author: '界'.repeat(256), coverUrl: `https://bbs.yamibo.com/${'x'.repeat(2000)}` })) };
  assert.notDeepEqual(issues(oversized), []);
});

test('only one extra extension request is admitted, errors cannot stand in for terminal pages', () => {
  const step = { kind: 'request', request: { url: 'https://bbs.yamibo.com/search.php', method: 'GET', decode: 'utf-8', cache: 'network-only' } };
  const admitStep = (value, index) => {
    assert.equal(validate(value), true);
    if (value.kind === 'request') assert.equal(index, 0, 'two-step limit');
    if (value.kind === 'error') return { failure: value.code };
    return value;
  };
  assert.equal(admitStep(step, 0).kind, 'request');
  assert.throws(() => admitStep(step, 1));
  for (const code of ['invalid-input', 'cursor-expired', 'rate-limited']) {
    assert.deepEqual(admitStep({ kind: 'error', code }, 1), { failure: code });
  }
});
