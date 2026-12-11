// SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';
import Ajv2020 from 'ajv/dist/2020.js';
import addFormats from 'ajv-formats';
const load = async (path) => JSON.parse(await readFile(new URL(`../${path}`, import.meta.url), 'utf8'));
const ajv = new Ajv2020({ strict: true, allErrors: true }); addFormats(ajv);
const validate = ajv.compile(await load('schemas/source-search-v2.schema.json'));
const fixtures = await load('fixtures/search-v2/cases.json');
for (const item of fixtures.cases) test(`search-v2 ${item.name}`, () => {
  assert.equal(validate(item.value), item.valid, ajv.errorsText(validate.errors));
});
test('v1 retains its closed GET and URL-only media grammar', async () => {
  const v1 = ajv.compile(await load('schemas/source-search-v1.schema.json'));
  for (const item of fixtures.cases.filter(({ valid }) => valid)) assert.equal(v1(item.value), false, item.name);
});
