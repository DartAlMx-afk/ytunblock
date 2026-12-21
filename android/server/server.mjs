#!/usr/bin/env node
/**
 * YtUnblock local APK server.
 *
 * Serves a mobile download page, the newest YtUnblock Android APK from
 * android/dist and an update manifest for the in-app updater.
 * No dependencies, no uploads, no filesystem access outside android/dist.
 */
import http from 'node:http';
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import path from 'node:path';
import os from 'node:os';
import crypto from 'node:crypto';
import dgram from 'node:dgram';
import { pipeline } from 'node:stream';
import { fileURLToPath } from 'node:url';

const SERVER_DIR = path.dirname(fileURLToPath(import.meta.url));
const ANDROID_DIR = path.resolve(SERVER_DIR, '..');
const DIST_DIR = path.join(ANDROID_DIR, 'dist');
const PUBLIC_DIR = path.join(SERVER_DIR, 'public');
const VERSION_CODES_PATH = path.join(SERVER_DIR, 'version-codes.json');
const NOTES_PATH = path.join(SERVER_DIR, 'notes.json');

const DEFAULT_PORT = 8080;
const DEFAULT_HOST = '0.0.0.0';
// LAN_IP из окружения имеет приоритет; иначе адрес ПК в локальной сети определяется
// автоматически (detectLanHost). Это значение — только запасной вариант, если
// определить адрес не удалось: замените его на IP вашего ПК.
const DEFAULT_LAN_HOST = '192.168.1.100';
const DEFAULT_NOTES = 'Обновление YtUnblock для Android.';
const APK_CONTENT_TYPE = 'application/vnd.android.package-archive';
const RANGE_UNSATISFIABLE = 'unsatisfiable';
// A freshly built/copied APK may still be written to disk. Files whose mtime is
// younger than this are ignored until they are stable.
export const APK_STABLE_AGE_MS = 2000;
const MAX_VERSION_CODE = 2100000000;
// Interface names that usually belong to virtual/tunnel adapters.
const VIRTUAL_INTERFACE_RE = /(?:virtual|vethernet|hyper-v|wsl|vmware|vmnet|virtualbox|vbox|tailscale|zerotier|wireguard|openvpn|npcap|bluetooth|loopback|pseudo|docker|^br-|^veth|^virbr|^wg\d|^tun\d|^tap\d|^zt|^utun)/i;

const PAGE_CSP = [
  "default-src 'none'",
  "style-src 'unsafe-inline'",
  "script-src 'unsafe-inline'",
  "img-src data:",
  "base-uri 'none'",
  "form-action 'none'",
  "frame-ancestors 'none'",
].join('; ');

const BASE_HEADERS = Object.freeze({
  'X-Content-Type-Options': 'nosniff',
  'Referrer-Policy': 'no-referrer',
  'X-Frame-Options': 'DENY',
});

// ---- APK name matching -----------------------------------------------------

const SEMVER_RE = /^(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?(?:\+([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?$/;
const WEB_APK_RE = /^YtUnblock-android-(\d+\.\d+\.\d+(?:-[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?)-web\.apk$/;
// Fallback for old builds when no web APK is present: 1.0.0.apk, 1.0.0-arm64.apk, 1.0.0-universal.apk.
const LEGACY_APK_RE = /^YtUnblock-android-(\d+\.\d+\.\d+)(?:-(?:arm64|universal|x86_64|armeabi-v7a|x86))?\.apk$/;

/**
 * @param {string} name file name (not a path)
 * @returns {{ versionName: string, isWeb: boolean } | null}
 */
export function parseApkName(name) {
  if (typeof name !== 'string' || name.length === 0) return null;
  let match = WEB_APK_RE.exec(name);
  if (match) return { versionName: match[1], isWeb: true };
  match = LEGACY_APK_RE.exec(name);
  if (match) return { versionName: match[1], isWeb: false };
  return null;
}

/** Parse a semver string; returns null when it is not valid semver. */
export function parseSemver(value) {
  if (typeof value !== 'string') return null;
  const match = SEMVER_RE.exec(value);
  if (!match) return null;
  return {
    major: Number(match[1]),
    minor: Number(match[2]),
    patch: Number(match[3]),
    prerelease: match[4] ? match[4].split('.') : [],
  };
}

/** Semver precedence comparison: positive when a > b, negative when a < b. */
export function compareSemver(a, b) {
  const left = parseSemver(a);
  const right = parseSemver(b);
  if (!left || !right) {
    if (!left && !right) return 0;
    return left ? 1 : -1;
  }
  for (const key of ['major', 'minor', 'patch']) {
    if (left[key] !== right[key]) return left[key] > right[key] ? 1 : -1;
  }
  const lp = left.prerelease;
  const rp = right.prerelease;
  if (lp.length === 0 && rp.length === 0) return 0;
  if (lp.length === 0) return 1; // release > prerelease
  if (rp.length === 0) return -1;
  const length = Math.max(lp.length, rp.length);
  for (let index = 0; index < length; index += 1) {
    const x = lp[index];
    const y = rp[index];
    if (x === undefined) return -1;
    if (y === undefined) return 1;
    if (x === y) continue;
    const xNumeric = /^\d+$/.test(x);
    const yNumeric = /^\d+$/.test(y);
    if (xNumeric && yNumeric) {
      const aBig = BigInt(x);
      const bBig = BigInt(y);
      if (aBig !== bBig) return aBig > bBig ? 1 : -1;
    } else if (xNumeric) {
      return -1; // numeric identifiers have lower precedence than alphanumeric ones
    } else if (yNumeric) {
      return 1;
    } else {
      return x < y ? -1 : 1;
    }
  }
  return 0;
}

/** Newest first: semver descending, then mtime descending. */
function compareCandidatesNewestFirst(a, b) {
  const byVersion = compareSemver(a.versionName, b.versionName);
  if (byVersion !== 0) return -byVersion;
  if (b.mtimeMs !== a.mtimeMs) return b.mtimeMs - a.mtimeMs;
  return a.name.localeCompare(b.name, 'en');
}

export function sortCandidatesForListing(candidates) {
  return candidates.slice().sort((a, b) => {
    if (a.isWeb !== b.isWeb) return a.isWeb ? -1 : 1; // web builds first
    return compareCandidatesNewestFirst(a, b);
  });
}

/**
 * Web APKs always win over legacy APKs. Inside the winning group the highest
 * semver wins; equal versions are resolved by the most recent mtime.
 */
export function selectLatestApk(candidates) {
  if (!Array.isArray(candidates) || candidates.length === 0) return null;
  const web = candidates.filter((candidate) => candidate.isWeb);
  const pool = web.length > 0 ? web : candidates;
  return pool.slice().sort(compareCandidatesNewestFirst)[0];
}

// ---- File discovery and hashing -------------------------------------------

/**
 * List regular APK files in distDir that match our masks. Symlinks, directories
 * and arbitrary files are ignored. Missing distDir means "no APK built yet".
 *
 * Files modified less than minAgeMs ago (or dated in the future) are skipped:
 * a file that was just created may still be a partially copied APK, and hashing
 * or serving it would produce a wrong SHA-256/update manifest.
 */
export async function scanApkCandidates(distDir = DIST_DIR, options = {}) {
  let entries;
  try {
    entries = await fsp.readdir(distDir, { withFileTypes: true });
  } catch (error) {
    if (error && (error.code === 'ENOENT' || error.code === 'ENOTDIR')) return [];
    throw error;
  }

  const now = typeof options.now === 'number' ? options.now : Date.now();
  const minAgeMs = typeof options.minAgeMs === 'number' ? options.minAgeMs : APK_STABLE_AGE_MS;

  const candidates = [];
  for (const entry of entries) {
    if (!entry.isFile()) continue;
    const parsed = parseApkName(entry.name);
    if (!parsed) continue;
    const filePath = path.join(distDir, entry.name);
    let stat;
    try {
      stat = await fsp.stat(filePath);
    } catch (error) {
      if (error && (error.code === 'ENOENT' || error.code === 'ENOTDIR')) continue;
      throw error;
    }
    if (!stat.isFile()) continue;
    if (now - stat.mtimeMs < minAgeMs) continue;
    candidates.push({
      name: entry.name,
      filePath,
      isWeb: parsed.isWeb,
      versionName: parsed.versionName,
      size: stat.size,
      mtimeMs: stat.mtimeMs,
    });
  }
  return candidates;
}

function hashFileSha256(filePath) {
  return new Promise((resolve, reject) => {
    const hash = crypto.createHash('sha256');
    const stream = fs.createReadStream(filePath);
    stream.on('error', reject);
    stream.on('data', (chunk) => hash.update(chunk));
    stream.on('end', () => resolve(hash.digest('hex')));
  });
}

// ---- Version codes and release notes --------------------------------------

/**
 * Resolve the Android versionCode from version-codes.json. Unknown versions
 * return null on purpose: a computed fallback such as 10201 would be far larger
 * than the real mapped codes (1..6) and would make every installed app see a
 * permanent "update available". Callers must refuse to offer an update instead.
 */
export function resolveVersionCode(versionName, mapping = {}) {
  if (!mapping || typeof mapping !== 'object') return null;
  const mapped = mapping[versionName];
  if (Number.isInteger(mapped) && mapped > 0 && mapped <= MAX_VERSION_CODE) return mapped;
  return null;
}

function stripBom(text) {
  return text.charCodeAt(0) === 0xfeff ? text.slice(1) : text;
}

function normalizeVersionCodes(parsed) {
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
    return { mapping: {}, error: 'ожидается объект вида {"1.2.0": 4}' };
  }
  const mapping = {};
  let invalid = 0;
  for (const [key, value] of Object.entries(parsed)) {
    if (typeof key === 'string' && key.trim() !== '' && Number.isInteger(value) && value > 0 && value <= MAX_VERSION_CODE) {
      mapping[key] = value;
    } else {
      invalid += 1;
    }
  }
  return {
    mapping,
    error: invalid > 0 ? `пропущено некорректных записей: ${invalid}` : null,
  };
}

async function readVersionCodes(filePath) {
  let text;
  try {
    text = await fsp.readFile(filePath, 'utf8');
  } catch (error) {
    if (error && error.code === 'ENOENT') return { mapping: {}, error: 'файл не найден' };
    return { mapping: {}, error: error && error.message ? error.message : String(error) };
  }
  try {
    return normalizeVersionCodes(JSON.parse(stripBom(text)));
  } catch (error) {
    return { mapping: {}, error: error && error.message ? error.message : String(error) };
  }
}

async function readReleaseNotes(filePath, versionName) {
  let text;
  try {
    text = await fsp.readFile(filePath, 'utf8');
  } catch (error) {
    if (error && error.code === 'ENOENT') return { notes: DEFAULT_NOTES, error: null };
    return { notes: DEFAULT_NOTES, error: error && error.message ? error.message : String(error) };
  }
  try {
    const parsed = JSON.parse(stripBom(text));
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      return { notes: DEFAULT_NOTES, error: 'ожидается JSON-объект' };
    }
    if (typeof parsed[versionName] === 'string' && parsed[versionName].trim()) {
      return { notes: parsed[versionName].trim(), error: null };
    }
    if (typeof parsed.default === 'string' && parsed.default.trim()) {
      return { notes: parsed.default.trim(), error: null };
    }
    return { notes: DEFAULT_NOTES, error: null };
  } catch (error) {
    return { notes: DEFAULT_NOTES, error: error && error.message ? error.message : String(error) };
  }
}

// ---- HTTP Range support ----------------------------------------------------

/**
 * Parse a single "bytes=" Range header.
 * @returns {null | 'unsatisfiable' | {start: number, end: number}}
 *   null means "ignore the header and send the full 200 response".
 */
export function parseRangeHeader(header, size) {
  if (typeof header !== 'string') return null;
  const match = /^\s*bytes=(\d*)-(\d*)\s*$/.exec(header);
  if (!match) return null; // malformed or multi-range: ignore, serve full file
  const [, rawStart, rawEnd] = match;
  if (rawStart === '' && rawEnd === '') return null;
  if (!Number.isSafeInteger(size) || size <= 0) return RANGE_UNSATISFIABLE;

  const total = BigInt(size);
  if (rawStart === '') {
    // Suffix range: bytes=-N (last N bytes).
    const suffix = BigInt(rawEnd);
    if (suffix === 0n) return RANGE_UNSATISFIABLE;
    const length = suffix >= total ? total : suffix;
    return { start: Number(total - length), end: size - 1 };
  }

  const start = BigInt(rawStart);
  if (start >= total) return RANGE_UNSATISFIABLE;
  let end;
  if (rawEnd === '') {
    end = total - 1n;
  } else {
    const requestedEnd = BigInt(rawEnd);
    if (requestedEnd < start) return RANGE_UNSATISFIABLE;
    end = requestedEnd >= total ? total - 1n : requestedEnd;
  }
  return { start: Number(start), end: Number(end) };
}

// ---- Page rendering --------------------------------------------------------

const numberRu = new Intl.NumberFormat('ru-RU');
const sizeMbRu = new Intl.NumberFormat('ru-RU', { minimumFractionDigits: 1, maximumFractionDigits: 1 });
const buildDateRu = new Intl.DateTimeFormat('ru-RU', {
  day: 'numeric',
  month: 'long',
  year: 'numeric',
  hour: '2-digit',
  minute: '2-digit',
});

export function formatSizeMb(bytes) {
  return `${sizeMbRu.format(bytes / (1024 * 1024))} МБ`;
}

export function formatSizeBytes(bytes) {
  return `${numberRu.format(bytes)} байт`;
}

const HTML_ESCAPES = {
  '&': '&amp;',
  '<': '&lt;',
  '>': '&gt;',
  '"': '&quot;',
  "'": '&#39;',
};

export function escapeHtml(value) {
  return String(value).replace(/[&<>"']/g, (character) => HTML_ESCAPES[character]);
}

/**
 * Fill the static page template. Every dynamic value is HTML-escaped.
 * @param {string} template
 * @param {{apk: object | null, lanHost: string, port: number}} context
 */
export function renderPage(template, { apk, lanHost, port }) {
  const apkUrl = apk ? `/${encodeURIComponent(apk.name)}` : '';
  const buildDate = apk ? new Date(apk.mtimeMs) : null;
  const hasApk = Boolean(apk);
  const tokens = {
    PAGE_TITLE: hasApk ? `YtUnblock для Android — скачать APK ${apk.versionName}` : 'YtUnblock для Android — APK ещё не собран',
    BODY_CLASS: hasApk ? 'has-apk' : 'no-apk',
    STATUS_BADGE: hasApk ? `v${apk.versionName}` : 'APK ещё не собран',
    VERSION_NAME: hasApk ? apk.versionName : '—',
    VERSION_CODE: hasApk ? (apk.versionCode == null ? '—' : String(apk.versionCode)) : '—',
    NOTES: hasApk ? apk.notes : '',
    SIZE_MB: hasApk ? formatSizeMb(apk.size) : '',
    SIZE_BYTES: hasApk ? formatSizeBytes(apk.size) : '',
    BUILD_DATE: buildDate ? buildDateRu.format(buildDate) : '',
    BUILD_ISO: buildDate ? buildDate.toISOString() : '',
    SHA256: hasApk ? apk.sha256 : '',
    APK_NAME: hasApk ? apk.name : '',
    APK_URL: apkUrl,
    LAN_URL: `http://${lanHost}:${port}/`,
  };

  return template.replace(/\{\{([A-Z0-9_]+)\}\}/g, (match, key) => (
    Object.hasOwn(tokens, key) ? escapeHtml(tokens[key]) : match
  ));
}

// ---- HTTP helpers ----------------------------------------------------------

function send(req, res, status, headers, body = null) {
  const payload = body === null ? null : (Buffer.isBuffer(body) ? body : Buffer.from(String(body), 'utf8'));
  const finalHeaders = { ...BASE_HEADERS, ...headers };
  if (payload !== null) {
    if (finalHeaders['Content-Length'] === undefined) finalHeaders['Content-Length'] = String(payload.length);
  } else if (finalHeaders['Content-Length'] === undefined) {
    finalHeaders['Content-Length'] = '0';
  }
  res.writeHead(status, finalHeaders);
  if (req.method === 'HEAD' || payload === null || payload.length === 0) {
    res.end();
  } else {
    res.end(payload);
  }
}

function sendText(req, res, status, text, extraHeaders = {}) {
  send(req, res, status, {
    'Content-Type': 'text/plain; charset=utf-8',
    'Cache-Control': 'no-store',
    ...extraHeaders,
  }, text);
}

function sendJson(req, res, status, value, extraHeaders = {}) {
  send(req, res, status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Cache-Control': 'no-store',
    ...extraHeaders,
  }, `${JSON.stringify(value)}\n`);
}

// ---- Application -----------------------------------------------------------

/**
 * Create the HTTP request handler. Options are mainly for tests; production
 * uses the repository paths and env (LAN_IP, PORT).
 */
export function createApp(options = {}) {
  const defaultPort = (() => {
    try {
      return readPortFromEnv(process.env);
    } catch {
      return DEFAULT_PORT;
    }
  })();
  const config = {
    distDir: options.distDir ? path.resolve(options.distDir) : DIST_DIR,
    publicDir: options.publicDir ? path.resolve(options.publicDir) : PUBLIC_DIR,
    versionCodesPath: options.versionCodesPath ? path.resolve(options.versionCodesPath) : VERSION_CODES_PATH,
    notesPath: options.notesPath ? path.resolve(options.notesPath) : NOTES_PATH,
    lanHost: options.lanHost || envLanHost(),
    port: options.port ?? defaultPort,
  };

  // filePath -> { mtimeMs, size, promise, sha256 }; recomputed only when the
  // file changes. Concurrent requests share one in-flight hash promise.
  const hashCache = new Map();
  const warnedMessages = new Set();

  function warnOnce(key, message) {
    if (warnedMessages.has(key)) return;
    warnedMessages.add(key);
    console.warn(message);
  }

  async function hashStableFile(candidate) {
    let lastError = null;
    for (let attempt = 0; attempt < 3; attempt += 1) {
      let before;
      try {
        before = await fsp.stat(candidate.filePath);
      } catch (error) {
        lastError = error;
        break;
      }
      if (!before.isFile()) {
        lastError = new Error('not a regular file');
        break;
      }
      const sha256 = await hashFileSha256(candidate.filePath);
      let after;
      try {
        after = await fsp.stat(candidate.filePath);
      } catch (error) {
        lastError = error;
        continue;
      }
      if (after.isFile() && after.size === before.size && after.mtimeMs === before.mtimeMs) {
        return { sha256, mtimeMs: after.mtimeMs, size: after.size };
      }
      lastError = new Error('file changed while hashing');
    }
    throw lastError || new Error('file did not stay stable while hashing');
  }

  async function getSha256(candidate) {
    const cached = hashCache.get(candidate.filePath);
    if (cached && cached.mtimeMs === candidate.mtimeMs && cached.size === candidate.size) {
      return cached.promise;
    }

    const entry = {
      mtimeMs: candidate.mtimeMs,
      size: candidate.size,
      sha256: null,
      promise: null,
    };
    entry.promise = hashStableFile(candidate).then(
      (result) => {
        entry.mtimeMs = result.mtimeMs;
        entry.size = result.size;
        entry.sha256 = result.sha256;
        return result.sha256;
      },
      (error) => {
        if (hashCache.get(candidate.filePath) === entry) {
          hashCache.delete(candidate.filePath);
        }
        throw error;
      },
    );
    hashCache.set(candidate.filePath, entry);
    return entry.promise;
  }

  async function findLatestCandidate() {
    const candidates = await scanApkCandidates(config.distDir);
    return selectLatestApk(candidates);
  }

  async function getLatestApk() {
    const candidate = await findLatestCandidate();
    if (!candidate) return null;

    const { mapping, error: versionCodesError } = await readVersionCodes(config.versionCodesPath);
    if (versionCodesError) {
      warnOnce(
        `version-codes-error:${versionCodesError}`,
        `[YtUnblock] version-codes.json не прочитан (${versionCodesError}); `
        + '/update.json не будет предлагать обновление, пока файл не исправлен.',
      );
    }
    const versionCode = resolveVersionCode(candidate.versionName, mapping);
    if (versionCode == null) {
      warnOnce(
        `version-unknown:${candidate.versionName}`,
        `[YtUnblock] Версия ${candidate.versionName} отсутствует в version-codes.json — `
        + '/update.json вернёт 503, чтобы не предлагать ложное обновление.',
      );
    }

    const { notes, error: notesError } = await readReleaseNotes(config.notesPath, candidate.versionName);
    if (notesError) {
      warnOnce(
        `notes-error:${notesError}`,
        `[YtUnblock] notes.json не прочитан (${notesError}); используется текст по умолчанию.`,
      );
    }

    const sha256 = await getSha256(candidate);
    return {
      ...candidate,
      versionCode,
      notes,
      sha256,
    };
  }

  async function handlePage(req, res) {
    const apk = await getLatestApk();
    const template = await fsp.readFile(path.join(config.publicDir, 'index.html'), 'utf8');
    const port = typeof config.port === 'function' ? config.port() : config.port;
    const html = renderPage(template, { apk, lanHost: config.lanHost, port });
    send(req, res, 200, {
      'Content-Type': 'text/html; charset=utf-8',
      'Cache-Control': 'no-store',
      'Content-Security-Policy': PAGE_CSP,
    }, html);
  }

  async function handleUpdateJson(req, res) {
    const apk = await getLatestApk();
    if (!apk) {
      sendJson(req, res, 404, { error: 'apk_not_built', message: 'APK ещё не собран' });
      return;
    }
    if (apk.versionCode == null) {
      // Never invent a versionCode: a computed fallback (e.g. 10201) is larger
      // than real mapped codes and would loop the in-app updater forever.
      sendJson(req, res, 503, {
        error: 'version_code_unavailable',
        message: 'Версия APK отсутствует в version-codes.json; обновление временно не предлагается.',
      });
      return;
    }
    sendJson(req, res, 200, {
      versionName: apk.versionName,
      versionCode: apk.versionCode,
      apkUrl: `/${encodeURIComponent(apk.name)}`,
      sha256: apk.sha256,
      size: apk.size,
      notes: apk.notes,
    });
  }

  async function handleDownload(req, res) {
    const candidate = await findLatestCandidate();
    if (!candidate) {
      sendText(req, res, 404, 'APK ещё не собран. Сборка ещё не готова — обновите страницу чуть позже.\n');
      return;
    }
    send(req, res, 302, {
      Location: `/${encodeURIComponent(candidate.name)}`,
      'Cache-Control': 'no-store',
    });
  }

  async function serveApk(req, res, candidate) {
    const headers = {
      ...BASE_HEADERS,
      'Content-Type': APK_CONTENT_TYPE,
      'Content-Disposition': `attachment; filename="${candidate.name}"`,
      'Accept-Ranges': 'bytes',
      'Cache-Control': 'no-cache',
      'Last-Modified': new Date(candidate.mtimeMs).toUTCString(),
    };

    const range = parseRangeHeader(req.headers.range, candidate.size);
    if (range === RANGE_UNSATISFIABLE) {
      send(req, res, 416, {
        ...BASE_HEADERS,
        'Content-Type': 'text/plain; charset=utf-8',
        'Content-Range': `bytes */${candidate.size}`,
        'Accept-Ranges': 'bytes',
        'Cache-Control': 'no-store',
      }, 'Запрошенный диапазон недоступен.\n');
      return;
    }

    let start = 0;
    let end = candidate.size - 1;
    if (range) {
      start = range.start;
      end = range.end;
      headers['Content-Range'] = `bytes ${start}-${end}/${candidate.size}`;
    }
    headers['Content-Length'] = String(range ? end - start + 1 : candidate.size);

    res.writeHead(range ? 206 : 200, headers);
    if (req.method === 'HEAD' || candidate.size === 0) {
      res.end();
      return;
    }

    const stream = fs.createReadStream(candidate.filePath, { start, end });
    pipeline(stream, res, (error) => {
      if (error && error.code !== 'ERR_STREAM_PREMATURE_CLOSE') {
        console.error(`[YtUnblock] Ошибка отдачи ${candidate.name}: ${error.message}`);
        res.destroy();
      }
    });
  }

  async function handleApkFile(req, res, pathname) {
    if (!pathname.startsWith('/')) {
      sendText(req, res, 404, '404 — страница не найдена.\n');
      return;
    }
    let requestedName;
    try {
      requestedName = decodeURIComponent(pathname.slice(1));
    } catch {
      sendText(req, res, 400, 'Некорректный путь запроса.\n');
      return;
    }
    // Only exact names discovered by scanning distDir are ever opened; user input
    // is never joined into a filesystem path.
    if (
      !requestedName
      || requestedName.includes('/')
      || requestedName.includes('\\')
      || requestedName.includes('\0')
      || requestedName !== path.basename(requestedName)
      || !parseApkName(requestedName)
    ) {
      sendText(req, res, 404, '404 — страница не найдена.\n');
      return;
    }
    const candidates = await scanApkCandidates(config.distDir);
    const candidate = candidates.find((item) => item.name === requestedName);
    if (!candidate) {
      sendText(req, res, 404, '404 — APK не найден.\n');
      return;
    }
    await serveApk(req, res, candidate);
  }

  return async function handleRequest(req, res) {
    try {
      const method = req.method || 'GET';
      if (method !== 'GET' && method !== 'HEAD') {
        sendText(req, res, 405, 'Метод не поддерживается. Используйте GET или HEAD.\n', { Allow: 'GET, HEAD' });
        return;
      }
      if (typeof req.url !== 'string' || !req.url.startsWith('/')) {
        sendText(req, res, 400, 'Некорректный URL.\n');
        return;
      }

      let pathname;
      try {
        pathname = new URL(req.url, 'http://localhost').pathname;
      } catch {
        sendText(req, res, 400, 'Некорректный URL.\n');
        return;
      }

      if (pathname === '/') {
        await handlePage(req, res);
      } else if (pathname === '/update.json') {
        await handleUpdateJson(req, res);
      } else if (pathname === '/download') {
        await handleDownload(req, res);
      } else if (pathname === '/health') {
        sendJson(req, res, 200, { ok: true });
      } else {
        await handleApkFile(req, res, pathname);
      }
    } catch (error) {
      console.error(`[YtUnblock] Ошибка обработки ${req.method} ${req.url}: ${error && error.stack ? error.stack : error}`);
      if (!res.headersSent) {
        sendText(req, res, 500, 'Внутренняя ошибка сервера.\n');
      } else {
        res.destroy();
      }
    }
  };
}

// ---- Startup ---------------------------------------------------------------

export function parsePort(value) {
  const text = String(value ?? '').trim();
  if (!/^\d+$/.test(text)) {
    throw new Error(`Некорректный PORT="${text}": ожидается целое число от 0 до 65535.`);
  }
  const port = Number(text);
  if (!Number.isInteger(port) || port < 0 || port > 65535) {
    throw new Error(`Некорректный PORT="${text}": ожидается целое число от 0 до 65535.`);
  }
  return port;
}

export function readPortFromEnv(env = process.env) {
  const raw = env.PORT;
  return raw === undefined || String(raw).trim() === '' ? DEFAULT_PORT : parsePort(raw);
}

function isTailscaleCgnat(address) {
  // 100.64.0.0/10: CGNAT range used by Tailscale and some VPN overlays.
  const parts = address.split('.');
  if (parts.length !== 4) return false;
  const first = Number(parts[0]);
  const second = Number(parts[1]);
  return first === 100 && second >= 64 && second <= 127;
}

/**
 * Best-effort detection of this computer's IPv4 address in the local network.
 * Virtual/tunnel adapters (Hyper-V, WSL, VMware, VirtualBox, Tailscale 100.64/10,
 * Docker, etc.) are deprioritized; when options.routeAddress is known (the
 * source address of the default route, see detectRouteAddress) that interface
 * wins. Among physical adapters prefers 192.168.x.x, then 10.x.x.x, then
 * 172.16-31.x.x, then any other; falls back to DEFAULT_LAN_HOST.
 */
export function detectLanHost(interfaces = os.networkInterfaces(), options = {}) {
  const routeAddress = typeof options.routeAddress === 'string' ? options.routeAddress.trim() : '';
  const entries = [];
  for (const [name, list] of Object.entries(interfaces || {})) {
    const virtual = VIRTUAL_INTERFACE_RE.test(String(name || ''));
    for (const item of list || []) {
      if (!item || item.internal) continue;
      const family = typeof item.family === 'string' ? item.family : (item.family === 4 ? 'IPv4' : '');
      const address = typeof item.address === 'string' ? item.address : '';
      if (family !== 'IPv4' || !address) continue;
      if (address.startsWith('169.254.')) continue; // link-local APIPA
      if (isTailscaleCgnat(address)) continue; // Tailscale / CGNAT
      if (address.startsWith('198.18.') || address.startsWith('198.19.')) continue; // benchmarking
      entries.push({ address, virtual });
    }
  }

  const physical = entries.filter((entry) => !entry.virtual);
  const pool = physical.length > 0 ? physical : entries;

  if (routeAddress) {
    const routed = pool.find((entry) => entry.address === routeAddress);
    if (routed) return routed.address;
  }

  const pick = (predicate) => pool.find((entry) => predicate(entry.address));
  return (pick((address) => address.startsWith('192.168.'))
    || pick((address) => address.startsWith('10.'))
    || pick((address) => {
      const second = Number(address.split('.')[1]);
      return address.startsWith('172.') && second >= 16 && second <= 31;
    })
    || { address: pool[0] ? pool[0].address : DEFAULT_LAN_HOST }).address;
}

/**
 * Find the local IPv4 address that would be used for the default route by
 * "connecting" a UDP socket to a public address (no packet is sent). Returns
 * null when there is no default route. Used only to prefer the right adapter
 * in detectLanHost; failure falls back to the name-based heuristics.
 */
export function detectRouteAddress() {
  return new Promise((resolve) => {
    let socket = null;
    let settled = false;
    let timer = null;
    const finish = (value) => {
      if (settled) return;
      settled = true;
      if (timer) clearTimeout(timer);
      try { socket?.close(); } catch { /* ignore */ }
      resolve(value);
    };
    try {
      socket = dgram.createSocket('udp4');
      socket.once('error', () => finish(null));
      timer = setTimeout(() => finish(null), 1000);
      timer.unref?.();
      socket.connect(53, '8.8.8.8', () => {
        try {
          const info = socket.address();
          const address = info && typeof info.address === 'string' && info.address !== '0.0.0.0'
            ? info.address
            : null;
          finish(address);
        } catch {
          finish(null);
        }
      });
    } catch {
      finish(null);
    }
  });
}

function envLanHost(env = process.env) {
  const value = typeof env.LAN_IP === 'string' ? env.LAN_IP.trim() : '';
  return value || detectLanHost();
}

async function envLanHostResolved(env = process.env) {
  const value = typeof env.LAN_IP === 'string' ? env.LAN_IP.trim() : '';
  if (value) return value;
  const routeAddress = await detectRouteAddress();
  return detectLanHost(os.networkInterfaces(), routeAddress ? { routeAddress } : {});
}

/**
 * Start listening and resolve with the http.Server once it is ready.
 * The listening error (for example EADDRINUSE) is left for the caller to present.
 */
export async function startServer(options = {}) {
  const port = options.port ?? readPortFromEnv(process.env);
  const host = options.host ?? process.env.HOST ?? DEFAULT_HOST;
  const lanHost = options.lanHost ?? await envLanHostResolved();
  let server;
  const handler = createApp({
    ...options,
    lanHost,
    port: () => server.address()?.port ?? port,
  });
  server = http.createServer(handler);

  await new Promise((resolve, reject) => {
    const onError = (error) => {
      server.off('listening', onListening);
      reject(error);
    };
    const onListening = () => {
      server.off('error', onError);
      resolve();
    };
    server.once('error', onError);
    server.once('listening', onListening);
    server.listen(port, host);
  });
  return server;
}

async function printStartupInfo({ port, lanHost, host = DEFAULT_HOST }) {
  const localUrl = `http://127.0.0.1:${port}/`;
  const lanUrl = `http://${lanHost}:${port}/`;
  console.log('');
  console.log('YtUnblock — локальный сервер раздачи APK');
  console.log(`  На этом ПК:  ${localUrl}`);
  console.log(`  По Wi-Fi:    ${lanUrl}`);
  if (!process.env.LAN_IP || !process.env.LAN_IP.trim()) {
    console.log('               (адрес в локальной сети определён автоматически;');
    console.log('                свой можно задать переменной окружения LAN_IP)');
  }
  if (!host || host === '0.0.0.0' || host === '::' || host === '[::]') {
    console.log('');
    console.log('  Внимание: сервер слушает все интерфейсы (0.0.0.0), включая общедоступные сети.');
    console.log('  В брандмауэре Windows разрешите порт только для частной сети или задайте');
    console.log('  HOST=127.0.0.1, чтобы страница была доступна только с этого ПК.');
  }
  console.log(`  update.json: ${localUrl}update.json`);
  console.log('');

  let candidates = [];
  try {
    candidates = sortCandidatesForListing(await scanApkCandidates(DIST_DIR));
  } catch (error) {
    console.warn(`Не удалось прочитать android\\dist: ${error.message}`);
  }

  if (candidates.length === 0) {
    console.log('APK не найдены. Положите YtUnblock-android-<версия>-web.apk в android\\dist — страница обновится сама.');
  } else {
    const { mapping, error: versionCodesError } = await readVersionCodes(VERSION_CODES_PATH);
    if (versionCodesError) {
      console.warn(`[YtUnblock] version-codes.json не прочитан (${versionCodesError}); /update.json не будет предлагать обновление.`);
    }
    const latest = selectLatestApk(candidates);
    const activeName = latest ? latest.name : null;
    const webCount = candidates.filter((candidate) => candidate.isWeb).length;
    const kind = webCount > 0
      ? `web: ${webCount}`
      : 'web-сборок нет — используется обычный APK';
    console.log(`Найдено APK: ${candidates.length} (${kind})`);
    for (const candidate of candidates) {
      const code = resolveVersionCode(candidate.versionName, mapping);
      const mark = candidate.name === activeName ? '  ← актуален' : '';
      const codeText = code == null ? 'versionCode не задан' : `versionCode ${code}`;
      console.log(
        `  ${candidate.name} — v${candidate.versionName} (${codeText}), `
        + `${formatSizeMb(candidate.size)}, ${buildDateRu.format(new Date(candidate.mtimeMs))}${mark}`,
      );
    }
  }
  console.log('');
  console.log('Остановить сервер: Ctrl+C');
}

async function main() {
  let port;
  try {
    port = readPortFromEnv(process.env);
  } catch (error) {
    console.error(`Ошибка запуска: ${error.message}`);
    process.exitCode = 1;
    return;
  }

  const lanHost = await envLanHostResolved();
  const host = process.env.HOST ?? DEFAULT_HOST;
  let server;
  try {
    server = await startServer({ port, lanHost, host });
  } catch (error) {
    if (error && error.code === 'EADDRINUSE') {
      const examplePort = port >= 65535 ? 8080 : port + 1;
      console.error(`Не удалось запустить сервер: порт ${port} уже занят другим процессом.`);
      console.error('Остановите его или выберите свободный порт, например:');
      console.error(`  $env:PORT=${examplePort}; node android\\server\\server.mjs`);
      console.error(`  powershell -ExecutionPolicy Bypass -File android\\serve.ps1 -Port ${examplePort}`);
    } else if (error && error.code === 'EACCES') {
      console.error(`Не удалось запустить сервер: нет прав на прослушивание порта ${port}.`);
      console.error('Попробуйте другой порт (например, 8081) или запустите терминал от администратора.');
    } else {
      console.error(`Не удалось запустить сервер: ${error && error.message ? error.message : error}`);
    }
    process.exitCode = 1;
    return;
  }

  const actualPort = server.address().port;
  await printStartupInfo({ port: actualPort, lanHost, host });

  let stopping = false;
  const shutdown = () => {
    if (stopping) return;
    stopping = true;
    console.log('\nОстанавливаю сервер…');
    server.close(() => process.exit(0));
    server.closeIdleConnections?.();
    const force = setTimeout(() => {
      server.closeAllConnections?.();
      process.exit(0);
    }, 1500);
    force.unref();
  };
  process.once('SIGINT', shutdown);
  process.once('SIGTERM', shutdown);
}

const invokedPath = process.argv[1] ? path.resolve(process.argv[1]) : '';
const modulePath = fileURLToPath(import.meta.url);
const isMainModule = invokedPath !== '' && invokedPath.toLowerCase() === modulePath.toLowerCase();
if (isMainModule) {
  main();
}
