import assert from 'node:assert/strict';
import { test } from 'node:test';
import { runWeb } from './web-harness.mjs';

const did = 'did:plc:synthetic';
// Deterministic 13-char TID per id so URIs are well-formed and dedupe by URI.
const tidFor = id => '3' + (id + 'aaaaaaaaaaaa').slice(0, 12).toLowerCase().replace(/[^234567a-z]/g, 'a');
const post = (id, extra = {}) => ({
  $type: 'dev.jisaku.mosimo.post', uri: `at://${did}/dev.jisaku.mosimo.post/${tidFor(id)}`,
  text: `<script>not HTML ${id}</script>`, created: '2020-01-01T00:00:00.000Z',
  exp: '2020-01-02T00:00:00Z', ext: [{ $type: 'example.unknown.ext', future: true }], ...extra,
});
const json = data => ({ ok: true, json: async () => data });

test('actual client paginates, keeps arrival order and expired/unknown-extension text, deduplicates and refreshes removals', async () => {
  const calls = [];
  let removed = false;
  let fail = false;
  const client = await runWeb(async (input, options) => {
    const url = new URL(input);
    if (url.hostname === 'plc.directory') return json({});
    calls.push(url);
    assert.ok(options.signal instanceof AbortSignal);
    assert.equal(options.cache, 'no-store');
    if (fail) throw new Error('offline');
    if (url.searchParams.has('cursor')) return json({ records: [post('one'), post('old')] });
    return json({ records: removed ? [post('new')] : [post('one'), post('two')], cursor: '2' });
  });
  assert.equal(client.articles().length, 2);
  assert.match(client.articles()[0].querySelector('.text').textContent, /not HTML one/);
  assert.equal(client.more.hidden, false);
  await client.morePosts();
  assert.equal(client.articles().length, 3);
  assert.equal(calls.at(-1).searchParams.get('cursor'), '2');
  assert.equal(client.more.hidden, true);
  removed = true;
  await client.refresh();
  assert.equal(client.articles().length, 3);
  assert.match(client.articles()[0].querySelector('.text').textContent, /not HTML new/);
  assert.ok(!client.articles().some(a => a.querySelector('.text').textContent.includes('not HTML two')));
  fail = true;
  await client.refresh();
  assert.equal(client.articles().length, 3, 'failed refresh keeps last successful view');
  assert.match(client.status.textContent, /更新できませんでした/);
  fail = false;
  await client.refresh();
  assert.match(client.status.textContent, /最終取得/);
  assert.equal(client.more.disabled, false);
});

test('DID/URI diagnostic filters, single record response, and BSAF is not presented as Mosimo', async () => {
  const uri = `at://${did}/app.bsky.feed.post/one`;
  const client = await runWeb(async input => {
    const url = new URL(input);
    if (url.hostname === 'plc.directory') return json({});
    assert.equal(url.searchParams.get('did'), did);
    assert.equal(url.searchParams.get('uri'), uri);
    return json({ record: post('one', { uri, $type: 'app.bsky.feed.post', createdAt: '2020-01-01T00:00:00Z' }) });
  }, `?did=${did}&uri=${encodeURIComponent(uri)}`);
  assert.equal(client.articles().length, 1);
  assert.ok(client.articles()[0].querySelectorAll('.time').some(e => e.textContent.includes('BSAF 原投稿')));
  assert.equal(client.more.hidden, true);
});

test('without `created`, the time is the AppView first arrival labelled 受信, never the TID (core §6.2)', async () => {
  const seen = post('recv', { created: undefined });
  const client = await runWeb(async input => {
    if (new URL(input).hostname === 'plc.directory') return json({});
    return json({ records: [seen, post('untimed', { created: undefined })], provenance: { [seen.uri]: { firstSeenAt: '2020-01-01T00:00:00Z' } } });
  });
  assert.equal(client.articles().length, 1);
  const time = client.articles()[0].querySelector('.time');
  assert.match(time.textContent, /^受信 /);
  assert.equal(time.title, '2020-01-01T00:00:00Z');
});

test('optional public client key and override survive every page and refresh without leaking to PLC', async () => {
  const override = `?did=${did}&client_key=hvc_regression_override&appview=https://custom-appview.invalid`;
  for (const [key, search, apiOrigin, clientKey = 'hvc_test_default', hostname] of [
    ['hvc_test_default', `?did=${did}`, 'https://appview.example.org'],
    ['hvc_regression_override', override, 'https://custom-appview.invalid', undefined, 'localhost'],
    ['hvc_regression_override', override, 'https://custom-appview.invalid', undefined, '[::1]'],
    // Served from a public host, a crafted link must not change the data source.
    ['hvc_test_default', override, 'https://appview.example.org'],
    [null, `?did=${did}`, 'https://appview.example.org', null],
  ]) {
    const calls = [];
    const client = await runWeb(async input => {
      const url = new URL(input);
      calls.push(url);
      if (url.hostname === 'plc.directory') return json({});
      return json(url.searchParams.has('cursor')
        ? { records: [post('older')] }
        : { records: [post('one')], cursor: '1' });
    }, search, { appviewUrl: 'https://appview.example.org', clientKey }, hostname);
    await client.morePosts();
    await client.refresh();
    assert.equal(client.articles().length, 2);
    const apiCalls = calls.filter(url => url.pathname.startsWith('/xrpc/'));
    assert.equal(apiCalls.length, 5, 'initial page, two-page load and two-page refresh');
    assert.deepEqual(apiCalls.map(url => url.searchParams.get('cursor')), [null, null, '1', null, '1']);
    for (const url of apiCalls) {
      assert.equal(url.origin, apiOrigin);
      assert.equal(url.pathname, '/xrpc/dev.jisaku.mosimo.getFeed');
      assert.deepEqual(url.searchParams.getAll('client_key'), key ? [key] : []);
      assert.equal(url.searchParams.get('did'), did);
      assert.equal(url.searchParams.get('limit'), '50');
    }
    const plcCalls = calls.filter(url => url.hostname === 'plc.directory');
    assert.ok(plcCalls.length, 'exercise the optional identity lookup too');
    assert.ok(plcCalls.every(url => !url.searchParams.has('client_key')));
  }
});

test('stalled fetch times out and the next poll can recover', { timeout: 15000 }, async () => {
  let stalled = true;
  const client = await runWeb(async (_url, { signal }) => {
    if (!stalled) return json({ records: [] });
    return new Promise((_resolve, reject) => signal.addEventListener('abort', () => reject(signal.reason), { once: true }));
  });
  assert.match(client.status.textContent, /更新できませんでした/);
  assert.equal(client.more.disabled, false);
  stalled = false;
  await client.refresh();
  assert.match(client.status.textContent, /最終取得/);
});

test('invalid API response is an error, not a false empty-feed success; next refresh recovers', async () => {
  let valid = false;
  const client = await runWeb(async () => json(valid ? { records: [] } : {}));
  assert.match(client.status.textContent, /更新できませんでした/);
  valid = true;
  await client.refresh();
  assert.match(client.status.textContent, /最終取得/);
  assert.match(client.feed.children[0].textContent, /投稿はまだありません/);
});

test('hide-alerts toggle hides BSAF originals and hazard/official-source posts, and restores them', async () => {
  const bsaf = { $type: 'app.bsky.feed.post', uri: `at://${did}/app.bsky.feed.post/one`, text: 'bsaf alert', createdAt: '2020-01-01T00:00:00Z' };
  const hazard = post('hazard', { text: 'hazard', ext: [{ $type: 'dev.jisaku.mosimo.hazard', type: 'earthquake' }] });
  const repost = post('repost', { text: 'repost', ext: [{ $type: 'dev.jisaku.mosimo.public.bsaf' }] });
  const plain = post('plain', { text: 'plain', ext: [{ $type: 'dev.jisaku.mosimo.geo#origin', lat: 1, lon: 2 }] });
  let records = [bsaf, hazard, repost, plain];
  const client = await runWeb(async input => {
    if (new URL(input).hostname === 'plc.directory') return json({});
    return json({ records });
  });
  const texts = () => client.articles().map(a => a.querySelector('.text').textContent);
  assert.deepEqual(texts(), ['bsaf alert', 'hazard', 'repost', 'plain']);
  client.toggleAlerts(true);
  assert.deepEqual(texts(), ['plain']);
  await client.refresh();
  assert.deepEqual(texts(), ['plain'], 'stays hidden across polling');
  records = [bsaf];
  await client.refresh();
  assert.match(client.feed.children[0].textContent, /警報・注意報を隠しています/);
  client.toggleAlerts(false);
  assert.deepEqual(texts(), ['bsaf alert']);
});

test('a PLC handle is shown only when it resolves back to the same DID through the configured AppView', async () => {
  const good = 'did:plc:goodgoodgoodgoodgood', bad = 'did:plc:badbadbadbadbadbadbad';
  const claims = { [good]: 'good.example', [bad]: 'city.example.lg.jp' };
  const owners = { 'good.example': good, 'city.example.lg.jp': 'did:plc:thecitythecitythecity' };
  const resolved = [];
  const client = await runWeb(async input => {
    const url = new URL(input);
    if (url.hostname === 'plc.directory') return json({ alsoKnownAs: [`at://${claims[decodeURIComponent(url.pathname.slice(1))]}`] });
    if (url.pathname === '/xrpc/com.atproto.identity.resolveHandle') {
      resolved.push(url);
      return json({ did: owners[url.searchParams.get('handle')] });
    }
    return json({ records: [
      post('good', { uri: `at://${good}/dev.jisaku.mosimo.post/3aaaaaaaaaaaa` }),
      post('bad', { uri: `at://${bad}/dev.jisaku.mosimo.post/3aaaaaaaaaaaa` }),
    ] });
  }, '?appview=https://attacker.invalid');
  await client.identities();
  const names = client.articles().map(a => a.querySelector('.name').textContent);
  assert.deepEqual(names, ['@good.example', bad.slice(0, 16) + '…'], 'unverified claim falls back to the short DID');
  assert.equal(resolved.length, 2);
  assert.ok(resolved.every(url => url.origin === 'https://appview.example.org'), 'override ignored off localhost');
  assert.ok(resolved.every(url => url.searchParams.get('client_key') === 'hvc_test_default'));
});
