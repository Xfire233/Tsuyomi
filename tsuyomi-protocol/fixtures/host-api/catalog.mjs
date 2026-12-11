// SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
// SPDX-License-Identifier: Apache-2.0

// Example catalogue service: a successful empty search returns exactly [].
const sourceId = 'org.example.catalog';
globalThis.tsuyomiExtension = {
  getSearchDescriptorV1() {
    return { schemaVersion: 1, sourceId, queryKinds: ['keyword'], filters: [],
      authorRequiresId: false, directoryAvailable: false };
  },
  buildSearchRequestV1(request) {
    return { url: 'https://catalog.example/search', method: 'GET',
      query: [{ name: 'q', value: request.value }], queryEncoding: 'utf-8',
      decode: 'utf-8', cache: 'network-only' };
  },
  classifyPage(text) { return text.trim() === '[]' ? 'ok' : 'malformed'; },
  parseSearchStepV1(text, finalUrl, request, step) {
    if (step !== 0 || text.trim() !== '[]') throw new Error('unexpected catalogue');
    return { kind: 'page', page: { schemaVersion: 1, sourceId,
      requestId: request.requestId, items: [], nextCursor: null } };
  },
};
