// SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
// SPDX-License-Identifier: Apache-2.0

import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';
import Ajv2020 from 'ajv/dist/2020.js';
import addFormats from 'ajv-formats';

const loadJson = async (path) => JSON.parse(await readFile(new URL(path, import.meta.url)));
const createAjv = () => {
  const ajv = new Ajv2020({ allErrors: true, strict: true });
  addFormats(ajv);
  return ajv;
};

for (const { label, schemaPath, fixturePath } of [
  {
    label: 'tsuyomi-transfer v1',
    schemaPath: '../schemas/tsuyomi-transfer-v1.schema.json',
    fixturePath: '../fixtures/transfer/valid-minimal.json',
  },
  {
    label: 'tsuyomi-transfer v2',
    schemaPath: '../schemas/tsuyomi-transfer-v2.schema.json',
    fixturePath: '../fixtures/transfer/valid-v2.json',
  },
  {
    label: 'tsuyomi-transfer v3',
    schemaPath: '../schemas/tsuyomi-transfer-v3.schema.json',
    fixturePath: '../fixtures/transfer/valid-v3-retained-unpinned.json',
  },
  {
    label: 'tsuyomi-transfer v4',
    schemaPath: '../schemas/tsuyomi-transfer-v4.schema.json',
    fixturePath: '../fixtures/transfer/valid-v4-reader-bookmarks.json',
  },
  {
    label: 'tsuyomi-transfer v5',
    schemaPath: '../schemas/tsuyomi-transfer-v5.schema.json',
    fixturePath: '../fixtures/transfer/valid-v5-semantic-bookmarks.json',
  },
  {
    label: 'tsuyomi-transfer v6 local publication metadata',
    schemaPath: '../schemas/tsuyomi-transfer-v6.schema.json',
    fixturePath: '../fixtures/transfer/valid-v6-local-publication.json',
  },
  {
    label: 'tsuyomi-transfer v6 deterministic TXT options and cover identity',
    schemaPath: '../schemas/tsuyomi-transfer-v6.schema.json',
    fixturePath: '../fixtures/transfer/valid-v6-local-txt.json',
  },

  {
    label: 'tsuyomi Reader document v2',
    schemaPath: '../schemas/reader-document-v2.schema.json',
    fixturePath: '../fixtures/reader/valid-reader-document-v2.json',
  },
  {
    label: 'hxp manifest v1',
    schemaPath: '../schemas/hxp-manifest-v1.schema.json',
    fixturePath: '../fixtures/hxp/valid-minimal-manifest.json',
  },
  {
    label: 'hxp manifest v2 local unsigned',
    schemaPath: '../schemas/hxp-manifest-v2.schema.json',
    fixturePath: '../fixtures/hxp/valid-local-unsigned-v2-manifest.json',
  },
  {
    label: 'hxp update check v2',
    schemaPath: '../schemas/hxp-update-check-v2.schema.json',
    fixturePath: '../fixtures/hxp/valid-update-check-v2.json',
  },
  {
    label: 'tsuyomi signed extension repository v1',
    schemaPath: '../schemas/tsuyomi-repository-v1.schema.json',
    fixturePath: '../fixtures/repository/valid-catalog.json',
  },
  {
    label: 'tsuyomi repository subscription link v1',
    schemaPath: '../schemas/tsuyomi-repository-subscription-link-v1.schema.json',
    fixturePath: '../fixtures/repository/valid-subscription-link.json',
  },
]) {
  test(`${label} accepts its valid fixture`, async () => {
    const ajv = createAjv();
    const validate = ajv.compile(await loadJson(schemaPath));
    assert.equal(validate(await loadJson(fixturePath)), true, ajv.errorsText(validate.errors));
  });
}

test('tsuyomi-transfer v1 rejects a record without a stable remote identity', async () => {
  const ajv = createAjv();
  const validate = ajv.compile(await loadJson('../schemas/tsuyomi-transfer-v1.schema.json'));
  const document = await loadJson('../fixtures/transfer/valid-minimal.json');
  delete document.library[0].identity.remoteBookId;
  assert.equal(validate(document), false);
});

test('tsuyomi-transfer v1 rejects v2-only completion and reader fields', async () => {
  const ajv = createAjv();
  const validate = ajv.compile(await loadJson('../schemas/tsuyomi-transfer-v1.schema.json'));
  const document = await loadJson('../fixtures/transfer/valid-minimal.json');
  document.library[0].completedChapterIds = ['67889'];
  document.preferences = { reader: { horizontalMargin: 32 } };
  assert.equal(validate(document), false);
});

test('tsuyomi-transfer v3 requires local pin state and rejects unpinned manual membership', async () => {
  const ajv = createAjv();
  const validate = ajv.compile(await loadJson('../schemas/tsuyomi-transfer-v3.schema.json'));
  const valid = await loadJson('../fixtures/transfer/valid-v3-retained-unpinned.json');
  const invalid = await loadJson('../fixtures/transfer/invalid-v3-unpinned-shelf-membership.json');

  delete valid.library[0].localPin;
  assert.equal(validate(valid), false);
  assert.equal(validate(invalid), false);
});

test('tsuyomi-transfer v4 requires chapter bookmarks and rejects invalid Reader typography', async () => {
  const ajv = createAjv();
  const validate = ajv.compile(await loadJson('../schemas/tsuyomi-transfer-v4.schema.json'));
  for (const fixture of [
    'invalid-v4-missing-bookmarks.json',
    'invalid-v4-reader-preferences.json',
  ]) {
    assert.equal(validate(await loadJson(`../fixtures/transfer/${fixture}`)), false, fixture);
  }
});

test('tsuyomi-transfer v5 requires locator bookmark arrays and enforces their aggregate bound', async () => {
  const ajv = createAjv();
  const validate = ajv.compile(await loadJson('../schemas/tsuyomi-transfer-v5.schema.json'));
  const missing = await loadJson('../fixtures/transfer/invalid-v5-missing-bookmarks.json');
  assert.equal(validate(missing), false);

  const oversized = await loadJson('../fixtures/transfer/valid-v5-semantic-bookmarks.json');
  oversized.library[0].bookmarks = Array.from({ length: 20001 }, () => structuredClone(oversized.library[0].bookmarks[0]));
  assert.equal(validate(oversized), false);
});

test('tsuyomi-transfer v5 stays closed to v4 chapter bookmarks while semantic fixtures retain a valid shape', async () => {
  const ajv = createAjv();
  const validate = ajv.compile(await loadJson('../schemas/tsuyomi-transfer-v5.schema.json'));
  const legacyField = await loadJson('../fixtures/transfer/valid-v5-semantic-bookmarks.json');
  legacyField.library[0].bookmarkedChapterIds = [];
  assert.equal(validate(legacyField), false);

  for (const fixture of [
    'invalid-v5-foreign-bookmark-document.json',
    'invalid-v5-duplicate-bookmark-position.json',
  ]) {
    assert.equal(validate(await loadJson(`../fixtures/transfer/${fixture}`)), true, fixture);
  }
});

test('tsuyomi-transfer v6 requires portable local metadata and excludes private original handles', async () => {
  const ajv = createAjv();
  const validate = ajv.compile(await loadJson('../schemas/tsuyomi-transfer-v6.schema.json'));
  const valid = await loadJson('../fixtures/transfer/valid-v6-local-publication.json');
  assert.equal(validate(valid), true, ajv.errorsText(validate.errors));
  for (const revision of [null, 42, '', 'a'.repeat(257)]) {
    const invalid = structuredClone(valid);
    invalid.library[0].progress.revision = revision;
    assert.equal(validate(invalid), false);
  }

  for (const fixture of [
    'invalid-v6-private-original-handle.json',
    'invalid-v6-local-uuid.json',
  ]) {
    assert.equal(validate(await loadJson(`../fixtures/transfer/${fixture}`)), false, fixture);
  }

  const missingMetadata = structuredClone(valid);
  delete missingMetadata.library[0].localPublication;
  assert.equal(validate(missingMetadata), false);
  const remoteWithLocalMetadata = structuredClone(valid);
  remoteWithLocalMetadata.library[0].identity = {
    origin: 'remote',
    sourceId: 'org.tsuyomi.example',
    remoteBookId: 'remote-1',
  };
  assert.equal(validate(remoteWithLocalMetadata), false);
});

test('transfer v6 requires canonical TXT options exactly for TXT and only opaque cover UUIDs', async () => {
  const ajv = createAjv();
  const validate = ajv.compile(await loadJson('../schemas/tsuyomi-transfer-v6.schema.json'));
  const fixture = await loadJson('../fixtures/transfer/valid-v6-local-txt.json');
  const txtIndex = fixture.library.findIndex((book) => book.localPublication?.format === 'txt');
  const publication = fixture.library[txtIndex].localPublication;
  for (const charsetName of [null, 'UTF-8', 'UTF-16LE', 'UTF-16BE', 'UTF-32LE', 'UTF-32BE', 'GB18030', 'Big5']) {
    publication.txtOptions.charsetName = charsetName;
    assert.equal(validate(fixture), true, ajv.errorsText(validate.errors));
  }
  for (const alter of [
    (value) => { delete value.txtOptions; },
    (value) => { value.format = 'epub'; },
    (value) => { value.originalAvailable = true; },
    (value) => { value.providerUri = 'content://fixture/book'; },
    (value) => { value.coverResourceId = 'content://fixture/cover'; },
    (value) => { value.coverResourceId = '/private/cover.png'; },
    (value) => { value.coverResourceId = '4637570B-1109-48BA-8A1B-256E868CA14C'; },
    (value) => { value.coverResourceId = null; },
  ]) {
    const document = structuredClone(fixture);
    alter(document.library[txtIndex].localPublication);
    assert.equal(validate(document), false);
  }
  const noCover = structuredClone(fixture);
  delete noCover.library[txtIndex].localPublication.coverResourceId;
  assert.equal(validate(noCover), true, ajv.errorsText(validate.errors));
  const url = structuredClone(fixture);
  url.library[txtIndex].coverUrl = 'https://fixture.test/cover';
  assert.equal(validate(url), false);
});

test('all legacy transfer schemas remain closed to origin, local metadata, options and cover identity', async () => {
  const fixtures = ['valid-minimal.json', 'valid-v2.json', 'valid-v3-retained-unpinned.json', 'valid-v4-reader-bookmarks.json', 'valid-v5-semantic-bookmarks.json'];
  const ajv = createAjv();
  for (const [index, name] of fixtures.entries()) {
    const validate = ajv.compile(await loadJson(`../schemas/tsuyomi-transfer-v${index + 1}.schema.json`));
    const legacy = await loadJson(`../fixtures/transfer/${name}`);
    assert.equal(validate(legacy), true, ajv.errorsText(validate.errors));
    const origin = structuredClone(legacy);
    origin.library[0].identity.origin = 'remote';
    assert.equal(validate(origin), false);
    const local = structuredClone(legacy);
    local.library[0].localPublication = { format: 'txt', originalSha256: 'a'.repeat(64), originalSizeBytes: 1, coverResourceId: '4637570b-1109-48ba-8a1b-256e868ca14c', txtOptions: { charsetName: null, headingSelections: [], paragraphsPerSection: 128 } };
    assert.equal(validate(local), false);
  }
});

test('tsuyomi-transfer v3 remains closed to v4 bookmark and Reader fields', async () => {
  const ajv = createAjv();
  const validate = ajv.compile(await loadJson('../schemas/tsuyomi-transfer-v3.schema.json'));
  const bookmarked = await loadJson('../fixtures/transfer/valid-v3-retained-unpinned.json');
  bookmarked.library[0].bookmarkedChapterIds = [];
  assert.equal(validate(bookmarked), false);

  const dual = await loadJson('../fixtures/transfer/valid-v3-retained-unpinned.json');
  dual.preferences = { reader: { flow: 'dual' } };
  assert.equal(validate(dual), false);
});
test('tsuyomi repository v1 rejects unsigned shape changes and unsafe package URLs', async () => {
  const ajv = createAjv();
  const validate = ajv.compile(await loadJson('../schemas/tsuyomi-repository-v1.schema.json'));
  const unknown = await loadJson('../fixtures/repository/invalid-catalog-unknown-field.json');
  assert.equal(validate(unknown), false);

  const credentialed = await loadJson('../fixtures/repository/valid-catalog.json');
  credentialed.signed.packages[0].downloadUrl = 'https://user@example.test/fixture.hxp';
  assert.equal(validate(credentialed), false);
});

test('HXP schema versions forbid unsigned v1, signed v2, missing signing, and forged publisher identity', async () => {
  const ajv = createAjv();
  const signed = ajv.compile(await loadJson('../schemas/hxp-manifest-v1.schema.json'));
  const unsigned = ajv.compile(await loadJson('../schemas/hxp-manifest-v2.schema.json'));
  const v1 = await loadJson('../fixtures/hxp/valid-minimal-manifest.json');
  const v2 = await loadJson('../fixtures/hxp/valid-local-unsigned-v2-manifest.json');
  assert.equal(signed(v1), true, ajv.errorsText(signed.errors));
  assert.equal(unsigned(v2), true, ajv.errorsText(unsigned.errors));
  assert.equal(signed(v2), false);
  assert.equal(unsigned(v1), false);
  for (const fixture of [
    'invalid-local-unsigned-v2-missing-signing.json',
    'invalid-local-unsigned-v2-mixed-signing.json',
  ]) {
    assert.equal(unsigned(await loadJson(`../fixtures/hxp/${fixture}`)), false, fixture);
  }
  assert.equal(signed({ ...v1, signing: { algorithm: 'none' } }), false);
  assert.equal(unsigned({ ...v2, signing: { algorithm: 'Ed25519', keyId: 'signed-publisher', signatureFile: 'signature.ed25519' } }), false);
});

test('hxp manifest v1 rejects non-HTTPS network origins', async () => {
  const ajv = createAjv();
  const validate = ajv.compile(await loadJson('../schemas/hxp-manifest-v1.schema.json'));
  const manifest = await loadJson('../fixtures/hxp/valid-minimal-manifest.json');
  manifest.capabilities.network.origins = ['http://www.wenku8.net'];
  assert.equal(validate(manifest), false);
});

test('hxp manifest v1 rejects undeclared remote-library operations', async () => {
  const ajv = createAjv();
  const validate = ajv.compile(await loadJson('../schemas/hxp-manifest-v1.schema.json'));
  const manifest = await loadJson('../fixtures/hxp/valid-minimal-manifest.json');
  manifest.capabilities.remoteLibrary.writeOperations.push('replace');
  assert.equal(validate(manifest), false);
});

test('hxp manifest v1 keeps source Home optional and rejects source-controlled layout', async () => {
  const ajv = createAjv();
  const validate = ajv.compile(await loadJson('../schemas/hxp-manifest-v1.schema.json'));
  const withoutHome = await loadJson('../fixtures/hxp/valid-minimal-manifest.json');
  delete withoutHome.capabilities.home;
  assert.equal(validate(withoutHome), true, ajv.errorsText(validate.errors));

  const injectedLayout = await loadJson('../fixtures/hxp/valid-minimal-manifest.json');
  injectedLayout.capabilities.home.layout = 'source-controlled';
  assert.equal(validate(injectedLayout), false);
});

test('hxp update check v2 requires explicit complete source-order evidence', async () => {
  const ajv = createAjv();
  const validate = ajv.compile(await loadJson('../schemas/hxp-update-check-v2.schema.json'));
  assert.equal(validate(await loadJson('../fixtures/hxp/valid-update-check-v2.json')), true, ajv.errorsText(validate.errors));
  for (const fixture of [
    'invalid-update-check-v2-raw-url.json',
    'invalid-update-check-v2-incomplete.json',
    'invalid-update-check-v2-missing-order.json',
  ]) {
    assert.equal(validate(await loadJson(`../fixtures/hxp/${fixture}`)), false, fixture);
  }
});

test('hxp manifest v1 permits only the signed read-only update check grammar', async () => {
  const ajv = createAjv();
  const validate = ajv.compile(await loadJson('../schemas/hxp-manifest-v1.schema.json'));
  const manifest = await loadJson('../fixtures/hxp/valid-minimal-manifest.json');
  manifest.capabilities.updateCheck = {
    version: 2,
    origin: 'https://www.wenku8.net',
    method: 'GET',
    path: '/modules/article/reader.php',
    parameters: { aid: { kind: 'remoteBookId' } },
  };
  assert.equal(validate(manifest), true, ajv.errorsText(validate.errors));
  manifest.capabilities.updateCheck.method = 'POST';
  assert.equal(validate(manifest), false);
  manifest.capabilities.updateCheck.method = 'GET';
  manifest.capabilities.updateCheck.parameters.aid = { kind: 'cursor' };
  assert.equal(validate(manifest), false);
});

test('both manifest versions admit only the closed native update opt-in', async () => {
  for (const version of [1, 2]) {
    const ajv = createAjv();
    const validate = ajv.compile(await loadJson(`../schemas/hxp-manifest-v${version}.schema.json`));
    const manifest = await loadJson(`../fixtures/hxp/${version === 1 ? 'valid-minimal-manifest' : 'valid-local-unsigned-v2-manifest'}.json`);
    manifest.capabilities.updateCheck = { version: 2, nativeRouting: { version: 1 } };
    assert.equal(validate(manifest), true, ajv.errorsText(validate.errors));
    for (const nativeRouting of [null, {}, { version: 2 }, { version: 1, path: '/detail' }]) {
      manifest.capabilities.updateCheck = { version: 2, nativeRouting };
      assert.equal(validate(manifest), false);
    }
    for (const field of ['origin', 'method', 'path', 'parameters', 'referrerPath']) {
      manifest.capabilities.updateCheck = { version: 2, nativeRouting: { version: 1 }, [field]: field === 'parameters' ? {} : '/detail' };
      assert.equal(validate(manifest), false);
    }
  }
});

test('hxp manifest v1 requires signed policies for remote read, targets, and writes', async () => {
  const ajv = createAjv();
  const validate = ajv.compile(await loadJson('../schemas/hxp-manifest-v1.schema.json'));
  for (const policy of ['read', 'targets', 'add', 'remove', 'move']) {
    const manifest = await loadJson('../fixtures/hxp/valid-minimal-manifest.json');
    delete manifest.capabilities.remoteLibrary.policies[policy];
    assert.equal(validate(manifest), false, `${policy} policy must be required`);
  }
});

test('hxp remote fixed parameter rule requires its exact literal', async () => {
  const ajv = createAjv();
  const validate = ajv.compile(await loadJson('../schemas/hxp-manifest-v1.schema.json'));
  const manifest = await loadJson('../fixtures/hxp/valid-minimal-manifest.json');
  delete manifest.capabilities.remoteLibrary.policies.add.parameters.action.value;
  assert.equal(validate(manifest), false);
});

test('hxp remote redirect aliases are fixed GET destinations', async () => {
  const ajv = createAjv();
  const validate = ajv.compile(await loadJson('../schemas/hxp-manifest-v1.schema.json'));
  const manifest = await loadJson('../fixtures/hxp/valid-minimal-manifest.json');
  assert.equal(validate(manifest), true, ajv.errorsText(validate.errors));
  manifest.capabilities.remoteLibrary.policies.add.redirects[0].method = 'POST';
  assert.equal(validate(manifest), false);
  manifest.capabilities.remoteLibrary.policies.add.redirects[0].method = 'GET';
  manifest.capabilities.remoteLibrary.policies.add.redirects[0].parameters.aid = { kind: 'remoteBookId' };
  assert.equal(validate(manifest), false);
});

test('hxp remote parameter names are nonblank and bounded', async () => {
  const ajv = createAjv();
  const validate = ajv.compile(await loadJson('../schemas/hxp-manifest-v1.schema.json'));

  const blankRedirect = await loadJson('../fixtures/hxp/valid-minimal-manifest.json');
  blankRedirect.capabilities.remoteLibrary.policies.add.redirects[0].parameters['   '] = { kind: 'fixed', value: 'added' };
  assert.equal(validate(blankRedirect), false);

  const longRedirect = await loadJson('../fixtures/hxp/valid-minimal-manifest.json');
  longRedirect.capabilities.remoteLibrary.policies.add.redirects[0].parameters['a'.repeat(257)] = { kind: 'fixed', value: 'added' };
  assert.equal(validate(longRedirect), false);

  const blankOperation = await loadJson('../fixtures/hxp/valid-minimal-manifest.json');
  blankOperation.capabilities.remoteLibrary.policies.add.parameters['\t'] = { kind: 'fixed', value: 'added' };
  assert.equal(validate(blankOperation), false);
});

test('hxp parameter-name length counts astral Unicode code points', async () => {
  const ajv = createAjv();
  const validate = ajv.compile(await loadJson('../schemas/hxp-manifest-v1.schema.json'));

  const maximum = await loadJson('../fixtures/hxp/valid-minimal-manifest.json');
  maximum.capabilities.remoteLibrary.policies.add.redirects[0].parameters['😀'.repeat(256)] = { kind: 'fixed', value: 'added' };
  assert.equal(validate(maximum), true, ajv.errorsText(validate.errors));

  const oversized = await loadJson('../fixtures/hxp/valid-minimal-manifest.json');
  oversized.capabilities.remoteLibrary.policies.add.redirects[0].parameters['😀'.repeat(257)] = { kind: 'fixed', value: 'added' };
  assert.equal(validate(oversized), false);
});

test('hxp manifest v1 validates remove and move remote operation policies', async () => {
  const ajv = createAjv();
  const validate = ajv.compile(await loadJson('../schemas/hxp-manifest-v1.schema.json'));
  const manifest = await loadJson('../fixtures/hxp/valid-minimal-manifest.json');
  manifest.capabilities.remoteLibrary.policies.remove = {
    origin: 'https://www.wenku8.net',
    method: 'POST',
    path: '/modules/article/bookcase.php',
    parameters: { action: { kind: 'fixed', value: 'remove' }, aid: { kind: 'remoteBookId' } },
  };
  manifest.capabilities.remoteLibrary.policies.move = {
    origin: 'https://www.wenku8.net',
    method: 'POST',
    path: '/modules/article/bookcase.php',
    parameters: {
      action: { kind: 'fixed', value: 'move' },
      aid: { kind: 'remoteBookId' },
      target: { kind: 'targetId' },
    },
  };
  assert.equal(validate(manifest), true, ajv.errorsText(validate.errors));
});


test('unreleased transfer-v6 preserves explicit cover purpose and legacy-private absence', async () => {
  const validate = createAjv().compile(await loadJson('../schemas/tsuyomi-transfer-v6.schema.json'));
  const value = await loadJson('../fixtures/transfer/valid-v6-cover-purpose.json');
  assert.equal(validate(value), true);
  assert.equal(validate(await loadJson('../fixtures/transfer/invalid-v6-cover-purpose.json')), false);
  const legacy = structuredClone(value); delete legacy.library[0].coverPurpose;
  assert.equal(validate(legacy), true); // Runtime default remains source-authenticated, never public.
  const missingCover = structuredClone(value); delete missingCover.library[0].coverUrl;
  assert.equal(validate(missingCover), false);
  const explicitNull = structuredClone(value); explicitNull.library[0].coverPurpose = null;
  assert.equal(validate(explicitNull), false);
});

for (const [label, schemaPath, fixturePath] of [
  ['v1', '../schemas/hxp-manifest-v1.schema.json', '../fixtures/hxp/valid-minimal-manifest.json'],
  ['v2', '../schemas/hxp-manifest-v2.schema.json', '../fixtures/hxp/valid-local-unsigned-v2-manifest.json'],
]) {
  test(`hxp manifest ${label} accepts a safe relative display.icon svg path and rejects unsafe values`, async () => {
    const ajv = createAjv();
    const validate = ajv.compile(await loadJson(schemaPath));
    const valid = await loadJson(fixturePath);
    valid.display.icon = 'assets/icon.svg';
    assert.equal(validate(valid), true, ajv.errorsText(validate.errors));

    for (const bad of ['', '/icon.svg', '../icon.svg', 'assets/../icon.svg', 'assets/icon.png', 'assets/icon.svgz', null, `${'a'.repeat(509)}.svg`]) {
      const candidate = await loadJson(fixturePath);
      candidate.display.icon = bad;
      assert.equal(validate(candidate), false, `expected ${label} to reject display.icon=${JSON.stringify(bad)}`);
    }
  });
}

