import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import fsp from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';

import {
  createApp,
  parseApkName,
  parseSemver,
  compareSemver,
  selectLatestApk,
  sortCandidatesForListing,
  parseRangeHeader,
  resolveVersionCode,
  parsePort,
  detectLanHost,
} from './server.mjs';

const SERVER_DIR = path.dirname(fileURLToPath(import.meta.url));
const PUBLIC_DIR = path.join(SERVER_DIR, 'public');
const VERSION_CODES_PATH = path.join(SERVER_DIR, 'version-codes.json');
const NOTES_PATH = path.join(SERVER_DIR, 'notes.json');

function makeBuffer(size, seed = 1) {
  const buffer = Buffer.alloc(size);
  for (let index = 0; index < size; index += 1) {
    buffer[index] = (index * 31 + seed * 17) % 251;
  }
  return buffer;
}

function sha256(buffer) {
  return crypto.createHash('sha256').update(buffer).digest('hex');
}

function stableDate(ageMs = 10000) {
  return new Date(Date.now() - ageMs);
}

async function makeTempDir(t) {
  const directory = await fsp.mkdtemp(path.join(os.tmpdir(), 'ytunblock-server-test-'));
  t.after(() => fsp.rm(directory, { recursive: true, force: true }));
  return directory;
}

/**
 * Write an APK and backdate its mtime: the server only serves files whose mtime
 * is older than APK_STABLE_AGE_MS so that partially copied APKs are ignored.
 */
async function writeStableApk(filePath, data, mtime = stableDate(15000)) {
  await fsp.writeFile(filePath, data);
  await fsp.utimes(filePath, mtime, mtime);
}

async function startFixtureServer(distDir, overrides = {}) {
  const handler = createApp({
    distDir,
    publicDir: PUBLIC_DIR,
    versionCodesPath: overrides.versionCodesPath ?? VERSION_CODES_PATH,
    notesPath: overrides.notesPath ?? NOTES_PATH,
    lanHost: '192.168.1.100',
    port: 8080,
  });
  const server = http.createServer(handler);
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(0, '127.0.0.1', resolve);
  });
  const base = `http://127.0.0.1:${server.address().port}`;
  return {
    base,
    close: () => new Promise((resolve) => {
      server.close(resolve);
      server.closeAllConnections?.();
    }),
  };
}

test('detectLanHost prefers physical LAN IPv4, filters virtual/Tailscale and honors routeAddress', () => {
  assert.equal(detectLanHost({}), '192.168.1.100');
  assert.equal(detectLanHost({ lo: [{ address: '127.0.0.1', family: 'IPv4', internal: true }] }), '192.168.1.100');
  assert.equal(detectLanHost({
    eth0: [
      { address: '169.254.10.20', family: 'IPv4', internal: false },
      { address: '10.0.0.5', family: 'IPv4', internal: false },
    ],
    wifi: [{ address: '192.168.50.7', family: 'IPv4', internal: false }],
  }), '192.168.50.7');
  assert.equal(detectLanHost({
    eth0: [
      { address: '172.20.0.1', family: 'IPv4', internal: false },
      { address: '10.1.2.3', family: 'IPv4', internal: false },
    ],
  }), '10.1.2.3');
  assert.equal(detectLanHost({ eth0: [{ address: '172.20.0.1', family: 'IPv4', internal: false }] }), '172.20.0.1');

  // Tailscale / CGNAT 100.64.0.0/10 is never offered as the LAN address.
  assert.equal(detectLanHost({
    tailscale0: [{ address: '100.100.1.1', family: 'IPv4', internal: false }],
    eth0: [{ address: '192.168.31.42', family: 'IPv4', internal: false }],
  }), '192.168.31.42');
  assert.equal(detectLanHost({
    tailscale0: [{ address: '100.64.0.10', family: 'IPv4', internal: false }],
  }), '192.168.1.100');

  // Virtual adapters (Hyper-V/WSL/VMware/VirtualBox) are deprioritized even
  // when their address looks like a usual private LAN.
  assert.equal(detectLanHost({
    'vEthernet (Default Switch)': [{ address: '192.168.56.1', family: 'IPv4', internal: false }],
    'Wi-Fi': [{ address: '10.0.0.15', family: 'IPv4', internal: false }],
  }), '10.0.0.15');
  assert.equal(detectLanHost({
    'VMware Network Adapter VMnet8': [{ address: '192.168.229.1', family: 'IPv4', internal: false }],
    'VirtualBox Host-Only Network': [{ address: '192.168.56.1', family: 'IPv4', internal: false }],
    eth0: [{ address: '172.24.5.9', family: 'IPv4', internal: false }],
  }), '172.24.5.9');

  // The default-route interface wins over the 192.168 > 10 > 172 preference.
  assert.equal(detectLanHost({
    eth0: [{ address: '10.8.0.5', family: 'IPv4', internal: false }],
    wlan0: [{ address: '192.168.1.20', family: 'IPv4', internal: false }],
  }, { routeAddress: '10.8.0.5' }), '10.8.0.5');
  // Unknown routeAddress falls back to the regular preference.
  assert.equal(detectLanHost({
    eth0: [{ address: '10.8.0.5', family: 'IPv4', internal: false }],
    wlan0: [{ address: '192.168.1.20', family: 'IPv4', internal: false }],
  }, { routeAddress: '172.16.9.9' }), '192.168.1.20');
});

test('APK name parsing accepts web and legacy builds and rejects everything else', () => {
  assert.deepEqual(parseApkName('YtUnblock-android-1.2.0-web.apk'), { versionName: '1.2.0', isWeb: true });
  assert.deepEqual(parseApkName('YtUnblock-android-1.2.0-beta.1-web.apk'), { versionName: '1.2.0-beta.1', isWeb: true });
  assert.deepEqual(parseApkName('YtUnblock-android-1.0.0.apk'), { versionName: '1.0.0', isWeb: false });
  assert.deepEqual(parseApkName('YtUnblock-android-1.0.0-arm64.apk'), { versionName: '1.0.0', isWeb: false });
  assert.deepEqual(parseApkName('YtUnblock-android-1.0.0-universal.apk'), { versionName: '1.0.0', isWeb: false });

  for (const name of [
    'YtUnblockCompanion-debug.apk',
    'YtUnblockVpn-debug.apk',
    'YtUnblock-android-web.apk',
    'YtUnblock-android-1.2-web.apk',
    'YtUnblock-android-1.2.0-web.apk.exe',
    'YtUnblock-android-1.2.0-web.apk.',
    '../YtUnblock-android-1.2.0-web.apk',
    '..\\YtUnblock-android-1.2.0-web.apk',
    'sub/YtUnblock-android-1.2.0-web.apk',
    'server.mjs',
    '',
    null,
  ]) {
    assert.equal(parseApkName(name), null, `must reject ${String(name)}`);
  }
});

test('semver comparison follows precedence, not string order', () => {
  assert.equal(parseSemver('1.2.0').prerelease.length, 0);
  assert.equal(parseSemver('not-a-version'), null);
  assert.ok(compareSemver('1.10.0', '1.9.9') > 0);
  assert.ok(compareSemver('2.0.0', '1.99.99') > 0);
  assert.ok(compareSemver('1.2.0', '1.2.0-rc.1') > 0);
  assert.ok(compareSemver('1.2.0-beta.11', '1.2.0-beta.2') > 0);
  assert.ok(compareSemver('1.2.0-beta.1', '1.2.0-beta.a') < 0);
  assert.equal(compareSemver('1.2.0+build.1', '1.2.0+build.2'), 0);
  assert.equal(compareSemver('1.2.0', '1.2.0'), 0);
});

test('selection prefers web builds, then highest semver, then newest mtime', () => {
  const candidate = (name, versionName, isWeb, mtimeMs) => ({ name, versionName, isWeb, mtimeMs });

  const webWinsOverLegacy = selectLatestApk([
    candidate('YtUnblock-android-9.9.9.apk', '9.9.9', false, 999),
    candidate('YtUnblock-android-1.1.1-web.apk', '1.1.1', true, 100),
    candidate('YtUnblock-android-1.2.0-web.apk', '1.2.0', true, 50),
  ]);
  assert.equal(webWinsOverLegacy.name, 'YtUnblock-android-1.2.0-web.apk');

  const webOnly = selectLatestApk([
    candidate('YtUnblock-android-1.10.0-web.apk', '1.10.0', true, 10),
    candidate('YtUnblock-android-1.9.9-web.apk', '1.9.9', true, 999),
  ]);
  assert.equal(webOnly.name, 'YtUnblock-android-1.10.0-web.apk');

  const legacyFallback = selectLatestApk([
    candidate('YtUnblock-android-1.0.0.apk', '1.0.0', false, 500),
    candidate('YtUnblock-android-1.0.0-arm64.apk', '1.0.0', false, 700),
    candidate('YtUnblock-android-0.9.0.apk', '0.9.0', false, 999),
  ]);
  assert.equal(legacyFallback.name, 'YtUnblock-android-1.0.0-arm64.apk');

  const tied = [
    candidate('a.apk', '1.2.0', true, 100),
    candidate('b.apk', '1.2.0', true, 200),
  ];
  assert.equal(selectLatestApk(tied).name, 'b.apk');
  assert.equal(selectLatestApk([]), null);

  const listed = sortCandidatesForListing([
    candidate('YtUnblock-android-1.0.0.apk', '1.0.0', false, 300),
    candidate('YtUnblock-android-1.2.0-web.apk', '1.2.0', true, 100),
    candidate('YtUnblock-android-1.1.1-web.apk', '1.1.1', true, 200),
  ]);
  assert.deepEqual(listed.map((item) => item.name), [
    'YtUnblock-android-1.2.0-web.apk',
    'YtUnblock-android-1.1.1-web.apk',
    'YtUnblock-android-1.0.0.apk',
  ]);
});

test('version-codes.json maps releases and unknown versions never get a computed code', async () => {
  const mapping = JSON.parse(await fsp.readFile(VERSION_CODES_PATH, 'utf8'));
  assert.equal(mapping['1.0.0'], 1);
  assert.equal(mapping['1.1.0'], 2);
  assert.equal(mapping['1.1.1'], 3);
  assert.equal(mapping['1.2.0'], 4);
  assert.equal(mapping['1.2.1'], 5);

  assert.equal(resolveVersionCode('1.1.1', mapping), 3);
  assert.equal(resolveVersionCode('1.2.0', mapping), 4);
  assert.equal(resolveVersionCode('1.2.1', mapping), 5);

  // No computed fallbacks: an unmapped version must not yield 10201/10202/...
  // (that is larger than real codes and causes an endless update prompt).
  const fixedMapping = { '1.0.0': 1, '1.1.0': 2, '1.1.1': 3, '1.2.0': 4, '1.2.1': 5 };
  assert.equal(resolveVersionCode('1.2.2', fixedMapping), null);
  assert.equal(resolveVersionCode('1.3.0', fixedMapping), null);
  assert.equal(resolveVersionCode('2.0.0', fixedMapping), null);
  assert.equal(resolveVersionCode('1.2.1', fixedMapping), 5);
  assert.equal(resolveVersionCode('garbage', mapping), null);
  assert.equal(resolveVersionCode('1.2.0', {}), null);
  assert.equal(resolveVersionCode('1.2.0', { '1.2.0': -1 }), null);
  assert.equal(resolveVersionCode('1.2.0', { '1.2.0': '4' }), null);
  assert.equal(resolveVersionCode('1.2.0', null), null);
  assert.equal(resolveVersionCode('1.2.0', { '1.2.0': 4 }), 4);

  const notes = JSON.parse(await fsp.readFile(NOTES_PATH, 'utf8'));
  assert.equal(notes['1.2.0'], 'Кнопки встроены в интерфейс YouTube, обновлённые экраны, обновление по сети');
});

test('parseRangeHeader handles single ranges, suffixes, clamping and bad headers', () => {
  assert.deepEqual(parseRangeHeader('bytes=0-1023', 5000), { start: 0, end: 1023 });
  assert.deepEqual(parseRangeHeader('bytes=1000-', 5000), { start: 1000, end: 4999 });
  assert.deepEqual(parseRangeHeader('bytes=-500', 5000), { start: 4500, end: 4999 });
  assert.deepEqual(parseRangeHeader('bytes=-99999', 5000), { start: 0, end: 4999 });
  assert.deepEqual(parseRangeHeader('bytes=4999-9999', 5000), { start: 4999, end: 4999 });
  assert.deepEqual(parseRangeHeader('  bytes=0-0  ', 1), { start: 0, end: 0 });
  assert.deepEqual(parseRangeHeader('bytes=0-999999999999999999999999', 5000), { start: 0, end: 4999 });

  assert.equal(parseRangeHeader('bytes=5000-', 5000), 'unsatisfiable');
  assert.equal(parseRangeHeader('bytes=6000-7000', 5000), 'unsatisfiable');
  assert.equal(parseRangeHeader('bytes=20-10', 5000), 'unsatisfiable');
  assert.equal(parseRangeHeader('bytes=-0', 5000), 'unsatisfiable');
  assert.equal(parseRangeHeader('bytes=0-1', 0), 'unsatisfiable');

  // Malformed or multi-range headers are ignored, so the server sends 200 + full body.
  assert.equal(parseRangeHeader(undefined, 5000), null);
  assert.equal(parseRangeHeader('bytes=0-1, 5-6', 5000), null);
  assert.equal(parseRangeHeader('items=0-5', 5000), null);
  assert.equal(parseRangeHeader('bytes=abc', 5000), null);
  assert.equal(parseRangeHeader('bytes=-', 5000), null);
});

test('port parsing validates env values', () => {
  assert.equal(parsePort('8080'), 8080);
  assert.equal(parsePort(0), 0);
  assert.throws(() => parsePort('abc'), /PORT/);
  assert.throws(() => parsePort('70000'), /PORT/);
  assert.throws(() => parsePort('-1'), /PORT/);
});

test('HTTP API: selects newest web APK, serves page/update/range and picks up a new build live', async (t) => {
  const distDir = await makeTempDir(t);
  const outsideDir = await makeTempDir(t);
  const file111 = makeBuffer(4096, 1);
  const file120 = makeBuffer(5000, 2);
  const file130 = makeBuffer(6000, 3);

  await writeStableApk(path.join(distDir, 'YtUnblock-android-1.1.1-web.apk'), file111, stableDate(30000));
  await writeStableApk(path.join(distDir, 'YtUnblock-android-1.2.0-web.apk'), file120, stableDate(25000));
  await fsp.writeFile(path.join(distDir, 'readme.txt'), 'not an apk');
  await fsp.writeFile(path.join(distDir, 'YtUnblockCompanion-debug.apk'), 'not served');
  await fsp.writeFile(path.join(distDir, 'server.mjs'), 'TOP-SECRET-INSIDE-DIST');
  await fsp.writeFile(path.join(outsideDir, 'server.mjs'), 'TOP-SECRET-OUTSIDE-DIST');

  const fixture = await startFixtureServer(distDir);
  t.after(() => fixture.close());
  const { base } = fixture;

  // /health
  {
    const response = await fetch(`${base}/health`);
    assert.equal(response.status, 200);
    assert.match(response.headers.get('content-type'), /^application\/json; charset=utf-8$/i);
    assert.equal(response.headers.get('cache-control'), 'no-store');
    assert.deepEqual(await response.json(), { ok: true });
  }

  // /update.json points to the highest web version
  {
    const response = await fetch(`${base}/update.json`);
    assert.equal(response.status, 200);
    assert.match(response.headers.get('content-type'), /^application\/json; charset=utf-8$/i);
    assert.equal(response.headers.get('cache-control'), 'no-store');
    const json = await response.json();
    assert.deepEqual(Object.keys(json).sort(), ['apkUrl', 'notes', 'sha256', 'size', 'versionCode', 'versionName']);
    assert.equal(json.versionName, '1.2.0');
    assert.equal(json.versionCode, 4);
    assert.equal(json.apkUrl, '/YtUnblock-android-1.2.0-web.apk');
    assert.ok(json.apkUrl.startsWith('/'));
    assert.equal(json.sha256, sha256(file120));
    assert.equal(json.size, file120.length);
    assert.equal(json.notes, 'Кнопки встроены в интерфейс YouTube, обновлённые экраны, обновление по сети');
  }

  // /download is a 302 to the current APK
  {
    const response = await fetch(`${base}/download`, { redirect: 'manual' });
    assert.equal(response.status, 302);
    assert.equal(response.headers.get('location'), '/YtUnblock-android-1.2.0-web.apk');
    assert.equal(response.headers.get('cache-control'), 'no-store');
  }

  const apkUrl = `${base}/YtUnblock-android-1.2.0-web.apk`;
  const apkContentType = 'application/vnd.android.package-archive';
  const apkDisposition = 'attachment; filename="YtUnblock-android-1.2.0-web.apk"';

  // Full GET of the APK
  {
    const response = await fetch(apkUrl);
    assert.equal(response.status, 200);
    assert.equal(response.headers.get('content-type'), apkContentType);
    assert.equal(response.headers.get('content-disposition'), apkDisposition);
    assert.equal(response.headers.get('accept-ranges'), 'bytes');
    assert.equal(response.headers.get('content-length'), String(file120.length));
    assert.deepEqual(Buffer.from(await response.arrayBuffer()), file120);
  }

  // HEAD returns headers without a body
  {
    const response = await fetch(apkUrl, { method: 'HEAD' });
    assert.equal(response.status, 200);
    assert.equal(response.headers.get('content-type'), apkContentType);
    assert.equal(response.headers.get('content-disposition'), apkDisposition);
    assert.equal(response.headers.get('accept-ranges'), 'bytes');
    assert.equal(response.headers.get('content-length'), String(file120.length));
    assert.equal((await response.arrayBuffer()).byteLength, 0);
  }

  // Range: first 1024 bytes -> 206
  {
    const response = await fetch(apkUrl, { headers: { Range: 'bytes=0-1023' } });
    assert.equal(response.status, 206);
    assert.equal(response.headers.get('content-range'), `bytes 0-1023/${file120.length}`);
    assert.equal(response.headers.get('content-length'), '1024');
    assert.equal(response.headers.get('content-type'), apkContentType);
    assert.equal(response.headers.get('content-disposition'), apkDisposition);
    assert.equal(response.headers.get('accept-ranges'), 'bytes');
    const body = Buffer.from(await response.arrayBuffer());
    assert.equal(body.length, 1024);
    assert.deepEqual(body, file120.subarray(0, 1024));
  }

  // Range: suffix and open-ended
  {
    const suffix = await fetch(apkUrl, { headers: { Range: 'bytes=-100' } });
    assert.equal(suffix.status, 206);
    assert.equal(suffix.headers.get('content-range'), `bytes ${file120.length - 100}-${file120.length - 1}/${file120.length}`);
    assert.deepEqual(Buffer.from(await suffix.arrayBuffer()), file120.subarray(file120.length - 100));

    const openEnded = await fetch(apkUrl, { headers: { Range: 'bytes=4900-' } });
    assert.equal(openEnded.status, 206);
    assert.equal(openEnded.headers.get('content-length'), '100');
    assert.deepEqual(Buffer.from(await openEnded.arrayBuffer()), file120.subarray(4900));
  }

  // Range on HEAD keeps 206 headers and sends no body
  {
    const response = await fetch(apkUrl, { method: 'HEAD', headers: { Range: 'bytes=0-99' } });
    assert.equal(response.status, 206);
    assert.equal(response.headers.get('content-length'), '100');
    assert.equal((await response.arrayBuffer()).byteLength, 0);
  }

  // Unsatisfiable range -> 416
  {
    const response = await fetch(apkUrl, { headers: { Range: 'bytes=999999-' } });
    assert.equal(response.status, 416);
    assert.equal(response.headers.get('content-range'), `bytes */${file120.length}`);
  }

  // Malformed / multi-range is ignored -> 200 full file
  {
    const response = await fetch(apkUrl, { headers: { Range: 'bytes=0-1, 5-6' } });
    assert.equal(response.status, 200);
    assert.deepEqual(Buffer.from(await response.arrayBuffer()), file120);
  }

  // Mobile page contains all required blocks and actual data
  {
    const response = await fetch(`${base}/`);
    assert.equal(response.status, 200);
    assert.match(response.headers.get('content-type'), /^text\/html; charset=utf-8$/i);
    assert.equal(response.headers.get('cache-control'), 'no-store');
    assert.match(response.headers.get('content-security-policy'), /default-src 'none'/);
    const html = await response.text();
    assert.match(html, /<body class="has-apk">/);
    assert.match(html, /<meta name="viewport"/);
    assert.ok(html.includes('YtUnblock'));
    assert.ok(html.includes('для Android'));
    assert.ok(html.includes('Скачать APK'));
    assert.ok(html.includes('v1.2.0'));
    assert.ok(html.includes('versionCode 4'));
    assert.ok(html.includes('href="/download"'));
    assert.ok(html.includes('href="/update.json"'));
    assert.ok(html.includes('href="/YtUnblock-android-1.2.0-web.apk"'));
    assert.ok(html.includes(sha256(file120)));
    assert.ok(html.includes('Кнопки встроены в интерфейс YouTube, обновлённые экраны, обновление по сети'));
    assert.ok(html.includes('http://192.168.1.100:8080/'));
    assert.ok(html.includes('Как установить на телефон'));
    assert.ok(html.includes('Обновление из приложения'));
    assert.ok(html.includes('Проверить обновления'));
    assert.ok(!html.includes('{{'), 'no template tokens may remain');
    assert.ok(!html.includes('<script src='), 'no external scripts');
    assert.ok(!html.includes('https://'), 'no external CDN/URLs');
  }

  // Concurrent requests share the in-flight hash promise and stay consistent
  {
    const results = await Promise.all(Array.from({ length: 6 }, () => fetch(`${base}/update.json`).then((r) => r.json())));
    for (const json of results) {
      assert.equal(json.versionName, '1.2.0');
      assert.equal(json.versionCode, 4);
      assert.equal(json.sha256, sha256(file120));
    }
  }

  // Method and 404 handling
  {
    const post = await fetch(`${base}/`, { method: 'POST' });
    assert.equal(post.status, 405);
    assert.equal(post.headers.get('allow'), 'GET, HEAD');

    const missing = await fetch(`${base}/does-not-exist`);
    assert.equal(missing.status, 404);

    // Path traversal and non-mask files must never be served
    for (const badPath of [
      '/server.mjs',
      '/readme.txt',
      '/YtUnblockCompanion-debug.apk',
      '/..%2f..%2fserver.mjs',
      '/..%5cserver.mjs',
      '/%2e%2e%2fserver.mjs',
      '/YtUnblock-android-1.2.0-web.apk%00.txt',
      '/YtUnblock-android-1.2.0-web.apk%2f..%2fserver.mjs',
      '/YtUnblock-android-1.2.0-web.apk/..%2f..%2fserver.mjs',
      '/..%5c..%5cWindows%5cwin.ini',
    ]) {
      const response = await fetch(`${base}${badPath}`);
      assert.equal(response.status, 404, `expected 404 for ${badPath}`);
      const text = await response.text();
      assert.ok(!text.includes('TOP-SECRET'), `leaked file content for ${badPath}`);
      assert.ok(!text.includes('import http from'), `leaked server source for ${badPath}`);
    }
  }

  // Dropping a newer APK with an unmapped version switches the page and
  // /download, but /update.json refuses to invent a versionCode (503).
  {
    await writeStableApk(path.join(distDir, 'YtUnblock-android-1.3.0-web.apk'), file130, stableDate(5000));

    const updateResponse = await fetch(`${base}/update.json`);
    assert.equal(updateResponse.status, 503);
    assert.equal(updateResponse.headers.get('cache-control'), 'no-store');
    const json = await updateResponse.json();
    assert.equal(json.error, 'version_code_unavailable');
    assert.equal(json.versionCode, undefined);
    assert.equal(json.apkUrl, undefined);

    const redirect = await fetch(`${base}/download`, { redirect: 'manual' });
    assert.equal(redirect.status, 302);
    assert.equal(redirect.headers.get('location'), '/YtUnblock-android-1.3.0-web.apk');

    const page = await (await fetch(`${base}/`)).text();
    assert.ok(page.includes('v1.3.0'));
    assert.ok(page.includes('href="/YtUnblock-android-1.3.0-web.apk"'));
    assert.ok(page.includes(sha256(file130)));
    assert.ok(!page.includes('10201'));

    // Previous version stays directly downloadable by its own name.
    const oldResponse = await fetch(apkUrl);
    assert.equal(oldResponse.status, 200);
    assert.deepEqual(Buffer.from(await oldResponse.arrayBuffer()), file120);
  }

  // Replacing a mapped file with new content invalidates the SHA-256 cache (mtime changes)
  {
    await fsp.rm(path.join(distDir, 'YtUnblock-android-1.3.0-web.apk'), { force: true });
    const replacement = makeBuffer(6000, 77);
    await writeStableApk(path.join(distDir, 'YtUnblock-android-1.2.0-web.apk'), replacement, stableDate(8000));
    const response = await fetch(`${base}/update.json`);
    assert.equal(response.status, 200);
    const json = await response.json();
    assert.equal(json.versionName, '1.2.0');
    assert.equal(json.versionCode, 4);
    assert.equal(json.sha256, sha256(replacement));
    assert.notEqual(json.sha256, sha256(file120));
    assert.equal(json.size, replacement.length);
  }

  // Removing every recognized APK shows a clear empty state
  {
    for (const name of ['YtUnblock-android-1.1.1-web.apk', 'YtUnblock-android-1.2.0-web.apk', 'YtUnblock-android-1.3.0-web.apk']) {
      await fsp.rm(path.join(distDir, name), { force: true });
    }

    const pageResponse = await fetch(`${base}/`);
    assert.equal(pageResponse.status, 200);
    const html = await pageResponse.text();
    assert.match(html, /<body class="no-apk">/);
    assert.ok(html.includes('APK ещё не собран'));
    assert.ok(!html.includes('{{'));

    const updateResponse = await fetch(`${base}/update.json`);
    assert.equal(updateResponse.status, 404);
    assert.equal(updateResponse.headers.get('cache-control'), 'no-store');
    const body = await updateResponse.json();
    assert.equal(body.error, 'apk_not_built');

    const downloadResponse = await fetch(`${base}/download`, { redirect: 'manual' });
    assert.equal(downloadResponse.status, 404);

    const health = await fetch(`${base}/health`);
    assert.equal(health.status, 200);
  }
});

test('freshly written APK is ignored until its mtime is stable', async (t) => {
  const distDir = await makeTempDir(t);
  const file = makeBuffer(2048, 5);
  const apkPath = path.join(distDir, 'YtUnblock-android-1.2.1-web.apk');
  await fsp.writeFile(apkPath, file); // mtime = now, still "being copied"

  const fixture = await startFixtureServer(distDir);
  t.after(() => fixture.close());

  const early = await fetch(`${fixture.base}/update.json`);
  assert.equal(early.status, 404);
  const earlyPage = await (await fetch(`${fixture.base}/`)).text();
  assert.ok(earlyPage.includes('APK ещё не собран'));

  const past = stableDate(10000);
  await fsp.utimes(apkPath, past, past);

  const ready = await fetch(`${fixture.base}/update.json`);
  assert.equal(ready.status, 200);
  const json = await ready.json();
  assert.equal(json.versionName, '1.2.1');
  assert.equal(json.versionCode, 5);
  assert.equal(json.sha256, sha256(file));
});

test('missing, broken or incomplete version-codes.json returns 503 and logs only once', async (t) => {
  const distDir = await makeTempDir(t);
  const mapDir = await makeTempDir(t);
  const mapPath = path.join(mapDir, 'version-codes.json');
  const file120 = makeBuffer(3000, 11);
  await writeStableApk(path.join(distDir, 'YtUnblock-android-1.2.0-web.apk'), file120);

  const warnings = [];
  const originalWarn = console.warn;
  console.warn = (...args) => {
    warnings.push(args.map(String).join(' '));
  };
  t.after(() => {
    console.warn = originalWarn;
  });

  const fixture = await startFixtureServer(distDir, { versionCodesPath: mapPath });
  t.after(() => fixture.close());
  const { base } = fixture;
  const unreadableWarnings = () => warnings.filter((line) => line.includes('version-codes.json не прочитан')).length;
  const unknownVersionWarnings = () => warnings.filter((line) => line.includes('отсутствует в version-codes.json')).length;

  // 1. File does not exist yet -> 503, no false update, one log line.
  for (let i = 0; i < 3; i += 1) {
    const response = await fetch(`${base}/update.json`);
    assert.equal(response.status, 503);
    const json = await response.json();
    assert.equal(json.error, 'version_code_unavailable');
    assert.equal(json.versionCode, undefined);
  }
  assert.equal(unreadableWarnings(), 1, 'missing version-codes.json must be logged once');
  assert.equal(unknownVersionWarnings(), 1, 'unknown version must be logged once');
  assert.equal((await fetch(`${base}/`)).status, 200, 'page still works');
  assert.equal((await fetch(`${base}/download`, { redirect: 'manual' })).status, 302);

  // 2. Broken JSON -> still 503, one additional log line for the new error.
  await fsp.writeFile(mapPath, '{ this is not json');
  for (let i = 0; i < 3; i += 1) {
    const response = await fetch(`${base}/update.json`);
    assert.equal(response.status, 503);
    assert.equal((await response.json()).error, 'version_code_unavailable');
  }
  assert.equal(unreadableWarnings(), 2, 'broken JSON must be logged once per distinct error');
  assert.equal(unknownVersionWarnings(), 1);

  // 3. Valid JSON without the current version -> 503, logged once.
  await fsp.writeFile(mapPath, JSON.stringify({ '1.0.0': 1 }));
  for (let i = 0; i < 3; i += 1) {
    const response = await fetch(`${base}/update.json`);
    assert.equal(response.status, 503);
    assert.equal((await response.json()).error, 'version_code_unavailable');
  }
  assert.equal(unknownVersionWarnings(), 1);

  // 4. Invalid value type for the version -> ignored, still 503.
  await fsp.writeFile(mapPath, JSON.stringify({ '1.2.0': '4' }));
  assert.equal((await fetch(`${base}/update.json`)).status, 503);

  // 5. Fixed mapping -> update.json works again with the mapped code.
  await fsp.writeFile(mapPath, JSON.stringify({ '1.2.0': 4 }));
  const ok = await fetch(`${base}/update.json`);
  assert.equal(ok.status, 200);
  const json = await ok.json();
  assert.equal(json.versionName, '1.2.0');
  assert.equal(json.versionCode, 4);
  assert.equal(json.sha256, sha256(file120));
  assert.equal(json.size, file120.length);
});

test('legacy APK is used when no web build exists, and missing dist is handled gracefully', async (t) => {
  const distDir = await makeTempDir(t);
  const legacy = makeBuffer(2048, 9);
  await writeStableApk(path.join(distDir, 'YtUnblock-android-1.0.0.apk'), legacy);

  const fixture = await startFixtureServer(distDir);
  t.after(() => fixture.close());

  const json = await (await fetch(`${fixture.base}/update.json`)).json();
  assert.equal(json.versionName, '1.0.0');
  assert.equal(json.versionCode, 1);
  assert.equal(json.apkUrl, '/YtUnblock-android-1.0.0.apk');
  assert.equal(json.sha256, sha256(legacy));
  assert.equal(json.size, legacy.length);

  const redirect = await fetch(`${fixture.base}/download`, { redirect: 'manual' });
  assert.equal(redirect.status, 302);
  assert.equal(redirect.headers.get('location'), '/YtUnblock-android-1.0.0.apk');

  const missingDist = path.join(distDir, 'does-not-exist');
  const emptyFixture = await startFixtureServer(missingDist);
  t.after(() => emptyFixture.close());
  const page = await fetch(`${emptyFixture.base}/`);
  assert.equal(page.status, 200);
  assert.ok((await page.text()).includes('APK ещё не собран'));
  assert.equal((await fetch(`${emptyFixture.base}/update.json`)).status, 404);
  assert.equal((await fetch(`${emptyFixture.base}/health`)).status, 200);
});
