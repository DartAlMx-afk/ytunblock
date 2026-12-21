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
  isValidMsiName,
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
    // Never fall back to the real installer\dist from tests: each fixture gets
    // an isolated (by default non-existent) Windows directory.
    windowsDistDir: overrides.windowsDistDir ?? path.join(distDir, '__no_windows__'),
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
    assert.deepEqual(await response.json(), {
      ok: true,
      windows: { available: false, versionName: null, msiUrl: null },
    });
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
    assert.ok(html.includes('Windows-сборка не найдена'), 'Windows block shows the empty state without an MSI');
    assert.ok(!html.includes('href="/download-windows"'), 'no Windows download link without an MSI');
    assert.ok(!html.includes('/update-windows.json'), 'no Windows feed link without an MSI');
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

test('isValidMsiName accepts only bare relative MSI file names', () => {
  assert.equal(isValidMsiName('YtUnblock-Setup.msi'), true);
  assert.equal(isValidMsiName('YtUnblock-Setup-2.0.msi'), true);
  for (const name of [
    '',
    null,
    '/YtUnblock-Setup.msi',
    '../YtUnblock-Setup.msi',
    '..\\YtUnblock-Setup.msi',
    'sub/YtUnblock-Setup.msi',
    'sub\\YtUnblock-Setup.msi',
    'http://192.168.1.5/YtUnblock-Setup.msi',
    'YtUnblock-Setup.msi?x=1',
    'YtUnblock-Setup.msi#frag',
    'YtUnblock-Setup.msi%00.txt',
    'YtUnblock-Setup.exe',
    'update-windows.json',
    '.hidden.msi',
  ]) {
    assert.equal(isValidMsiName(name), false, `must reject ${String(name)}`);
  }
});

test('Windows API: update feed, MSI HEAD/Range download, redirect, page block and stale metadata', async (t) => {
  const distDir = await makeTempDir(t);
  const winDir = await makeTempDir(t);
  const outsideDir = await makeTempDir(t);
  const apk120 = makeBuffer(4000, 2);
  await writeStableApk(path.join(distDir, 'YtUnblock-android-1.2.0-web.apk'), apk120, stableDate(20000));

  const msiName = 'YtUnblock-Setup.msi';
  const msi = makeBuffer(9000, 41);
  const msiPath = path.join(winDir, msiName);
  await fsp.writeFile(msiPath, msi);
  await fsp.writeFile(path.join(winDir, 'update-windows.json'), JSON.stringify({
    versionName: '1.2.2',
    msiUrl: msiName,
    sha256: sha256(msi),
    size: msi.length,
    notes: 'Проверка обновлений в Windows, исправления стабильности и безопасности',
  }));
  // Files that must never be served from installer\dist.
  await fsp.writeFile(path.join(winDir, 'other.msi'), makeBuffer(512, 7));
  await fsp.writeFile(path.join(winDir, 'server.mjs'), 'TOP-SECRET-INSIDE-WINDOWS-DIST');
  await fsp.writeFile(path.join(outsideDir, msiName), makeBuffer(100, 3));
  await fsp.writeFile(path.join(outsideDir, 'server.mjs'), 'TOP-SECRET-OUTSIDE');

  const fixture = await startFixtureServer(distDir, { windowsDistDir: winDir });
  t.after(() => fixture.close());
  const { base } = fixture;

  // /update-windows.json: 200, exact format, relative msiUrl, lowercase sha256.
  {
    const response = await fetch(`${base}/update-windows.json`);
    assert.equal(response.status, 200);
    assert.match(response.headers.get('content-type'), /^application\/json; charset=utf-8$/i);
    assert.equal(response.headers.get('cache-control'), 'no-store');
    const json = await response.json();
    assert.deepEqual(Object.keys(json).sort(), ['msiUrl', 'notes', 'sha256', 'size', 'versionName']);
    assert.equal(json.versionName, '1.2.2');
    assert.equal(json.msiUrl, msiName);
    assert.ok(!json.msiUrl.startsWith('/'), 'msiUrl must be relative (no leading slash)');
    assert.ok(!/^[a-z][a-z0-9+.-]*:/i.test(json.msiUrl), 'msiUrl must not contain a scheme/host');
    assert.ok(!json.msiUrl.includes('/') && !json.msiUrl.includes('\\'));
    assert.equal(json.sha256, sha256(msi));
    assert.equal(json.sha256, json.sha256.toLowerCase());
    assert.equal(json.size, msi.length);
    assert.equal(json.notes, 'Проверка обновлений в Windows, исправления стабильности и безопасности');
  }

  // /health reports the Windows package.
  {
    const health = await (await fetch(`${base}/health`)).json();
    assert.deepEqual(health, {
      ok: true,
      windows: { available: true, versionName: '1.2.2', msiUrl: msiName },
    });
  }

  // /download-windows redirects to the MSI.
  {
    const response = await fetch(`${base}/download-windows`, { redirect: 'manual' });
    assert.equal(response.status, 302);
    assert.equal(response.headers.get('location'), '/YtUnblock-Setup.msi');
    assert.equal(response.headers.get('cache-control'), 'no-store');
  }

  const msiUrl = `${base}/${msiName}`;
  const msiContentType = 'application/x-msi';
  const msiDisposition = 'attachment; filename="YtUnblock-Setup.msi"';

  // Full GET.
  {
    const response = await fetch(msiUrl);
    assert.equal(response.status, 200);
    assert.equal(response.headers.get('content-type'), msiContentType);
    assert.equal(response.headers.get('content-disposition'), msiDisposition);
    assert.equal(response.headers.get('accept-ranges'), 'bytes');
    assert.equal(response.headers.get('content-length'), String(msi.length));
    assert.deepEqual(Buffer.from(await response.arrayBuffer()), msi);
  }

  // HEAD.
  {
    const response = await fetch(msiUrl, { method: 'HEAD' });
    assert.equal(response.status, 200);
    assert.equal(response.headers.get('content-type'), msiContentType);
    assert.equal(response.headers.get('content-disposition'), msiDisposition);
    assert.equal(response.headers.get('accept-ranges'), 'bytes');
    assert.equal(response.headers.get('content-length'), String(msi.length));
    assert.equal((await response.arrayBuffer()).byteLength, 0);
  }

  // Range 206, suffix range, HEAD+Range, 416 and malformed Range fallback.
  {
    const range = await fetch(msiUrl, { headers: { Range: 'bytes=0-1023' } });
    assert.equal(range.status, 206);
    assert.equal(range.headers.get('content-range'), `bytes 0-1023/${msi.length}`);
    assert.equal(range.headers.get('content-length'), '1024');
    assert.equal(range.headers.get('content-type'), msiContentType);
    assert.equal(range.headers.get('content-disposition'), msiDisposition);
    assert.deepEqual(Buffer.from(await range.arrayBuffer()), msi.subarray(0, 1024));

    const suffix = await fetch(msiUrl, { headers: { Range: 'bytes=-100' } });
    assert.equal(suffix.status, 206);
    assert.equal(suffix.headers.get('content-range'), `bytes ${msi.length - 100}-${msi.length - 1}/${msi.length}`);
    assert.deepEqual(Buffer.from(await suffix.arrayBuffer()), msi.subarray(msi.length - 100));

    const headRange = await fetch(msiUrl, { method: 'HEAD', headers: { Range: 'bytes=10-19' } });
    assert.equal(headRange.status, 206);
    assert.equal(headRange.headers.get('content-length'), '10');
    assert.equal((await headRange.arrayBuffer()).byteLength, 0);

    const unsatisfiable = await fetch(msiUrl, { headers: { Range: 'bytes=999999-' } });
    assert.equal(unsatisfiable.status, 416);
    assert.equal(unsatisfiable.headers.get('content-range'), `bytes */${msi.length}`);

    const malformed = await fetch(msiUrl, { headers: { Range: 'bytes=0-1, 5-6' } });
    assert.equal(malformed.status, 200);
    assert.deepEqual(Buffer.from(await malformed.arrayBuffer()), msi);
  }

  // Page contains the Windows block with actual version, size, SHA-256 and instructions.
  {
    const response = await fetch(`${base}/`);
    assert.equal(response.status, 200);
    const html = await response.text();
    assert.ok(html.includes('YtUnblock для Windows'));
    assert.ok(html.includes('Версия 1.2.2 · Windows 10/11 x64'));
    assert.ok(html.includes('href="/download-windows"'));
    assert.ok(html.includes('Скачать для Windows (MSI)'));
    assert.ok(html.includes('href="/update-windows.json"'));
    assert.ok(html.includes('id="win-sha256"'));
    assert.ok(html.includes(sha256(msi)));
    assert.ok(html.includes('Windows 10/11 x64'));
    assert.ok(html.includes('SmartScreen'));
    assert.ok(html.includes('«Подробнее» → «Выполнить в любом случае»'));
    assert.ok(html.includes('Проверка обновлений в Windows, исправления стабильности и безопасности'));
    assert.ok(html.includes(`href="/${msiName}"`));
    assert.ok(!html.includes('Windows-сборка не найдена'));
    assert.ok(!html.includes('{{'), 'no template tokens may remain');
    assert.ok(!html.includes('https://'), 'no external CDN/URLs');
  }

  // Concurrent requests share the in-flight MSI hash promise.
  {
    const results = await Promise.all(Array.from({ length: 5 }, () => fetch(`${base}/update-windows.json`).then((r) => r.json())));
    for (const json of results) {
      assert.equal(json.versionName, '1.2.2');
      assert.equal(json.sha256, sha256(msi));
      assert.equal(json.size, msi.length);
    }
  }

  // Path traversal and non-allow-listed files are never served from installer\dist.
  {
    for (const badPath of [
      '/server.mjs',
      '/other.msi',
      '/..%2f..%2fserver.mjs',
      '/..%5cserver.mjs',
      '/%2e%2e%2fserver.mjs',
      '/YtUnblock-Setup.msi%00.txt',
      '/YtUnblock-Setup.msi%00',
      '/YtUnblock-Setup.msi%2f..%2fserver.mjs',
      '/..%5cWindows%5cwin.ini',
      '/..%2f..%2fupdate-windows.json',
      '/update-windows.json%00.txt',
    ]) {
      const response = await fetch(`${base}${badPath}`);
      assert.equal(response.status, 404, `expected 404 for ${badPath}`);
      const text = await response.text();
      assert.ok(!text.includes('TOP-SECRET'), `leaked file content for ${badPath}`);
      assert.ok(!text.includes('import http from'), `leaked server source for ${badPath}`);
    }
  }

  // Rebuilding the MSI leaves update-windows.json stale: the server recomputes
  // size/SHA-256 from the real file and invalidates the hash cache.
  {
    const replacement = makeBuffer(9100, 43);
    await fsp.writeFile(msiPath, replacement);
    const response = await fetch(`${base}/update-windows.json`);
    assert.equal(response.status, 200);
    const json = await response.json();
    assert.equal(json.versionName, '1.2.2');
    assert.equal(json.msiUrl, msiName);
    assert.equal(json.sha256, sha256(replacement));
    assert.notEqual(json.sha256, sha256(msi));
    assert.equal(json.size, replacement.length);
    const page = await (await fetch(`${base}/`)).text();
    assert.ok(page.includes(sha256(replacement)));
  }

  // Removing the MSI turns the feed back into 503 and hides the download.
  {
    await fsp.rm(msiPath, { force: true });
    const update = await fetch(`${base}/update-windows.json`);
    assert.equal(update.status, 503);
    assert.equal(update.headers.get('cache-control'), 'no-store');
    const json = await update.json();
    assert.equal(json.error, 'windows_update_unavailable');
    assert.equal(json.msiUrl, undefined);
    assert.equal(json.sha256, undefined);

    const redirect = await fetch(`${base}/download-windows`, { redirect: 'manual' });
    assert.equal(redirect.status, 404);
    assert.equal((await fetch(msiUrl)).status, 404);

    const page = await (await fetch(`${base}/`)).text();
    assert.ok(page.includes('Windows-сборка не найдена'));
    assert.ok(!page.includes('href="/download-windows"'));

    const health = await (await fetch(`${base}/health`)).json();
    assert.deepEqual(health, {
      ok: true,
      windows: { available: false, versionName: null, msiUrl: null },
    });
  }
});

test('Windows API: missing feed returns 503 but keeps the default MSI downloadable', async (t) => {
  const distDir = await makeTempDir(t);
  const winDir = await makeTempDir(t);
  const msi = makeBuffer(4096, 21);
  await fsp.writeFile(path.join(winDir, 'YtUnblock-Setup.msi'), msi);

  const fixture = await startFixtureServer(distDir, { windowsDistDir: winDir });
  t.after(() => fixture.close());
  const { base } = fixture;

  const update = await fetch(`${base}/update-windows.json`);
  assert.equal(update.status, 503);
  const json = await update.json();
  assert.equal(json.error, 'windows_update_unavailable');

  const redirect = await fetch(`${base}/download-windows`, { redirect: 'manual' });
  assert.equal(redirect.status, 302);
  assert.equal(redirect.headers.get('location'), '/YtUnblock-Setup.msi');

  const direct = await fetch(`${base}/YtUnblock-Setup.msi`);
  assert.equal(direct.status, 200);
  assert.deepEqual(Buffer.from(await direct.arrayBuffer()), msi);

  const page = await (await fetch(`${base}/`)).text();
  assert.ok(page.includes('Windows-сборка не найдена'));
  assert.ok(!page.includes('href="/download-windows"'));
  assert.ok(!page.includes('{{'));

  const health = await (await fetch(`${base}/health`)).json();
  assert.equal(health.windows.available, false);
  assert.equal(health.windows.versionName, null);
  assert.equal(health.windows.msiUrl, 'YtUnblock-Setup.msi');
});

test('Windows API: invalid or malicious update-windows.json is rejected safely', async (t) => {
  const distDir = await makeTempDir(t);
  const winDir = await makeTempDir(t);
  const outsideDir = await makeTempDir(t);
  const secret = makeBuffer(256, 99);
  await fsp.writeFile(path.join(outsideDir, 'secret.msi'), secret);
  await fsp.writeFile(path.join(outsideDir, 'YtUnblock-Setup.msi'), secret);
  await fsp.writeFile(path.join(winDir, 'YtUnblock-Setup.msi'), makeBuffer(300, 5));
  await fsp.writeFile(path.join(winDir, 'secret.msi'), secret);
  const feedPath = path.join(winDir, 'update-windows.json');

  const fixture = await startFixtureServer(distDir, { windowsDistDir: winDir });
  t.after(() => fixture.close());
  const { base } = fixture;

  const validMeta = {
    versionName: '1.2.2',
    msiUrl: 'YtUnblock-Setup.msi',
    sha256: sha256(makeBuffer(300, 5)),
    size: 300,
    notes: 'ok',
  };

  // Broken JSON -> 503, no crash; default MSI stays downloadable directly.
  await fsp.writeFile(feedPath, '{ this is not json');
  let update = await fetch(`${base}/update-windows.json`);
  assert.equal(update.status, 503);
  assert.equal((await update.json()).error, 'windows_update_unavailable');
  assert.equal((await fetch(`${base}/YtUnblock-Setup.msi`)).status, 200);

  // feed msiUrl values that try to escape the directory, use a URL or a
  // subdirectory must be rejected (503) and never served via /download-windows.
  for (const badUrl of [
    '../secret.msi',
    '..\\secret.msi',
    'sub/YtUnblock-Setup.msi',
    '/YtUnblock-Setup.msi',
    'http://192.168.1.50/YtUnblock-Setup.msi',
    'https://example.com/YtUnblock-Setup.msi',
    'file:///C:/Windows/win.ini',
    'secret.exe',
    '',
  ]) {
    await fsp.writeFile(feedPath, JSON.stringify({ ...validMeta, msiUrl: badUrl }));
    update = await fetch(`${base}/update-windows.json`);
    assert.equal(update.status, 503, `expected 503 for msiUrl ${JSON.stringify(badUrl)}`);
    assert.equal((await update.json()).error, 'windows_update_unavailable');
    const page = await (await fetch(`${base}/`)).text();
    assert.ok(page.includes('Windows-сборка не найдена'));
    assert.ok(!page.includes(sha256(secret)), `secret hash leaked for ${badUrl}`);
  }
  for (const badPath of ['/secret.msi', '/..%2fsecret.msi', '/..%5csecret.msi']) {
    const response = await fetch(`${base}${badPath}`);
    assert.equal(response.status, 404);
    assert.ok(!(await response.text()).includes('TOP-SECRET'));
  }

  // Valid feed naming a missing MSI must not fall back to a different MSI.
  await fsp.writeFile(feedPath, JSON.stringify({ ...validMeta, msiUrl: 'Missing-Setup.msi' }));
  update = await fetch(`${base}/update-windows.json`);
  assert.equal(update.status, 503);
  assert.equal((await fetch(`${base}/download-windows`, { redirect: 'manual' })).status, 404);
  assert.equal((await fetch(`${base}/YtUnblock-Setup.msi`)).status, 404);

  // Missing versionName / non-object JSON -> 503.
  for (const payload of ['[]', '"text"', 'null', JSON.stringify({ ...validMeta, versionName: '' })]) {
    await fsp.writeFile(feedPath, payload);
    update = await fetch(`${base}/update-windows.json`);
    assert.equal(update.status, 503);
    assert.equal((await update.json()).error, 'windows_update_unavailable');
  }

  // UTF-8 BOM is tolerated; uppercase sha256 in metadata is normalized/lowercased
  // and a stale size/sha256 is replaced by the real MSI values.
  await fsp.writeFile(
    feedPath,
    '\uFEFF' + JSON.stringify({ ...validMeta, sha256: '0'.repeat(64), size: 1, notes: 'Заметки' }),
  );
  update = await fetch(`${base}/update-windows.json`);
  assert.equal(update.status, 200);
  const json = await update.json();
  assert.equal(json.versionName, '1.2.2');
  assert.equal(json.msiUrl, 'YtUnblock-Setup.msi');
  assert.equal(json.sha256, validMeta.sha256);
  assert.equal(json.sha256, json.sha256.toLowerCase());
  assert.equal(json.size, 300);
  assert.equal(json.notes, 'Заметки');
});
