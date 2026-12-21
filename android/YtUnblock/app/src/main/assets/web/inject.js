/* YtUnblock in-page UI for the Android WebView shell.
 *
 * Loaded at document start with WebViewAssetLoader / evaluateJavascript.
 * Native contract:
 *   YtuNative.pageAction(action, payloadJson) -> JSON string (sync)
 *   YtuNative.hello() -> JSON string
 *   YtuNative.log(level, message)
 *   YtuNative.onUrlChanged(url)
 *   window.YtuNativeEvent(json) -> {"type":"player", ...}
 *
 * No network, no eval, no innerHTML, no analytics. There is no floating
 * capsule: the controls are embedded into YouTube's own chrome:
 *   - gear (YtUnblock sheet) right after the YouTube logo in the top bar;
 *   - «Отложенные» / «Загрузки» items in the bottom pivot bar (Shorts and
 *     create «+» are hidden);
 *   - «Фон» in the player control bar on video pages: embedded into the native
 *     controls on the desktop-style player and docked right next to the
 *     fullscreen button inside `#player-container-id` on m.youtube.com's
 *     mobile player (visible at all times, also in fullscreen);
 *   - compact «Отложить» / «Скачать» overlay buttons on the top corner of every
 *     video thumbnail in feeds, search, channel, watch-next and Shorts shelf.
 * The sheet (status tiles, sections, video context actions, update check,
 * close) lives in #ytu-root and is opened by the gear.
 */
(function () {
  'use strict';

  if (window.__ytuInjected) {
    return;
  }
  if (window.top !== window) {
    return;
  }

  var hostname = String(window.location.hostname || '').toLowerCase();
  if (!/(^|\.)youtube\.com$/.test(hostname) && !/(^|\.)youtu\.be$/.test(hostname)) {
    return;
  }

  var bridge = window.YtuNative;
  if (!bridge || typeof bridge.pageAction !== 'function') {
    return;
  }

  window.__ytuInjected = true;

  var Z = 2147483000;
  var ROOT_ID = 'ytu-root';
  var FONT = 'Roboto, "Segoe UI", Arial, sans-serif';
  var C_TEXT = '#f1f1f1';
  var C_MUTED = '#aaaaaa';
  var C_DIVIDER = '#303030';
  var C_SURFACE = '#212121';
  var C_GROUND = '#0f0f0f';
  var C_ACCENT = '#ff0000';
  var C_ACCENT_SOFT = '#ff6b6b';
  var C_FOCUS = '#3ea6ff';
  var C_SUCCESS = '#5fa97c';
  var C_WARNING = '#c9a227';
  var C_ERROR = '#c96a6a';
  var GEAR_PATH = 'M19.14 12.94c.04-.3.06-.61.06-.94 0-.32-.02-.64-.07-.94l2.03-1.58a.49.49 0 0 0 .12-.61l-1.92-3.32a.49.49 0 0 0-.59-.22l-2.39.96c-.5-.38-1.03-.7-1.62-.94l-.36-2.54a.484.484 0 0 0-.48-.41h-3.84c-.24 0-.43.17-.47.41l-.36 2.54c-.59.24-1.13.57-1.62.94l-2.39-.96c-.22-.08-.47 0-.59.22L2.74 8.87c-.12.21-.08.47.12.61l2.03 1.58c-.05.3-.09.63-.09.94s.02.64.07.94l-2.03 1.58a.49.49 0 0 0-.12.61l1.92 3.32c.12.22.37.29.59.22l2.39-.96c.5.38 1.03.7 1.62.94l.36 2.54c.05.24.24.41.48.41h3.84c.24 0 .44-.17.47-.41l.36-2.54c.59-.24 1.13-.56 1.62-.94l2.39.96c.22.08.47 0 .59-.22l1.92-3.32c.12-.22.07-.47-.12-.61l-2.01-1.58zM12 15.6c-1.98 0-3.6-1.62-3.6-3.6s1.62-3.6 3.6-3.6 3.6 1.62 3.6 3.6-1.62 3.6-3.6 3.6z';
  var PLAY_PATH = 'M8 5v14l11-7z';
  var HEADSET_PATH = 'M12 3c-4.97 0-9 4.03-9 9v7c0 1.1.9 2 2 2h1c.55 0 1-.45 1-1v-6c0-.55-.45-1-1-1H4v-1c0-3.87 3.13-7 7-7s7 3.13 7 7v1h-2c-.55 0-1 .45-1 1v6c0 .55.45 1 1 1h1c1.1 0 2-.9 2-2v-7c0-4.97-4.03-9-9-9z';
  var BOOKMARK_PATH = 'M17 3H7c-1.1 0-2 .9-2 2v16l7-3 7 3V5c0-1.1-.9-2-2-2z';
  var BOOKMARK_ADD_PATH = 'M17 3H7c-1.1 0-2 .9-2 2v16l7-3 7 3V5c0-1.1-.9-2-2-2zm0 15-5-2.18L7 18V5h10v13zm-4-11h-2v2H9v2h2v2h2v-2h2V9h-2z';
  var DOWNLOAD_PATH = 'M19 9h-4V3H9v6H5l7 7 7-7zM5 18v2h14v-2H5z';
  var CHECK_PATH = 'M9 16.17 4.83 12l-1.42 1.41L9 19 21 7l-1.41-1.41z';

  // Layout/engine limits (WebView is already inside the safe area).
  var WIDE_WIDTH = 600;
  var SCAN_DELAY = 800;
  var WARM_LIMIT = 64;
  var BG_TIMEOUT = 20000;
  var BG_TIMEOUT_RESOLVING = 30000;
  var DOWNLOAD_POLL_MS = 1500;
  var DOWNLOAD_POLL_MAX_MS = 15000;
  var DOWNLOAD_STALE_MS = 300000;
  var CARD_NEAR_VIEWPORT_PX = 120;

  var state = {
    started: false,
    ui: null,
    ctx: null,
    url: '',
    panelOpen: false,
    fullscreen: false,
    compact: false,
    wide: false,
    player: null,
    status: null,
    deferredCurrent: null,
    downloadedCurrent: null,
    flagsVideoId: '',
    dlVideoId: '',
    dlActive: false,
    dlProgress: null,
    dlError: '',
    dlStartedAt: 0,
    dlCheckedAt: 0,
    observer: null,
    interval: 0,
    domTimer: 0,
    toastTimer: 0,
    bgPending: false,
    bgVideoId: '',
    bgTimer: 0,
    hiddenBgSent: false,
    focusStyle: null,
    warmed: {},
    warmedOrder: [],
    lastFocus: null,
    thumbList: [],
    thumbById: {},
    thumbSeq: 0,
    layoutEpoch: 0,
    cardFlags: {},
    cardQueried: {},
    cardDownloadActive: {},
    cardIO: undefined,
    cardsDirty: true,
    scanToken: 0,
    lastCardScan: 0
  };

  // ---------------------------------------------------------------------
  // Small helpers (ES5, no library).
  // ---------------------------------------------------------------------

  function safe(fn) {
    try {
      fn();
    } catch (error) {
      logError('handler', error);
    }
  }

  function logError(where, error) {
    try {
      if (typeof bridge.log === 'function') {
        var message = error && error.message ? error.message : String(error || '');
        bridge.log('warn', 'inject:' + where + ':' + message.slice(0, 160));
      }
    } catch (ignored) {
      // Never let logging break the page.
    }
  }

  function clip(value, max) {
    var text = String(value == null ? '' : value).replace(/\s+/g, ' ').trim();
    if (text.length > max) {
      text = text.slice(0, max - 3) + '...';
    }
    return text;
  }

  function parseJson(raw) {
    if (raw === null || raw === undefined) {
      return null;
    }
    if (typeof raw !== 'string') {
      return raw;
    }
    var text = raw.trim();
    if (!text) {
      return null;
    }
    var value;
    try {
      value = JSON.parse(text);
    } catch (error) {
      return { raw: text };
    }
    if (typeof value === 'string') {
      var inner = value.trim();
      if (inner.charAt(0) === '{' || inner.charAt(0) === '[') {
        try {
          return JSON.parse(inner);
        } catch (ignored) {
          return value;
        }
      }
    }
    return value;
  }

  function errorText(result) {
    if (result === null || result === undefined) {
      return '';
    }
    if (typeof result === 'string') {
      return clip(result, 120);
    }
    if (typeof result !== 'object') {
      return '';
    }
    var value = result.error || result.message || result.reason || result.detail;
    if (value && typeof value === 'object') {
      value = value.message || value.text;
    }
    if (!value && result.raw && result.raw !== 'true' && result.raw !== 'ok') {
      value = result.raw;
    }
    return value ? clip(value, 120) : '';
  }

  function setStyles(node, styles) {
    for (var key in styles) {
      if (Object.prototype.hasOwnProperty.call(styles, key)) {
        node.style.setProperty(key, styles[key], 'important');
      }
    }
  }

  function make(tag, styles) {
    var node = document.createElement(tag);
    if (styles) {
      setStyles(node, styles);
    }
    return node;
  }

  function setText(node, text) {
    if (node && node.textContent !== text) {
      node.textContent = text;
    }
  }

  function textOf(selectors, scope) {
    var root = scope || document;
    for (var i = 0; i < selectors.length; i++) {
      var node = null;
      try {
        node = root.querySelector(selectors[i]);
      } catch (ignored) {
        node = null;
      }
      if (!node) {
        continue;
      }
      var text = clip(node.textContent || node.getAttribute('aria-label') || '', 300);
      if (text) {
        return text;
      }
    }
    return '';
  }

  function cleanTitle(value) {
    var text = String(value == null ? '' : value);
    text = text.replace(/^\(\d+\)\s*/, '');
    text = text.replace(/\s*[-\u2013\u2014]\s*YouTube(\s+Music)?\s*$/i, '');
    text = text.replace(/\s+/g, ' ').trim();
    if (/^YouTube$/i.test(text)) {
      return '';
    }
    return clip(text, 300);
  }

  function stopOnly(event) {
    event.stopPropagation();
  }

  function bindTap(node, handler) {
    node.addEventListener('click', function (event) {
      event.preventDefault();
      event.stopPropagation();
      if (event.stopImmediatePropagation) {
        event.stopImmediatePropagation();
      }
      safe(handler);
    }, false);
    node.addEventListener('pointerdown', stopOnly, false);
    node.addEventListener('mousedown', stopOnly, false);
    node.addEventListener('touchstart', stopOnly, { passive: true });
  }

  function svgIcon(path, size, viewBox) {
    var ns = 'http://www.w3.org/2000/svg';
    var svg = document.createElementNS(ns, 'svg');
    svg.setAttribute('width', String(size));
    svg.setAttribute('height', String(size));
    svg.setAttribute('viewBox', viewBox || '0 0 24 24');
    svg.setAttribute('aria-hidden', 'true');
    svg.setAttribute('focusable', 'false');
    svg.style.setProperty('display', 'block', 'important');
    svg.style.setProperty('pointer-events', 'none', 'important');
    svg.style.setProperty('flex', '0 0 auto', 'important');
    var node = document.createElementNS(ns, 'path');
    node.setAttribute('d', path);
    node.setAttribute('fill', 'currentColor');
    svg.appendChild(node);
    return svg;
  }

  function gearIcon(size) {
    return svgIcon(GEAR_PATH, size, '0 0 24 24');
  }

  function playIcon(size) {
    return svgIcon(PLAY_PATH, size, '0 0 24 24');
  }

  function setIconPath(svg, path) {
    if (!svg) {
      return;
    }
    var node = svg.firstChild || (svg.children && svg.children[0]);
    if (node && node.setAttribute) {
      node.setAttribute('d', path);
    }
  }

  function setIconSize(svg, size) {
    if (!svg) {
      return;
    }
    svg.setAttribute('width', String(size));
    svg.setAttribute('height', String(size));
  }

  // Minimal DOM helpers that work in Chromium and in the fake-DOM smoke.
  function qsa(selector, scope) {
    var root = scope || document;
    var list;
    try {
      list = root.querySelectorAll(selector);
    } catch (ignored) {
      return [];
    }
    var out = [];
    if (!list) {
      return out;
    }
    for (var i = 0; i < list.length; i++) {
      out.push(list[i]);
    }
    return out;
  }

  function qs(selector, scope) {
    var list = qsa(selector, scope);
    return list.length ? list[0] : null;
  }

  function closestIn(node, selector) {
    var current = node;
    while (current && current.nodeType === 1) {
      if (current.closest) {
        try {
          var found = current.closest(selector);
          if (found) {
            return found;
          }
        } catch (ignored) {
          return null;
        }
        return null;
      }
      current = current.parentNode;
    }
    return null;
  }

  function elementIndex(node) {
    var parent = node ? node.parentNode : null;
    if (!parent || !parent.children) {
      return -1;
    }
    for (var i = 0; i < parent.children.length; i++) {
      if (parent.children[i] === node) {
        return i;
      }
    }
    return -1;
  }

  function nextElementNode(node) {
    var parent = node ? node.parentNode : null;
    if (!parent || !parent.children) {
      return null;
    }
    var index = elementIndex(node);
    if (index < 0 || index + 1 >= parent.children.length) {
      return null;
    }
    return parent.children[index + 1];
  }

  function isOursElement(node) {
    return !!(node && node.getAttribute &&
      (node.getAttribute('data-ytu-ui') === '1' || node.id === ROOT_ID));
  }

  // ---------------------------------------------------------------------
  // Navigation context.
  // ---------------------------------------------------------------------

  function queryParam(name) {
    var match = String(window.location.search || '').match(new RegExp('[?&]' + name + '=([^&]*)'));
    if (!match) {
      return '';
    }
    try {
      return decodeURIComponent(match[1]);
    } catch (ignored) {
      return match[1];
    }
  }

  function validId(value) {
    return /^[A-Za-z0-9_-]{11}$/.test(String(value || ''));
  }

  function getContext() {
    var path = String(window.location.pathname || '/');
    var id = '';
    var match;

    match = path.match(/^\/shorts\/([A-Za-z0-9_-]{11})/);
    if (match) {
      id = match[1];
    }
    if (!id) {
      match = path.match(/^\/live\/([A-Za-z0-9_-]{11})/);
      if (match) {
        id = match[1];
      }
    }
    if (!id && (path === '/watch' || path === '/watch/')) {
      id = queryParam('v');
    }
    if (!id && /^\/embed\//.test(path)) {
      id = path.split('/')[2] || '';
    }
    if (!id && /(^|\.)youtu\.be$/.test(hostname)) {
      id = path.replace(/^\//, '').split('/')[0];
    }
    if (!validId(id)) {
      id = '';
    }

    return {
      url: String(window.location.href || ''),
      videoId: id,
      isVideo: !!id
    };
  }

  function pageTitle() {
    var title = textOf([
      'ytd-watch-metadata h1 yt-formatted-string',
      'ytd-watch-metadata h1',
      'ytd-watch-metadata #title h1',
      'h1.ytd-watch-metadata',
      'ytm-slim-video-metadata-section-renderer h1',
      'ytm-slim-video-information-renderer h1',
      'h1'
    ]);
    if (title) {
      return cleanTitle(title);
    }
    return cleanTitle(document.title || '');
  }

  function pageChannel() {
    var direct = textOf([
      'ytd-watch-metadata #owner #channel-name a',
      'ytd-watch-metadata #owner ytd-channel-name a',
      '#owner #channel-name a',
      'ytd-video-owner-renderer #channel-name a',
      '#channel-name a',
      'ytm-slim-owner-renderer #channel-name a',
      'ytm-slim-owner-renderer a[href^="/@"]',
      'ytm-slim-owner-renderer a[href*="/channel/"]',
      'ytm-video-owner-renderer a[href^="/@"]'
    ]);
    if (direct && !/^YouTube$/i.test(direct)) {
      return direct;
    }

    // Fallback: find a channel link near the heading (mobile markup).
    var heading = null;
    try {
      heading = document.querySelector(
        'ytd-watch-metadata h1, ytm-slim-video-metadata-section-renderer h1, h1'
      );
    } catch (ignored) {
      heading = null;
    }
    var node = heading;
    for (var depth = 0; depth < 4 && node; depth++) {
      var link = null;
      try {
        link = node.querySelector('a[href^="/@"], a[href*="/channel/"]');
      } catch (ignored) {
        link = null;
      }
      if (link) {
        var name = clip(link.textContent || link.getAttribute('aria-label') || '', 120);
        if (name && !/^YouTube$/i.test(name)) {
          return name;
        }
      }
      node = node.parentNode;
    }
    return '';
  }

  function currentPayload() {
    var ctx = state.ctx || getContext();
    if (!ctx.videoId) {
      return null;
    }
    return {
      videoId: ctx.videoId,
      title: pageTitle(),
      channel: pageChannel()
    };
  }

  // ---------------------------------------------------------------------
  // Native bridge calls.
  // ---------------------------------------------------------------------

  function invoke(action, payload) {
    var raw;
    try {
      raw = bridge.pageAction(String(action), JSON.stringify(payload || {}));
    } catch (error) {
      logError(action, error);
      return { ok: false, error: 'ошибка моста' };
    }
    var result = parseJson(raw);
    if (result === false) {
      return { ok: false, error: '' };
    }
    if (result && typeof result === 'object') {
      if (result.ok === false || result.success === false) {
        return { ok: false, error: errorText(result) };
      }
      if (typeof result.error === 'string' && result.error) {
        return { ok: false, error: result.error };
      }
    }
    return { ok: true, res: result };
  }

  function showActionError(result) {
    var detail = result && result.error ? String(result.error) : '';
    showToast(detail ? 'Не удалось: ' + detail : 'Не удалось', true);
  }

  function runAction(action, payload, successText, onOk) {
    var result = invoke(action, payload);
    if (!result.ok) {
      showActionError(result);
      return false;
    }
    if (successText) {
      showToast(successText);
    }
    if (onOk) {
      safe(function () {
        onOk(result.res);
      });
    }
    return true;
  }

  function flagFrom(value, keys, depth) {
    if (typeof value === 'boolean') {
      return value;
    }
    if (typeof value === 'number') {
      return value !== 0;
    }
    if (typeof value === 'string') {
      var text = value.trim().toLowerCase();
      if (text === 'true' || text === '1' || text === 'yes') {
        return true;
      }
      if (text === 'false' || text === '0' || text === 'no') {
        return false;
      }
      return null;
    }
    if (value && typeof value === 'object' && (depth || 0) < 3) {
      for (var i = 0; i < keys.length; i++) {
        if (Object.prototype.hasOwnProperty.call(value, keys[i])) {
          var found = flagFrom(value[keys[i]], keys, (depth || 0) + 1);
          if (found !== null) {
            return found;
          }
        }
      }
    }
    return null;
  }

  function queryFlag(action, videoId) {
    var raw;
    try {
      raw = bridge.pageAction(action, JSON.stringify({ videoId: videoId }));
    } catch (error) {
      logError(action, error);
      return null;
    }
    var value = parseJson(raw);
    var keys = action === 'isDeferred'
      ? ['deferred', 'isDeferred', 'added', 'exists', 'value', 'result', 'data']
      : ['downloaded', 'isDownloaded', 'saved', 'exists', 'value', 'result', 'data'];
    return flagFrom(value, keys, 0);
  }

  function toBool(value, depth) {
    if (typeof value === 'boolean') {
      return value;
    }
    if (typeof value === 'number') {
      return value !== 0;
    }
    if (typeof value === 'string') {
      var text = value.trim().toLowerCase();
      if (text === 'true' || text === '1' || text === 'yes' || text === 'on' ||
          text === 'enabled' || text === 'connected' || text === 'ok') {
        return true;
      }
      if (text === 'false' || text === '0' || text === 'no' || text === 'off' ||
          text === 'disabled' || text === 'disconnected') {
        return false;
      }
      return null;
    }
    if (value && typeof value === 'object' && (depth || 0) < 2) {
      var keys = ['enabled', 'on', 'active', 'running', 'ok', 'ready', 'connected'];
      for (var i = 0; i < keys.length; i++) {
        if (Object.prototype.hasOwnProperty.call(value, keys[i])) {
          var found = toBool(value[keys[i]], (depth || 0) + 1);
          if (found !== null) {
            return found;
          }
        }
      }
    }
    return null;
  }

  function pick(sources, keys) {
    for (var i = 0; i < sources.length; i++) {
      var source = sources[i];
      if (!source || typeof source !== 'object') {
        continue;
      }
      for (var j = 0; j < keys.length; j++) {
        if (Object.prototype.hasOwnProperty.call(source, keys[j])) {
          var value = source[keys[j]];
          if (value !== undefined && value !== null && value !== '') {
            return value;
          }
        }
      }
    }
    return null;
  }

  function pickBool(sources, keys) {
    for (var i = 0; i < sources.length; i++) {
      var source = sources[i];
      if (!source || typeof source !== 'object') {
        continue;
      }
      for (var j = 0; j < keys.length; j++) {
        if (Object.prototype.hasOwnProperty.call(source, keys[j])) {
          var found = toBool(source[keys[j]], 0);
          if (found !== null) {
            return found;
          }
        }
      }
    }
    return null;
  }

  function objectSources(root, keys) {
    var list = [root];
    if (!root || typeof root !== 'object') {
      return list;
    }
    for (var i = 0; i < keys.length; i++) {
      var value = root[keys[i]];
      if (value && typeof value === 'object') {
        list.push(value);
      }
    }
    return list;
  }

  // Optional counters for the sheet badges: number, numeric string, array or
  // {items:[...]}. Unknown shapes give null (badge stays hidden).
  function countFrom(value) {
    if (typeof value === 'number' && isFinite(value) && value >= 0) {
      return Math.round(value);
    }
    if (typeof value === 'string' && /^\s*\d+\s*$/.test(value)) {
      return parseInt(value, 10);
    }
    if (value && typeof value === 'object') {
      if (typeof value.length === 'number' && value.length >= 0) {
        return Math.round(value.length);
      }
      if (value.items && typeof value.items.length === 'number') {
        return Math.round(value.items.length);
      }
    }
    return null;
  }

  function parseStatus(raw) {
    var root = parseJson(raw);
    if (!root || typeof root !== 'object') {
      return null;
    }
    if (root.ok === false) {
      return null;
    }

    var sources = objectSources(root, ['data', 'vpn', 'vpnState', 'proxy', 'state', 'status']);
    var enabled = pickBool(sources, [
      'vpnEnabled', 'bypassEnabled', 'proxyEnabled', 'vpnOn', 'proxyOn', 'bypassOn',
      'vpnConnected', 'tunnel', 'tunnelRunning', 'proxyRunning',
      'enabled', 'running', 'active', 'connected', 'on'
    ]);
    if (enabled === null && typeof root.vpn === 'boolean') {
      enabled = root.vpn;
    }
    if (enabled === null && typeof root.bypass === 'boolean') {
      enabled = root.bypass;
    }
    if (enabled === null && typeof root.status === 'string') {
      enabled = toBool(root.status, 0);
    }

    var portValue = pick(sources, [
      'port', 'httpPort', 'proxyPort', 'socksPort', 'listenPort', 'socks',
      'proxy_port', 'socks_port'
    ]);
    var port = '';
    if (portValue !== null && portValue !== undefined) {
      var portText = String(portValue);
      var portMatch = portText.match(/:(\d{2,5})\b/);
      var digits = portMatch ? portMatch[1] : portText.replace(/[^0-9]/g, '');
      if (digits && digits !== '0') {
        port = digits.slice(0, 5);
      }
    }

    var accountValue = pick(sources, ['account', 'user', 'profile']);
    var accountLabel = '';
    var accountBool = null;
    if (accountValue && typeof accountValue === 'object') {
      accountLabel = clip(pick([accountValue], ['email', 'name', 'displayName', 'login', 'title']) || '', 80);
      accountBool = pickBool([accountValue], ['loggedIn', 'signedIn', 'authenticated', 'present', 'ok']);
    } else if (typeof accountValue === 'string') {
      if (/^(none|guest|anonymous|not logged in)$/i.test(accountValue.trim())) {
        accountBool = false;
      } else {
        accountBool = true;
        accountLabel = clip(accountValue, 80);
      }
    } else if (accountValue === true) {
      accountBool = true;
    }

    var cookies = pick(sources, ['cookies', 'cookiesPresent', 'hasCookies']);
    if (cookies && typeof cookies === 'object') {
      accountBool = pickBool([cookies], ['valid', 'ok', 'present', 'loggedIn'], accountBool);
      if (!accountLabel) {
        accountLabel = clip(pick([cookies], ['email', 'name']) || '', 80);
      }
    } else if (cookies === true) {
      accountBool = true;
    } else if (cookies === false) {
      accountBool = false;
    }

    var logged = pickBool(sources, [
      'loggedIn', 'signedIn', 'authenticated', 'accountLoggedIn', 'hasAccount', 'logged', 'authorized'
    ]);
    if (logged === null) {
      logged = accountBool;
    }
    if (logged === null && accountLabel) {
      logged = true;
    }

    var deferredCount = countFrom(pick(sources, [
      'deferredCount', 'deferredTotal', 'deferredSize', 'deferredItems'
    ]));
    if (deferredCount === null) {
      deferredCount = countFrom(pick(sources, ['deferred']));
    }
    var downloadsTotal = countFrom(pick(sources, [
      'downloadsTotal', 'downloadCount', 'downloadsCount', 'downloadItems'
    ]));
    if (downloadsTotal === null) {
      downloadsTotal = countFrom(pick(sources, ['downloads']));
    }
    var downloadsActive = countFrom(pick(sources, [
      'downloadsActive', 'activeDownloads', 'downloadsRunning', 'downloads_active',
      'activeDownloadCount'
    ]));

    return {
      enabled: enabled,
      port: port,
      logged: logged,
      account: accountLabel,
      deferredCount: deferredCount,
      downloadsTotal: downloadsTotal,
      downloadsActive: downloadsActive
    };
  }

  // ---------------------------------------------------------------------
  // UI construction.
  // ---------------------------------------------------------------------

  function rootStyle() {
    return {
      'position': 'fixed',
      'top': '0',
      'right': '0',
      'bottom': '0',
      'left': '0',
      'z-index': String(Z),
      'pointer-events': 'none',
      'font-family': FONT,
      'font-size': '14px',
      'line-height': '1.2',
      'color': C_TEXT,
      'text-transform': 'none',
      'letter-spacing': 'normal',
      'direction': 'ltr',
      'box-sizing': 'border-box',
      'max-width': '100vw',
      '-webkit-text-size-adjust': '100%',
      'text-size-adjust': '100%',
      '-webkit-tap-highlight-color': 'transparent'
    };
  }

  function buildToast() {
    var toast = make('div', {
      'position': 'fixed',
      'left': '50%',
      'bottom': '124px',
      'transform': 'translateX(-50%)',
      'display': 'none',
      'width': 'max-content',
      'max-width': 'calc(100vw - 24px)',
      'padding': '8px 12px',
      'background': C_SURFACE,
      'color': C_TEXT,
      'border': '1px solid ' + C_DIVIDER,
      'border-radius': '10px',
      'box-shadow': '0 6px 20px rgba(0,0,0,0.55)',
      'font-family': FONT,
      'font-size': '12px',
      'line-height': '1.35',
      'text-align': 'center',
      'overflow': 'hidden',
      'max-height': '52px',
      'word-break': 'break-word',
      '-webkit-line-clamp': '2',
      '-webkit-box-orient': 'vertical',
      'z-index': String(Z + 4),
      'pointer-events': 'none',
      'box-sizing': 'border-box'
    });
    toast.id = 'ytu-toast';
    toast.setAttribute('role', 'status');
    toast.setAttribute('aria-live', 'polite');
    state.ui.toast = toast;
    return toast;
  }

  // ---------------------------------------------------------------------
  // Sheet (gear) building blocks.
  // ---------------------------------------------------------------------

  function statusTile(labelText, withDot) {
    var tile = make('div', {
      'background': '#272727',
      'border-radius': '12px',
      'padding': '10px 12px',
      'min-height': '58px',
      'min-width': '18px',
      'overflow': 'hidden',
      'box-sizing': 'border-box'
    });
    var label = make('div', {
      'font-size': '10.5px',
      'font-weight': '400',
      'line-height': '1.2',
      'color': C_MUTED,
      'margin-bottom': '4px',
      'white-space': 'nowrap',
      'overflow': 'hidden',
      'text-overflow': 'ellipsis'
    });
    label.textContent = labelText;
    var value = make('div', {
      'display': 'flex',
      'align-items': 'center',
      'gap': '6px',
      'font-size': '13px',
      'font-weight': '600',
      'line-height': '1.25',
      'color': C_TEXT,
      'white-space': 'nowrap',
      'overflow': 'hidden',
      'text-overflow': 'ellipsis',
      'min-width': '0'
    });
    var dot = null;
    if (withDot) {
      dot = make('span', {
        'width': '6px',
        'height': '6px',
        'border-radius': '50%',
        'background': '#4CC97D',
        'flex': '0 0 6px',
        'display': 'block',
        'box-sizing': 'border-box'
      });
      value.appendChild(dot);
    }
    var text = make('span', {
      'min-width': '0',
      'overflow': 'hidden',
      'text-overflow': 'ellipsis',
      'white-space': 'nowrap'
    });
    value.appendChild(text);
    tile.appendChild(label);
    tile.appendChild(value);
    return { row: tile, dot: dot, value: text, label: label };
  }

  // Library shortcuts («Отложенные», «Загрузки») open native screens inside
  // the app; the sheet is closed only after the bridge accepts the action.
  function openNativeScreen(action) {
    runAction(action, {}, '', closePanel);
  }

  function checkUpdates() {
    var result = invoke('checkUpdate', {});
    if (!result.ok) {
      logWarn('inject:checkUpdate: ' + clip(result.error || 'bridge error', 120));
    }
    closePanel();
  }

  function buildPanel() {
    var overlay = make('div', {
      'position': 'fixed',
      'top': '0',
      'right': '0',
      'bottom': '0',
      'left': '0',
      'z-index': String(Z + 3),
      'display': 'none',
      'align-items': 'flex-end',
      'justify-content': 'center',
      'padding': '0',
      'background': 'rgba(0,0,0,0.62)',
      'pointer-events': 'auto',
      'touch-action': 'none',
      'box-sizing': 'border-box',
      'overflow': 'hidden'
    });
    overlay.id = 'ytu-panel';
    overlay.setAttribute('role', 'dialog');
    overlay.setAttribute('aria-modal', 'true');
    overlay.setAttribute('aria-label', 'YtUnblock');
    overlay.setAttribute('aria-hidden', 'true');

    var sheet = make('div', {
      'width': '100%',
      'max-width': '520px',
      'max-height': 'min(88vh, 760px)',
      'overflow-y': 'auto',
      'overscroll-behavior': 'contain',
      'padding': '9px 16px 18px',
      'background': '#1F1F1F',
      'color': C_TEXT,
      'border': '0',
      'border-radius': '22px 22px 0 0',
      'box-shadow': '0 -16px 40px rgba(0,0,0,0.5)',
      'font-family': FONT,
      'box-sizing': 'border-box',
      'touch-action': 'pan-y'
    });
    sheet.id = 'ytu-sheet';
    sheet.setAttribute('role', 'document');

    var handle = make('div', {
      'width': '38px',
      'height': '4px',
      'border-radius': '2px',
      'background': '#5A5A5A',
      'margin': '0 auto 12px',
      'flex': '0 0 auto'
    });
    handle.setAttribute('aria-hidden', 'true');

    // Header: brand mark + YtUnblock + «Обход активен» pill + ×.
    var header = make('div', {
      'display': 'flex',
      'align-items': 'center',
      'gap': '8px',
      'margin-bottom': '12px'
    });
    var brand = make('div', {
      'width': '28px',
      'height': '28px',
      'flex': '0 0 28px',
      'border-radius': '9px',
      'background': '#FF0033',
      'display': 'flex',
      'align-items': 'center',
      'justify-content': 'center',
      'color': '#ffffff',
      'box-sizing': 'border-box'
    });
    brand.setAttribute('aria-hidden', 'true');
    brand.appendChild(playIcon(14));
    var title = make('div', {
      'flex': '0 0 auto',
      'font-size': '16px',
      'font-weight': '700',
      'letter-spacing': '-0.1px',
      'line-height': '1.2',
      'color': C_TEXT,
      'white-space': 'nowrap'
    });
    title.textContent = 'YtUnblock';

    var pill = make('span', {
      'display': 'inline-flex',
      'align-items': 'center',
      'gap': '5px',
      'height': '24px',
      'min-width': '0',
      'margin-left': '6px',
      'padding': '0 8px',
      'border-radius': '12px',
      'background': 'rgba(76,201,125,0.14)',
      'color': '#7EE2A8',
      'font-size': '10.5px',
      'font-weight': '600',
      'line-height': '1',
      'white-space': 'nowrap',
      'overflow': 'hidden',
      'box-sizing': 'border-box'
    });
    pill.id = 'ytu-status-pill';
    var pillDot = make('span', {
      'width': '6px',
      'height': '6px',
      'border-radius': '50%',
      'background': '#4CC97D',
      'flex': '0 0 6px',
      'display': 'block',
      'box-sizing': 'border-box'
    });
    var pillText = make('span', {
      'min-width': '0',
      'overflow': 'hidden',
      'text-overflow': 'ellipsis',
      'white-space': 'nowrap'
    });
    pillText.textContent = 'Обход: нет данных';
    pill.appendChild(pillDot);
    pill.appendChild(pillText);

    var close = make('button', {
      'margin-left': 'auto',
      'width': '36px',
      'height': '36px',
      'min-width': '36px',
      'min-height': '36px',
      'flex': '0 0 auto',
      'padding': '0',
      'display': 'flex',
      'align-items': 'center',
      'justify-content': 'center',
      'background': 'transparent',
      'color': C_MUTED,
      'border': '0',
      'border-radius': '50%',
      'font-family': FONT,
      'font-size': '22px',
      'font-weight': '400',
      'line-height': '1',
      'cursor': 'pointer',
      'touch-action': 'manipulation',
      '-webkit-appearance': 'none',
      'appearance': 'none',
      'box-sizing': 'border-box'
    });
    close.type = 'button';
    close.id = 'ytu-panel-x';
    close.title = 'Закрыть';
    close.setAttribute('aria-label', 'Закрыть');
    close.textContent = '×';
    bindTap(close, closePanel);

    header.appendChild(brand);
    header.appendChild(title);
    header.appendChild(pill);
    header.appendChild(close);

    // 2×2 status grid: Обход / Порт / Аккаунт / Фон.
    var grid = make('div', {
      'display': 'grid',
      'grid-template-columns': '1fr 1fr',
      'gap': '8px'
    });
    var vpn = statusTile('Обход', true);
    var port = statusTile('Порт', false);
    var account = statusTile('Аккаунт', false);
    var player = statusTile('Фон', true);
    grid.appendChild(vpn.row);
    grid.appendChild(port.row);
    grid.appendChild(account.row);
    grid.appendChild(player.row);

    // Context actions for the current video page (hidden outside /watch, /shorts, /live).
    var ctxBlock = make('div', {
      'display': 'none',
      'gap': '8px',
      'margin-top': '12px'
    });
    ctxBlock.id = 'ytu-ctx';

    var ctxButtonStyle = {
      'flex': '1 1 0',
      'min-width': '0',
      'height': '40px',
      'min-height': '40px',
      'padding': '0 10px',
      'display': 'inline-flex',
      'align-items': 'center',
      'justify-content': 'center',
      'gap': '6px',
      'background': '#272727',
      'color': C_TEXT,
      'border': '1px solid rgba(255,255,255,0.06)',
      'border-radius': '11px',
      'font-family': FONT,
      'font-size': '12px',
      'font-weight': '600',
      'line-height': '1',
      'white-space': 'nowrap',
      'overflow': 'hidden',
      'cursor': 'pointer',
      'touch-action': 'manipulation',
      '-webkit-appearance': 'none',
      'appearance': 'none',
      'box-sizing': 'border-box',
      'position': 'relative'
    };
    var ctxIconStyle = {
      'display': 'inline-flex',
      'align-items': 'center',
      'justify-content': 'center',
      'flex': '0 0 auto',
      'color': 'inherit',
      'pointer-events': 'none'
    };

    var ctxDefer = make('button', ctxButtonStyle);
    ctxDefer.type = 'button';
    ctxDefer.id = 'ytu-ctx-defer';
    ctxDefer.setAttribute('data-a', 'defer');
    ctxDefer.title = 'Отложить на потом';
    ctxDefer.setAttribute('aria-label', 'Отложить на потом');
    var ctxDeferIconWrap = make('span', ctxIconStyle);
    var ctxDeferIcon = svgIcon(BOOKMARK_ADD_PATH, 18, '0 0 24 24');
    ctxDeferIconWrap.appendChild(ctxDeferIcon);
    var ctxDeferText = make('span', { 'pointer-events': 'none' });
    ctxDeferText.textContent = 'Отложить';
    ctxDefer.appendChild(ctxDeferIconWrap);
    ctxDefer.appendChild(ctxDeferText);
    bindTap(ctxDefer, function () {
      handleVideoAction('defer');
    });

    var ctxDownload = make('button', ctxButtonStyle);
    ctxDownload.type = 'button';
    ctxDownload.id = 'ytu-ctx-download';
    ctxDownload.setAttribute('data-a', 'download');
    ctxDownload.title = 'Скачать';
    ctxDownload.setAttribute('aria-label', 'Скачать');
    var ctxDownloadIconWrap = make('span', ctxIconStyle);
    var ctxDownloadIcon = svgIcon(DOWNLOAD_PATH, 18, '0 0 24 24');
    ctxDownloadIconWrap.appendChild(ctxDownloadIcon);
    var ctxDownloadText = make('span', { 'pointer-events': 'none' });
    ctxDownloadText.textContent = 'Скачать';
    ctxDownload.appendChild(ctxDownloadIconWrap);
    ctxDownload.appendChild(ctxDownloadText);
    bindTap(ctxDownload, function () {
      handleVideoAction('download');
    });

    ctxBlock.appendChild(ctxDefer);
    ctxBlock.appendChild(ctxDownload);

    // Big section buttons: «Отложенные» / «Загрузки».
    var actions = make('div', {
      'display': 'flex',
      'gap': '10px',
      'margin-top': '12px'
    });
    var actionStyle = {
      'flex': '1 1 0',
      'min-width': '0',
      'height': '52px',
      'min-height': '44px',
      'padding': '0 12px',
      'display': 'flex',
      'align-items': 'center',
      'gap': '9px',
      'background': '#272727',
      'color': C_TEXT,
      'border': '1px solid rgba(255,255,255,0.06)',
      'border-radius': '14px',
      'font-family': FONT,
      'font-size': '13px',
      'font-weight': '600',
      'line-height': '1',
      'white-space': 'nowrap',
      'overflow': 'hidden',
      'cursor': 'pointer',
      'touch-action': 'manipulation',
      '-webkit-appearance': 'none',
      'appearance': 'none',
      'box-sizing': 'border-box',
      'position': 'relative'
    };
    var actionIconStyle = {
      'display': 'inline-flex',
      'align-items': 'center',
      'justify-content': 'center',
      'flex': '0 0 auto',
      'color': 'inherit',
      'pointer-events': 'none'
    };
    var badgeStyle = {
      'display': 'none',
      'align-items': 'center',
      'justify-content': 'center',
      'margin-left': 'auto',
      'flex': '0 0 auto',
      'height': '22px',
      'min-width': '22px',
      'padding': '0 6px',
      'border-radius': '11px',
      'background': '#3A3A3A',
      'color': C_TEXT,
      'font-size': '11px',
      'font-weight': '700',
      'line-height': '1',
      'box-sizing': 'border-box',
      'pointer-events': 'none'
    };

    var deferred = make('button', actionStyle);
    deferred.type = 'button';
    deferred.id = 'ytu-open-deferred';
    deferred.setAttribute('data-a', 'openDeferred');
    deferred.title = 'Отложенные';
    deferred.setAttribute('aria-label', 'Отложенные');
    var deferredIconWrap = make('span', actionIconStyle);
    deferredIconWrap.appendChild(svgIcon(BOOKMARK_PATH, 19, '0 0 24 24'));
    var deferredText = make('span', { 'pointer-events': 'none' });
    deferredText.textContent = 'Отложенные';
    var badgeDeferred = make('span', badgeStyle);
    badgeDeferred.id = 'ytu-badge-deferred';
    deferred.appendChild(deferredIconWrap);
    deferred.appendChild(deferredText);
    deferred.appendChild(badgeDeferred);
    bindTap(deferred, function () {
      openNativeScreen('openDeferred');
    });

    var downloads = make('button', actionStyle);
    downloads.type = 'button';
    downloads.id = 'ytu-open-downloads';
    downloads.setAttribute('data-a', 'openDownloads');
    downloads.title = 'Загрузки';
    downloads.setAttribute('aria-label', 'Загрузки');
    var downloadsIconWrap = make('span', actionIconStyle);
    downloadsIconWrap.appendChild(svgIcon(DOWNLOAD_PATH, 19, '0 0 24 24'));
    var downloadsText = make('span', { 'pointer-events': 'none' });
    downloadsText.textContent = 'Загрузки';
    var badgeDownloads = make('span', badgeStyle);
    badgeDownloads.id = 'ytu-badge-downloads';
    downloads.appendChild(downloadsIconWrap);
    downloads.appendChild(downloadsText);
    downloads.appendChild(badgeDownloads);
    bindTap(downloads, function () {
      openNativeScreen('openDownloads');
    });

    actions.appendChild(deferred);
    actions.appendChild(downloads);

    // Quiet updater entry between the section buttons and «Закрыть».
    var checkButton = make('button', {
      'width': '100%',
      'height': '36px',
      'min-height': '36px',
      'margin-top': '6px',
      'padding': '0 8px',
      'display': 'flex',
      'align-items': 'center',
      'justify-content': 'center',
      'background': 'transparent',
      'color': C_MUTED,
      'border': '0',
      'border-radius': '8px',
      'font-family': FONT,
      'font-size': '12px',
      'font-weight': '500',
      'line-height': '1',
      'text-align': 'center',
      'cursor': 'pointer',
      'touch-action': 'manipulation',
      '-webkit-appearance': 'none',
      'appearance': 'none',
      'box-sizing': 'border-box'
    });
    checkButton.type = 'button';
    checkButton.id = 'ytu-check-update';
    checkButton.setAttribute('data-a', 'checkUpdate');
    checkButton.title = 'Проверить обновления';
    checkButton.setAttribute('aria-label', 'Проверить обновления');
    checkButton.textContent = 'Проверить обновления';
    bindTap(checkButton, checkUpdates);

    var footer = make('button', {
      'width': '100%',
      'height': '44px',
      'min-height': '44px',
      'margin-top': '2px',
      'padding': '0 8px',
      'display': 'flex',
      'align-items': 'center',
      'justify-content': 'center',
      'background': 'transparent',
      'color': C_MUTED,
      'border': '0',
      'border-radius': '12px',
      'font-family': FONT,
      'font-size': '13.5px',
      'font-weight': '600',
      'line-height': '1',
      'cursor': 'pointer',
      'touch-action': 'manipulation',
      '-webkit-appearance': 'none',
      'appearance': 'none',
      'box-sizing': 'border-box'
    });
    footer.type = 'button';
    footer.id = 'ytu-panel-close';
    footer.title = 'Закрыть';
    footer.setAttribute('aria-label', 'Закрыть');
    footer.textContent = 'Закрыть';
    bindTap(footer, closePanel);

    sheet.appendChild(handle);
    sheet.appendChild(header);
    sheet.appendChild(grid);
    sheet.appendChild(ctxBlock);
    sheet.appendChild(actions);
    sheet.appendChild(checkButton);
    sheet.appendChild(footer);
    overlay.appendChild(sheet);

    overlay.addEventListener('click', function (event) {
      event.stopPropagation();
      if (event.target === overlay) {
        closePanel();
      }
    }, false);
    overlay.addEventListener('pointerdown', stopOnly, false);
    overlay.addEventListener('touchstart', stopOnly, { passive: true });
    sheet.addEventListener('keydown', function (event) {
      event.stopPropagation();
    }, false);

    state.ui.panel = overlay;
    state.ui.sheet = sheet;
    state.ui.closeBtn = close;
    state.ui.closeFooter = footer;
    state.ui.panelActions = [deferred, downloads];
    state.ui.checkUpdate = checkButton;
    state.ui.ctxBlock = ctxBlock;
    state.ui.ctxDefer = ctxDefer;
    state.ui.ctxDeferIcon = ctxDeferIcon;
    state.ui.ctxDeferText = ctxDeferText;
    state.ui.ctxDownload = ctxDownload;
    state.ui.ctxDownloadIcon = ctxDownloadIcon;
    state.ui.ctxDownloadText = ctxDownloadText;
    state.ui.badgeDeferred = badgeDeferred;
    state.ui.badgeDownloads = badgeDownloads;
    state.ui.pill = pill;
    state.ui.pillDot = pillDot;
    state.ui.pillText = pillText;
    state.ui.vpn = vpn;
    state.ui.port = port;
    state.ui.account = account;
    state.ui.playerRow = player.row;
    state.ui.playerDot = player.dot;
    state.ui.playerValue = player.value;
    return overlay;
  }

  // One injected <style> (textContent, no innerHTML): focus ring for D-pad/TV,
  // pressed state for embedded nav items, 44px minimums on wide screens.
  function ensureFocusStyle() {
    if (state.focusStyle && state.focusStyle.parentNode) {
      return;
    }
    var existing = document.getElementById('ytu-focus-style');
    if (existing && existing.parentNode) {
      state.focusStyle = existing;
      return;
    }
    var host = document.head || document.documentElement;
    if (!host) {
      return;
    }
    var style = document.createElement('style');
    style.id = 'ytu-focus-style';
    style.textContent =
      '#ytu-root button:focus,[data-ytu-ui] button:focus,button[data-ytu-ui]:focus{' +
      'outline:2px solid #ff3d3d !important;outline-offset:2px !important;}' +
      '#ytu-nav-deferred:active,#ytu-nav-downloads:active,#ytu-nav-deferred:focus,' +
      '#ytu-nav-downloads:focus{color:#F1F1F1 !important;}' +
      '#ytu-nav-deferred:hover,#ytu-nav-downloads:hover{color:#F1F1F1 !important;}' +
      '#ytu-gear:active,#ytu-bg:active{opacity:0.82 !important;}' +
      '.ytu-thumb-btn{-webkit-tap-highlight-color:transparent !important;' +
      'transition:background 0.15s ease,border-color 0.15s ease,transform 0.1s ease !important;}' +
      '.ytu-thumb-btn:active{transform:scale(0.9) !important;}' +
      '@keyframes ytu-thumb-pulse{0%,100%{opacity:1;}50%{opacity:0.55;}}' +
      '.ytu-thumb-btn.is-dl-active{animation:ytu-thumb-pulse 1s ease-in-out infinite !important;}' +
      '@media (min-width:600px){' +
      '#ytu-root button,#ytu-bg,#ytu-gear,#ytu-nav-deferred,#ytu-nav-downloads{' +
      'min-width:44px !important;min-height:44px !important;}}';
    host.appendChild(style);
    state.focusStyle = style;
  }

  // ---------------------------------------------------------------------
  // Embedded controls: gear in the top bar, pivot items, player «Фон».
  // ---------------------------------------------------------------------

  // Note: `.html5-video-container` is deliberately NOT a player root: on
  // m.youtube.com it is a zero-height wrapper around <video>, so an absolute
  // button anchored to it ends up off-screen above the player.
  var PLAYER_ROOT_SELECTOR = 'ytm-player, ytd-player, .html5-video-player, #movie_player, ' +
    '#player, .player-container, #player-container-id, ytm-watch-player';

  var CONTROL_SELECTORS = [
    '.html5-video-player .ytp-right-controls',
    '.ytp-right-controls',
    '.html5-video-player .ytp-chrome-controls',
    '.ytp-chrome-controls',
    '.html5-video-player .ytp-chrome-bottom',
    '.ytp-chrome-bottom',
    'ytm-player .ytm-player-controls',
    'ytm-player .ytp-right-controls',
    'ytm-player .ytp-chrome-bottom',
    '.ytm-player-controls',
    '.ytm-player-controls-right',
    '.ytm-player-right-controls',
    'ytm-player-controls',
    '.ytm-player .player-controls',
    '.player-controls-right'
  ];

  function styleOf(node) {
    try {
      return window.getComputedStyle ? window.getComputedStyle(node) : null;
    } catch (ignored) {
      return null;
    }
  }

  function isAttachedEl(node) {
    var current = node;
    while (current) {
      if (current === document.documentElement || current.nodeType === 9) {
        return true;
      }
      current = current.parentNode;
    }
    return false;
  }

  function isShownEl(node) {
    var current = node;
    var depth = 0;
    while (current && current.nodeType === 1 && depth < 14) {
      if (current.hidden) {
        return false;
      }
      if (current.getAttribute && current.getAttribute('hidden') !== null) {
        return false;
      }
      var style = styleOf(current);
      if (style && (style.display === 'none' || style.visibility === 'hidden')) {
        return false;
      }
      if (current === document.body || current === document.documentElement) {
        break;
      }
      current = current.parentNode;
      depth++;
    }
    return true;
  }

  function insertAfterNode(parent, node, ref) {
    if (!parent || !ref || ref.parentNode !== parent) {
      return;
    }
    var kids = parent.children || [];
    var index = -1;
    for (var i = 0; i < kids.length; i++) {
      if (kids[i] === ref) {
        index = i;
        break;
      }
    }
    if (index < 0) {
      return;
    }
    var before = index + 1 < kids.length ? kids[index + 1] : null;
    if (node.parentNode !== parent || nextElementNode(ref) !== node) {
      parent.insertBefore(node, before);
    }
  }

  function gearButtonStyle() {
    return {
      'display': 'inline-flex',
      'align-items': 'center',
      'justify-content': 'center',
      'width': '40px',
      'height': '40px',
      'min-width': '40px',
      'min-height': '40px',
      'padding': '0',
      'margin': '0 2px 0 0',
      'flex': '0 0 auto',
      'align-self': 'center',
      'position': 'static',
      'background': 'transparent',
      'color': '#f1f1f1',
      'border': '0',
      'border-radius': '50%',
      'font-family': FONT,
      'font-size': '0',
      'line-height': '1',
      'cursor': 'pointer',
      'box-sizing': 'border-box',
      'vertical-align': 'middle',
      'touch-action': 'manipulation',
      'pointer-events': 'auto',
      '-webkit-appearance': 'none',
      'appearance': 'none',
      '-webkit-tap-highlight-color': 'transparent'
    };
  }

  function buildGearButton() {
    var gear = make('button', gearButtonStyle());
    gear.type = 'button';
    gear.id = 'ytu-gear';
    gear.className = 'ytu-embed-gear';
    gear.setAttribute('data-ytu-ui', '1');
    gear.setAttribute('data-ytu-embed', '1');
    gear.setAttribute('data-ytu', '1');
    gear.setAttribute('aria-haspopup', 'dialog');
    gear.title = 'Настройки YtUnblock';
    gear.setAttribute('aria-label', 'Настройки YtUnblock');
    var icon = gearIcon(22);
    gear.appendChild(icon);
    bindTap(gear, openPanel);
    state.ui.gearIcon = icon;
    return gear;
  }

  function bgButtonStyle() {
    return {
      'display': 'inline-flex',
      'align-items': 'center',
      'justify-content': 'center',
      'gap': '4px',
      'height': '38px',
      'min-height': '38px',
      'min-width': '44px',
      'padding': '0 10px',
      'margin': '0 2px',
      'flex': '0 0 auto',
      'align-self': 'center',
      'position': 'relative',
      'background': 'transparent',
      'color': '#ffffff',
      'border': '0',
      'border-radius': '8px',
      'font-family': FONT,
      'font-size': '12px',
      'font-weight': '600',
      'line-height': '1',
      'white-space': 'nowrap',
      'cursor': 'pointer',
      'box-sizing': 'border-box',
      'vertical-align': 'middle',
      'touch-action': 'manipulation',
      'pointer-events': 'auto',
      'text-transform': 'none',
      'letter-spacing': 'normal',
      '-webkit-appearance': 'none',
      'appearance': 'none',
      '-webkit-tap-highlight-color': 'transparent'
    };
  }

  function buildBgButton() {
    var button = make('button', bgButtonStyle());
    button.type = 'button';
    button.id = 'ytu-bg';
    button.className = 'ytu-bg-btn';
    button.setAttribute('data-ytu-ui', '1');
    button.setAttribute('data-ytu-embed', '1');
    button.setAttribute('data-ytu', '1');
    button.setAttribute('data-a', 'background');
    button.title = 'Играть в фоне';
    button.setAttribute('aria-label', 'Играть в фоне');
    var icon = svgIcon(HEADSET_PATH, 18, '0 0 24 24');
    button.appendChild(icon);
    var text = make('span', {
      'font-size': 'inherit',
      'font-weight': 'inherit',
      'line-height': '1',
      'white-space': 'nowrap',
      'pointer-events': 'none'
    });
    text.textContent = 'Фон';
    button.appendChild(text);
    bindTap(button, function () {
      handleVideoAction('background');
    });
    state.ui.bgIcon = icon;
    state.ui.bgText = text;
    return button;
  }

  function navButtonStyle() {
    return {
      'display': 'flex',
      'flex-direction': 'column',
      'align-items': 'center',
      'justify-content': 'center',
      'gap': '2px',
      'flex': '1 1 0',
      'min-width': '44px',
      'max-width': '96px',
      'height': '56px',
      'min-height': '56px',
      'padding': '4px 2px 2px',
      'margin': '0',
      'position': 'static',
      'background': 'transparent',
      'color': '#AAAAAA',
      'border': '0',
      'border-radius': '0',
      'font-family': FONT,
      'font-size': '10px',
      'font-weight': '500',
      'line-height': '1',
      'white-space': 'nowrap',
      'cursor': 'pointer',
      'box-sizing': 'border-box',
      'touch-action': 'manipulation',
      'pointer-events': 'auto',
      'text-transform': 'none',
      'letter-spacing': 'normal',
      '-webkit-appearance': 'none',
      'appearance': 'none',
      '-webkit-tap-highlight-color': 'transparent',
      '-webkit-user-select': 'none',
      'user-select': 'none'
    };
  }

  function buildNavButton(kind) {
    var isDeferred = kind === 'deferred';
    var button = make('button', navButtonStyle());
    button.type = 'button';
    button.id = isDeferred ? 'ytu-nav-deferred' : 'ytu-nav-downloads';
    button.className = 'ytu-nav-item';
    button.setAttribute('data-ytu-ui', '1');
    button.setAttribute('data-ytu-embed', '1');
    button.setAttribute('data-ytu', '1');
    button.setAttribute('data-a', isDeferred ? 'openDeferred' : 'openDownloads');
    button.title = isDeferred ? 'Отложенные' : 'Загрузки';
    button.setAttribute('aria-label', button.title);
    var iconWrap = make('span', {
      'display': 'flex',
      'align-items': 'center',
      'justify-content': 'center',
      'width': '24px',
      'height': '24px',
      'flex': '0 0 24px',
      'pointer-events': 'none'
    });
    iconWrap.appendChild(svgIcon(
      isDeferred ? BOOKMARK_PATH : DOWNLOAD_PATH,
      22,
      '0 0 24 24'
    ));
    var label = make('span', {
      'font-size': '10px',
      'font-weight': '500',
      'line-height': '1',
      'white-space': 'nowrap',
      'pointer-events': 'none'
    });
    label.textContent = isDeferred ? 'Отложенные' : 'Загрузки';
    button.appendChild(iconWrap);
    button.appendChild(label);
    bindTap(button, function () {
      openNativeScreen(isDeferred ? 'openDeferred' : 'openDownloads');
    });
    return button;
  }

  // -- Top bar: gear right after the YouTube logo / title -------------------

  function youTubeTitleSibling(link) {
    var next = nextElementNode(link);
    if (!next || isOursElement(next)) {
      return null;
    }
    var text = clip(next.textContent || '', 40).toLowerCase();
    if (!/^youtube$/.test(text)) {
      return null;
    }
    if (qs('a[href]', next)) {
      return null;
    }
    return next;
  }

  function logoAnchorIn(scope) {
    var selectors = [
      'a#logo', '#logo', 'ytm-logo', '.mobile-topbar-logo', '.yt-logo',
      '.mobile-topbar-title', '.yt-mobile-topbar-title',
      '[class*="topbar-logo"]', '[class*="topbar-title"]', '[class*="masthead-logo"]'
    ];
    var i;
    var j;
    for (i = 0; i < selectors.length; i++) {
      var nodes = qsa(selectors[i], scope);
      for (j = 0; j < nodes.length && j < 4; j++) {
        var node = nodes[j];
        if (!node || isOursElement(node)) {
          continue;
        }
        if (node.tagName === 'A') {
          return youTubeTitleSibling(node) || node;
        }
        var link = closestIn(node, 'a');
        if (link && link !== scope && link.parentNode && scope.contains(link)) {
          return youTubeTitleSibling(link) || link;
        }
        return node;
      }
    }
    // Generic fallback: a home link that contains a logo or the word YouTube.
    var links = qsa('a[href]', scope);
    for (i = 0; i < links.length && i < 12; i++) {
      var a = links[i];
      if (!a || isOursElement(a)) {
        continue;
      }
      var href = String(a.getAttribute('href') || '');
      if (href !== '/' && href !== '') {
        continue;
      }
      var hasLogo = !!qs('svg, img, yt-icon, ytm-logo, [class*="logo"]', a);
      var text = clip(a.textContent || '', 40).toLowerCase();
      var aria = String(a.getAttribute('aria-label') || '').toLowerCase();
      if (hasLogo || /youtube/.test(text) || /youtube/.test(aria)) {
        return youTubeTitleSibling(a) || a;
      }
    }
    return null;
  }

  function findLogoAnchor() {
    var scopes = [
      'ytm-mobile-topbar-renderer', 'ytm-header-renderer', 'header', 'ytd-masthead',
      '#masthead', '[role="banner"]'
    ];
    var i;
    for (i = 0; i < scopes.length; i++) {
      var list = qsa(scopes[i]);
      for (var j = 0; j < list.length && j < 4; j++) {
        var scope = list[j];
        if (!scope || isOursElement(scope) || !isShownEl(scope)) {
          continue;
        }
        var anchor = logoAnchorIn(scope);
        if (anchor) {
          return { anchor: anchor, scope: scope };
        }
      }
    }
    return null;
  }

  function ensureGearButton() {
    var gear = state.ui && state.ui.gear;
    if (!gear) {
      return;
    }
    var info = findLogoAnchor();
    if (!info || !info.anchor || !info.anchor.parentNode) {
      if (gear.parentNode) {
        gear.parentNode.removeChild(gear);
      }
      return;
    }
    insertAfterNode(info.anchor.parentNode, gear, info.anchor);
  }

  // -- Bottom navigation: hide Shorts / create «+», insert our two items ---

  function findNavBar() {
    var selectors = [
      'ytm-pivot-bar-renderer', 'ytm-bottom-bar-renderer', 'ytm-bottom-navigation-renderer',
      '#pivot-bar', '.pivot-bar'
    ];
    for (var i = 0; i < selectors.length; i++) {
      var nodes = qsa(selectors[i]);
      for (var j = 0; j < nodes.length && j < 4; j++) {
        if (nodes[j] && isShownEl(nodes[j])) {
          return nodes[j];
        }
      }
    }
    return null;
  }

  // First child that does not belong to our embedded UI (our nav buttons sit
  // in the same container and must never be taken for a wrapper or a tab).
  function firstForeignChild(node) {
    var kids = (node && node.children) || [];
    for (var i = 0; i < kids.length; i++) {
      if (kids[i] && !isOursElement(kids[i])) {
        return kids[i];
      }
    }
    return null;
  }

  function navContainerGuess(bar) {
    var inner = qs('.pivot-bar', bar);
    if (inner && inner !== bar && !isOursElement(inner)) {
      return inner;
    }
    var first = firstForeignChild(bar);
    if (first && first.children && first.children.length >= 2) {
      return first;
    }
    return bar;
  }

  function navItems(bar) {
    var nodes = qsa('ytm-pivot-bar-item-renderer', bar);
    if (!nodes.length) {
      nodes = qsa('[class*="pivot-bar-item"]', bar);
    }
    var out = [];
    for (var i = 0; i < nodes.length; i++) {
      var node = nodes[i];
      if (!node || isOursElement(node)) {
        continue;
      }
      var nested = false;
      for (var k = 0; k < out.length; k++) {
        if (out[k].contains && out[k].contains(node)) {
          nested = true;
          break;
        }
      }
      if (!nested) {
        out.push(node);
      }
    }
    return out;
  }

  function navItemInfo(item) {
    var text = clip(item.textContent || '', 80);
    var parts = [text];
    var iconParts = [];
    var attrNames = ['aria-label', 'title', 'icon'];
    var nodes = [item].concat(qsa('[aria-label], [title], [icon]', item));
    var i;
    var a;
    for (i = 0; i < nodes.length && i < 14; i++) {
      var node = nodes[i];
      if (!node || !node.getAttribute) {
        continue;
      }
      for (a = 0; a < attrNames.length; a++) {
        var value = node.getAttribute(attrNames[a]);
        if (!value) {
          continue;
        }
        parts.push(String(value));
        if (attrNames[a] === 'icon' || node.tagName === 'YT-ICON') {
          iconParts.push(String(value));
        }
      }
    }
    var links = qsa('a[href]', item);
    for (i = 0; i < links.length && i < 4; i++) {
      parts.push(String(links[i].getAttribute('href') || ''));
    }
    if (item.tagName === 'A') {
      parts.push(String(item.getAttribute('href') || ''));
    }
    return {
      text: text.toLowerCase().replace(/\s+/g, ' ').trim(),
      hay: parts.join(' ').toLowerCase(),
      icon: iconParts.join(' ').toLowerCase()
    };
  }

  function navKind(info) {
    var text = info.text;
    var hay = info.hay;
    // A single element that carries several tab labels is a wrapper, not a
    // tab: never hide it (protects against renamed/unknown nav markup).
    if (/(^|[^a-z\u0430-\u044f])(\u0433\u043b\u0430\u0432\u043d\u0430\u044f|home|\u043f\u043e\u0434\u043f\u0438\u0441\u043a\u0438|subscriptions)([^a-z\u0430-\u044f]|$)/i.test(hay)) {
      return '';
    }
    if (/(^|[^a-z\u0430-\u044f])shorts([^a-z\u0430-\u044f]|$)/i.test(hay) ||
        hay.indexOf('\u0448\u043e\u0440\u0442\u0441') !== -1) {
      return 'shorts';
    }
    if (text === '+' || text === '\uff0b' || text === 'plus') {
      return 'create';
    }
    if (/(^|[^a-z\u0430-\u044f])(\u0441\u043e\u0437\u0434\u0430\u0442\u044c|\u0441\u043e\u0437\u0434\u0430\u043d\u0438\u0435|create|upload|\u0437\u0430\u0433\u0440\u0443\u0437\u0438\u0442\u044c)([^a-z\u0430-\u044f]|$)/i.test(hay)) {
      return 'create';
    }
    if (/(^|[\s:_-])(add|plus|create|upload)([\s:_-]|$)/.test(info.icon)) {
      return 'create';
    }
    if (/create_video|video_create|plus_create|\/create\b/.test(hay)) {
      return 'create';
    }
    return '';
  }

  function isHomeInfo(info) {
    return /(^|[^a-z\u0430-\u044f])(\u0433\u043b\u0430\u0432\u043d\u0430\u044f|home)([^a-z\u0430-\u044f]|$)/i.test(info.hay);
  }

  function isSubsInfo(info) {
    return /(^|[^a-z\u0430-\u044f])(\u043f\u043e\u0434\u043f\u0438\u0441\u043a\u0438|subscriptions|subs)([^a-z\u0430-\u044f]|$)/i.test(info.hay);
  }

  function isYouInfo(info) {
    if (/(^|[^a-z\u0430-\u044f])(\u0432\u044b|you|\u043f\u0440\u043e\u0444\u0438\u043b\u044c|profile|\u0430\u043a\u043a\u0430\u0443\u043d\u0442|account)([^a-z\u0430-\u044f]|$)/i.test(info.text)) {
      return true;
    }
    return /(^|[^a-z\u0430-\u044f])(you|\u043f\u0440\u043e\u0444\u0438\u043b\u044c|profile)([^a-z\u0430-\u044f]|$)/i.test(info.hay);
  }

  function hideNavItem(item) {
    if (item.getAttribute('data-ytu-hidden') === '1') {
      return;
    }
    item.__ytuPrevDisplay = item.style.getPropertyValue('display') || '';
    item.setAttribute('data-ytu-hidden', '1');
    item.style.setProperty('display', 'none', 'important');
  }

  function unhideNavItem(item) {
    if (!item || item.getAttribute('data-ytu-hidden') !== '1') {
      return;
    }
    item.removeAttribute('data-ytu-hidden');
    var prev = item.__ytuPrevDisplay || '';
    item.__ytuPrevDisplay = '';
    if (prev) {
      item.style.setProperty('display', prev, 'important');
    } else {
      item.style.removeProperty('display');
    }
  }

  function restoreHiddenNav() {
    var hidden = qsa('[data-ytu-hidden="1"]');
    for (var i = 0; i < hidden.length; i++) {
      unhideNavItem(hidden[i]);
    }
    if (state.ui && state.ui.hiddenNav) {
      for (var j = 0; j < state.ui.hiddenNav.length; j++) {
        unhideNavItem(state.ui.hiddenNav[j]);
      }
      state.ui.hiddenNav = [];
    }
  }

  function placeNavPair(container, ref, first, second) {
    if (!container || !first || !second || container === first || container === second ||
        isOursElement(container)) {
      return;
    }
    if (ref && ref.parentNode === container) {
      if (first.parentNode === container && nextElementNode(first) === second &&
          nextElementNode(second) === ref) {
        return;
      }
      container.insertBefore(first, ref);
      container.insertBefore(second, ref);
      return;
    }
    if (first.parentNode === container && nextElementNode(first) === second &&
        !nextElementNode(second)) {
      return;
    }
    container.appendChild(first);
    container.appendChild(second);
  }

  function ensureNavButtons() {
    var first = state.ui && state.ui.navDeferred;
    var second = state.ui && state.ui.navDownloads;
    if (!first || !second) {
      return;
    }
    var bar = findNavBar();
    if (!bar) {
      if (first.parentNode) {
        first.parentNode.removeChild(first);
      }
      if (second.parentNode) {
        second.parentNode.removeChild(second);
      }
      restoreHiddenNav();
      state.ui.navBar = null;
      state.ui.hiddenNav = [];
      return;
    }
    var items = navItems(bar);
    var container = null;
    if (items.length) {
      container = items[0].parentNode || bar;
    } else {
      container = navContainerGuess(bar);
      // Unwrap single-child containers (custom element -> inner flex div) so
      // that a wrapper with several tabs is never treated as one item.
      var guard = 0;
      while (guard < 4 && container && container.children && container.children.length === 1) {
        var only = container.children[0];
        if (!only || isOursElement(only) || !only.children || only.children.length === 0) {
          break;
        }
        if (/item/i.test(String(only.tagName || '')) ||
            /(^|[\s_-])item([\s_-]|$)/i.test(String(only.className || ''))) {
          break;
        }
        container = only;
        guard++;
      }
      if (!container || isOursElement(container)) {
        container = bar;
      }
      var kids = container.children || [];
      for (var c = 0; c < kids.length; c++) {
        var kid = kids[c];
        if (!kid || isOursElement(kid) || kid.tagName === 'STYLE' || kid.tagName === 'SCRIPT') {
          continue;
        }
        items.push(kid);
      }
      if (!items.length) {
        container = bar;
      }
    }

    var hidden = [];
    var home = null;
    var subs = null;
    var you = null;
    for (var i = 0; i < items.length; i++) {
      var item = items[i];
      if (!item || isOursElement(item)) {
        continue;
      }
      var info = navItemInfo(item);
      var kind = navKind(info);
      if (kind === 'shorts' || kind === 'create') {
        hideNavItem(item);
        hidden.push(item);
        continue;
      }
      unhideNavItem(item);
      if (!home && isHomeInfo(info)) {
        home = item;
      } else if (!subs && isSubsInfo(info)) {
        subs = item;
      } else if (!you && isYouInfo(info)) {
        you = item;
      }
    }
    state.ui.hiddenNav = hidden;
    state.ui.navBar = bar;

    // Order: Главная, Отложенные, Загрузки, Подписки, Вы.
    if (subs && subs.parentNode === container) {
      placeNavPair(container, subs, first, second);
    } else if (you && you.parentNode === container) {
      placeNavPair(container, you, first, second);
    } else if (home && home.parentNode === container) {
      if (nextElementNode(home) === first && nextElementNode(first) === second) {
        // already right after «Главная»
      } else {
        container.insertBefore(first, nextAfter(home));
        container.insertBefore(second, nextAfter(first));
      }
    } else {
      placeNavPair(container, null, first, second);
    }
  }

  // nextSibling of a node inside its parent, or null (for insertBefore).
  function nextAfter(node) {
    var parent = node ? node.parentNode : null;
    if (!parent || !parent.children) {
      return null;
    }
    var index = elementIndex(node);
    if (index < 0 || index + 1 >= parent.children.length) {
      return null;
    }
    return parent.children[index + 1];
  }

  // -- Thumbnail actions on video cards («Отложить» / «Скачать») -----------

  // Cards in feeds, search, channel, watch-next and the Shorts shelf. Each
  // card gets two compact overlay buttons on its thumbnail: bookmark-plus
  // (defer) and download. The buttons are real <button type="button"> nodes
  // inside a container marked data-ytu-thumb-actions="1"; a click never opens
  // the video (preventDefault + stopPropagation) and reuses the same bridge
  // actions (`defer` / `download`) as the watch-page sheet.
  var CARD_SELECTOR = [
    'yt-lockup-view-model',
    'ytm-video-with-context-renderer',
    'ytm-media-item',
    'ytm-compact-video-renderer',
    'ytm-shorts-lockup-view-model',
    'ytm-video-renderer',
    'ytm-grid-video-renderer',
    'ytm-playlist-video-renderer',
    'ytm-playlist-panel-video-renderer',
    'ytm-channel-video-renderer',
    'ytd-rich-item-renderer',
    'ytd-video-renderer',
    'ytd-compact-video-renderer',
    'ytd-grid-video-renderer',
    'ytd-playlist-video-renderer'
  ].join(', ');

  var THUMB_LINK_SELECTORS = [
    'a.ytLockupViewModelContentImage',
    'a.media-item-thumbnail-container',
    'a.shortsLockupViewModelHostEndpoint',
    'a.YtmCompactMediaItemImage',
    'a[href*="/watch?v="]',
    'a[href*="/shorts/"]',
    'a[href*="/live/"]',
    'a[href*="youtu.be/"]'
  ];

  // Anything inside these must not get thumbnail buttons (the main player,
  // the mini player, Shorts player surfaces and our own UI).
  var PLAYER_REGION_SELECTOR = '#ytu-root, #player-container-id, #movie_player, #player, ' +
    'ytm-player, ytm-watch-player, .html5-video-player, #player-control-overlay';

  function videoIdFromHref(href) {
    var text = String(href || '');
    var match = text.match(/[?&]v=([A-Za-z0-9_-]{11})(?:[&#/]|$)/) ||
      text.match(/\/(?:shorts|live|embed)\/([A-Za-z0-9_-]{11})(?:[?&#/]|$)/) ||
      text.match(/youtu\.be\/([A-Za-z0-9_-]{11})(?:[?&#/]|$)/);
    return match && validId(match[1]) ? match[1] : '';
  }

  function isPlayerRegion(node) {
    return !!closestIn(node, PLAYER_REGION_SELECTOR);
  }

  function cleanCardTitle(value) {
    var text = clip(value == null ? '' : value, 240);
    text = text.replace(/\s*[-–—]\s*play Short\s*$/i, '');
    text = text.replace(/\s+/g, ' ').trim();
    return clip(text, 180);
  }

  function cardTitleOf(card, link) {
    var title = '';
    var titled = qs('h3[title], h4[title]', card);
    if (titled && titled.getAttribute('title')) {
      title = titled.getAttribute('title');
    }
    var selectors = [
      'a.ytLockupMetadataViewModelTitle',
      'h3.media-item-headline',
      'h4.YtmCompactMediaItemHeadline',
      'h3.shortsLockupViewModelHostMetadataTitle',
      'h3',
      'h4'
    ];
    for (var i = 0; i < selectors.length && !title; i++) {
      var node = qs(selectors[i], card);
      if (!node) {
        continue;
      }
      var text = clip(node.textContent || '', 240);
      if (!text) {
        text = clip(node.getAttribute('aria-label') || '', 240);
      }
      if (text) {
        title = text;
      }
    }
    if (!title) {
      var labelled = qs('span[aria-label]', card);
      if (labelled) {
        title = labelled.getAttribute('aria-label') || '';
      }
    }
    if (!title && link) {
      title = link.getAttribute('aria-label') || link.getAttribute('title') || '';
      if (!title) {
        var image = qs('img[alt]', card);
        if (image) {
          title = image.getAttribute('alt') || '';
        }
      }
    }
    return cleanCardTitle(title);
  }

  function cardChannelOf(card) {
    var meta = qs('yt-content-metadata-view-model', card);
    if (meta) {
      var text = clip(meta.textContent || '', 200);
      var parts = text.split(/\s*[•·]\s*/);
      if (parts.length && parts[0]) {
        return clip(parts[0], 120);
      }
    }
    var bylines = qsa('.ytmBadgeAndBylineRendererItemByline', card);
    for (var i = 0; i < bylines.length; i++) {
      var name = clip(bylines[i].textContent || '', 120);
      if (name && !/(views?|просмотр|ago|назад)$/i.test(name) && !/^[\d.,]/.test(name)) {
        return name;
      }
    }
    var avatar = qs('[aria-label^="Go to channel "]', card) || qs('[aria-label^="Перейти на канал "]', card);
    if (avatar) {
      return clip(String(avatar.getAttribute('aria-label') || '')
        .replace(/^(Go to channel|Перейти на канал)\s+/i, ''), 120);
    }
    return '';
  }

  // Returns { host, placement } where host is the positioned box covering the
  // thumbnail (our actions container is appended to it) and placement is
  // 'tr' (top-right corner) or 'tl' (top-left, Shorts: the menu button sits
  // in the top-right corner there).
  function cardThumbHost(card) {
    // Playlist / collection stacks are not single-video previews.
    if (qs('yt-collection-thumbnail-view-model', card)) {
      return null;
    }
    var shorts = card.tagName === 'YTM-SHORTS-LOCKUP-VIEW-MODEL';
    var host = null;
    var placement = 'tr';
    if (shorts) {
      host = qs('yt-thumbnail-view-model', card) ||
        qs('.shortsLockupViewModelHostThumbnailParentContainer', card);
      placement = 'tl';
    } else {
      host = qs('.ytLockupViewModelHost', card) ||
        qs('ytm-thumbnail-cover', card) ||
        qs('ytm-compact-thumbnail', card) ||
        qs('yt-thumbnail-view-model', card) ||
        qs('.video-thumbnail-container-large', card) ||
        qs('.video-thumbnail-container-compact', card);
    }
    if (!host) {
      return null;
    }
    return { host: host, placement: placement };
  }

  function thumbButtonStyle() {
    return {
      'display': 'inline-flex',
      'align-items': 'center',
      'justify-content': 'center',
      'width': '36px',
      'height': '36px',
      'min-width': '36px',
      'min-height': '36px',
      'padding': '0',
      'margin': '0',
      'flex': '0 0 auto',
      'background': 'rgba(0,0,0,0.62)',
      'color': '#ffffff',
      'border': '1px solid rgba(255,255,255,0.22)',
      'border-radius': '50%',
      'font-family': FONT,
      'font-size': '0',
      'line-height': '1',
      'cursor': 'pointer',
      'box-sizing': 'border-box',
      'position': 'relative',
      'touch-action': 'manipulation',
      'pointer-events': 'auto',
      'overflow': 'hidden',
      '-webkit-appearance': 'none',
      'appearance': 'none',
      '-webkit-tap-highlight-color': 'transparent'
    };
  }

  function thumbActionsStyle(placement, compact) {
    var gap = compact ? '4px' : '6px';
    var edge = compact ? '5px' : '8px';
    // Shorts (top-left): leave the top row free for the «New»/live badge on the
    // left and the 40px menu button on the right; stay above the title text.
    var top = placement === 'tl' ? (compact ? '28px' : '32px') : edge;
    return {
      'position': 'absolute',
      'top': top,
      'right': placement === 'tl' ? 'auto' : edge,
      'left': placement === 'tl' ? edge : 'auto',
      'bottom': 'auto',
      'display': 'flex',
      'align-items': 'center',
      'gap': gap,
      'z-index': '4',
      'margin': '0',
      'padding': '0',
      'border': '0',
      'background': 'transparent',
      'pointer-events': 'auto',
      'box-sizing': 'border-box',
      'line-height': '1',
      'font-family': FONT,
      'direction': 'ltr'
    };
  }

  function buildThumbButton(kind) {
    var node = make('button', thumbButtonStyle());
    node.type = 'button';
    node.className = 'ytu-thumb-btn ytu-thumb-' + kind;
    node.setAttribute('data-ytu-ui', '1');
    node.setAttribute('data-ytu-thumb-btn', kind);
    node.setAttribute('data-a', kind === 'download' ? 'download' : 'defer');
    var svg = svgIcon(kind === 'download' ? DOWNLOAD_PATH : BOOKMARK_ADD_PATH, 20, '0 0 24 24');
    node.appendChild(svg);
    var label = kind === 'download' ? 'Скачать видео' : 'Отложить в Отложенные';
    node.title = label;
    node.setAttribute('aria-label', label);
    node.setAttribute('aria-pressed', 'false');
    return { node: node, svg: svg };
  }

  function applyThumbButtonSizes(wrap, wide) {
    if (!wrap) {
      return;
    }
    var compact = wrap.getAttribute('data-size') === 'compact';
    var size = wide ? 44 : compact ? 32 : 36;
    var icon = wide ? 24 : compact ? 18 : 20;
    var pair = [wrap.__ytuDefer, wrap.__ytuDownload];
    for (var i = 0; i < pair.length; i++) {
      if (!pair[i] || !pair[i].node) {
        continue;
      }
      var node = pair[i].node;
      node.style.setProperty('width', size + 'px', 'important');
      node.style.setProperty('height', size + 'px', 'important');
      node.style.setProperty('min-width', size + 'px', 'important');
      node.style.setProperty('min-height', size + 'px', 'important');
      setIconSize(pair[i].svg, icon);
    }
  }

  function buildThumbActions(placement, compact) {
    var wrap = make('div', thumbActionsStyle(placement, compact));
    wrap.setAttribute('data-ytu-ui', '1');
    wrap.setAttribute('data-ytu-thumb-actions', '1');
    wrap.setAttribute('data-placement', placement);
    wrap.setAttribute('data-size', compact ? 'compact' : 'normal');
    var defer = buildThumbButton('defer');
    var download = buildThumbButton('download');
    wrap.appendChild(defer.node);
    wrap.appendChild(download.node);
    wrap.__ytuDefer = defer;
    wrap.__ytuDownload = download;
    wrap.__ytuData = { videoId: '', title: '', channel: '', url: '' };
    bindTap(defer.node, function () {
      cardDefer(wrap);
    });
    bindTap(download.node, function () {
      cardDownload(wrap);
    });
    if (state.scanToken >= 999999) {
      state.scanToken = 0;
    }
    wrap.__ytuKey = 'w' + (++state.thumbSeq);
    applyThumbButtonSizes(wrap, !!state.wide);
    return wrap;
  }

  function thumbVisualKey(id, flags) {
    var progress = flags.dlProgress;
    return id + '|' +
      (flags.deferred === true ? '1' : '0') + '|' +
      (flags.downloaded === true ? '1' : '0') + '|' +
      (flags.dlActive === true ? '1' : '0') + '|' +
      (flags.dlError ? String(flags.dlError) : '') + '|' +
      (progress === null || progress === undefined ? '' : String(Math.round(progress)));
  }

  function applyThumbVisual(wrap) {
    if (!wrap || !wrap.__ytuData) {
      return;
    }
    var id = wrap.__ytuData.videoId;
    var flags = state.cardFlags[id] || {};
    // Повторная отрисовка тех же флагов (частый scan) не трогает DOM.
    var visualKey = thumbVisualKey(id, flags);
    if (wrap.__ytuVisualKey === visualKey) {
      return;
    }
    wrap.__ytuVisualKey = visualKey;
    var defer = wrap.__ytuDefer;
    var dl = wrap.__ytuDownload;
    if (defer) {
      var deferred = flags.deferred === true;
      defer.node.style.setProperty(
        'background',
        deferred ? 'rgba(31,122,74,0.94)' : 'rgba(0,0,0,0.62)',
        'important'
      );
      defer.node.style.setProperty(
        'border-color',
        deferred ? 'rgba(126,226,168,0.9)' : 'rgba(255,255,255,0.22)',
        'important'
      );
      defer.node.style.setProperty('color', '#ffffff', 'important');
      setIconPath(defer.svg, deferred ? BOOKMARK_PATH : BOOKMARK_ADD_PATH);
      var dLabel = deferred ? 'Уже в отложенных' : 'Отложить в Отложенные';
      defer.node.title = dLabel;
      defer.node.setAttribute('aria-label', dLabel);
      defer.node.setAttribute('aria-pressed', deferred ? 'true' : 'false');
    }
    if (dl) {
      var downloaded = flags.downloaded === true;
      var active = !downloaded && flags.dlActive === true;
      var failed = !downloaded && !active && !!flags.dlError;
      var bg = downloaded ? 'rgba(31,122,74,0.94)' :
        active ? 'rgba(24,98,170,0.94)' :
          failed ? 'rgba(120,30,30,0.92)' : 'rgba(0,0,0,0.62)';
      var border = downloaded ? 'rgba(126,226,168,0.9)' :
        active ? 'rgba(62,166,255,0.9)' :
          failed ? 'rgba(255,120,120,0.8)' : 'rgba(255,255,255,0.22)';
      dl.node.style.setProperty('background', bg, 'important');
      dl.node.style.setProperty('border-color', border, 'important');
      dl.node.style.setProperty('color', '#ffffff', 'important');
      if (active) {
        dl.node.classList.add('is-dl-active');
      } else {
        dl.node.classList.remove('is-dl-active');
      }
      setIconPath(dl.svg, downloaded ? CHECK_PATH : DOWNLOAD_PATH);
      var label;
      if (downloaded) {
        label = 'Скачано';
      } else if (active) {
        label = flags.dlProgress !== null && flags.dlProgress !== undefined && flags.dlProgress >= 0
          ? 'Скачивается ' + Math.round(flags.dlProgress) + '%'
          : 'Скачивается…';
      } else if (failed) {
        label = 'Ошибка загрузки';
      } else {
        label = 'Скачать видео';
      }
      dl.node.title = label;
      dl.node.setAttribute('aria-label', label);
      dl.node.setAttribute('aria-pressed', downloaded ? 'true' : 'false');
    }
  }

  function updateThumbVisualsFor(videoId) {
    if (!videoId) {
      return;
    }
    var indexed = state.thumbById && state.thumbById[videoId];
    if (indexed && indexed.length) {
      for (var j = 0; j < indexed.length; j++) {
        var indexedWrap = indexed[j];
        if (indexedWrap && indexedWrap.__ytuData && indexedWrap.__ytuData.videoId === videoId) {
          applyThumbVisual(indexedWrap);
        }
      }
      return;
    }
    var list = state.thumbList || [];
    for (var i = 0; i < list.length; i++) {
      var wrap = list[i];
      if (wrap && wrap.__ytuData && wrap.__ytuData.videoId === videoId) {
        applyThumbVisual(wrap);
      }
    }
  }

  function setCardFlag(videoId, key, value) {
    if (!videoId) {
      return;
    }
    var flags = state.cardFlags[videoId] || (state.cardFlags[videoId] = {});
    flags[key] = value;
    updateThumbVisualsFor(videoId);
    syncCurrentFromCard(videoId);
  }

  function syncCurrentFromCard(videoId) {
    if (!videoId || !state.ctx || state.ctx.videoId !== videoId) {
      return;
    }
    var flags = state.cardFlags[videoId];
    if (!flags) {
      return;
    }
    if (typeof flags.deferred === 'boolean') {
      state.deferredCurrent = flags.deferred;
    }
    if (typeof flags.downloaded === 'boolean') {
      state.downloadedCurrent = flags.downloaded;
    }
    if (flags.dlActive === true) {
      state.dlVideoId = videoId;
      state.dlActive = true;
      state.dlProgress = flags.dlProgress === undefined ? null : flags.dlProgress;
      state.dlError = flags.dlError || '';
      state.dlStartedAt = flags.dlStartedAt || nowMs();
      state.dlCheckedAt = 0;
    } else if (flags.downloaded === true && state.dlVideoId === videoId) {
      state.dlActive = false;
      state.dlProgress = 100;
      state.dlError = '';
    }
    applyCapsuleFlags();
  }

  function cardPayload(wrap) {
    var data = wrap && wrap.__ytuData;
    if (!data || !validId(data.videoId)) {
      return null;
    }
    return {
      videoId: data.videoId,
      title: data.title || '',
      channel: data.channel || '',
      url: data.url || ('https://www.youtube.com/watch?v=' + data.videoId)
    };
  }

  function cardDefer(wrap) {
    var payload = cardPayload(wrap);
    if (!payload) {
      return;
    }
    var flags = state.cardFlags[payload.videoId] || {};
    if (flags.deferred === true) {
      showToast('Уже в отложенных');
      return;
    }
    var result = invoke('defer', payload);
    if (!result.ok) {
      var known = queryFlag('isDeferred', payload.videoId);
      if (known === true) {
        setCardFlag(payload.videoId, 'deferred', true);
        showToast('Уже в отложенных');
      } else {
        showActionError(result);
      }
      return;
    }
    setCardFlag(payload.videoId, 'deferred', true);
    showToast('Добавлено в отложенные');
  }

  function cardDownload(wrap) {
    var payload = cardPayload(wrap);
    if (!payload) {
      return;
    }
    var id = payload.videoId;
    var flags = state.cardFlags[id] || {};
    if (flags.downloaded === true) {
      showToast('Уже скачано');
      return;
    }
    if (flags.dlActive === true) {
      showToast('Скачивание уже идёт');
      return;
    }
    var result = invoke('download', payload);
    if (!result.ok) {
      var known = queryFlag('isDownloaded', id);
      if (known === true) {
        setCardFlag(id, 'downloaded', true);
        showToast('Уже скачано');
      } else {
        showActionError(result);
      }
      return;
    }
    var store = state.cardFlags[id] || (state.cardFlags[id] = {});
    store.dlActive = true;
    store.dlProgress = null;
    store.dlError = '';
    store.dlStartedAt = nowMs();
    store.downloaded = false;
    state.cardDownloadActive[id] = { startedAt: nowMs(), lastCheck: nowMs() };
    updateThumbVisualsFor(id);
    syncCurrentFromCard(id);
    showToast('Скачивание начато');
  }

  // Throttled isDownloaded check for downloads started from thumbnail cards:
  // starts at 1.5 s and backs off up to 15 s, stops when there are no active
  // entries or after DOWNLOAD_STALE_MS. Does nothing when idle.
  function pollCardDownloads() {
    var active = state.cardDownloadActive;
    if (!active) {
      return;
    }
    var now = nowMs();
    var ids = [];
    for (var key in active) {
      if (Object.prototype.hasOwnProperty.call(active, key)) {
        ids.push(key);
      }
    }
    for (var i = 0; i < ids.length; i++) {
      var id = ids[i];
      var entry = active[id];
      if (!entry) {
        continue;
      }
      if (entry.startedAt && now - entry.startedAt > DOWNLOAD_STALE_MS) {
        delete active[id];
        var stale = state.cardFlags[id];
        if (stale && stale.dlActive === true && stale.downloaded !== true) {
          stale.dlActive = false;
          stale.dlProgress = null;
          updateThumbVisualsFor(id);
          syncCurrentFromCard(id);
        }
        continue;
      }
      var interval = entry.interval || DOWNLOAD_POLL_MS;
      var lastCheck = entry.lastCheck || entry.startedAt || 0;
      if (lastCheck && now - lastCheck < interval) {
        continue;
      }
      entry.lastCheck = now;
      entry.interval = Math.min(Math.round(interval * 1.5), DOWNLOAD_POLL_MAX_MS);
      var done = queryFlag('isDownloaded', id);
      if (done === true) {
        delete active[id];
        var flags = state.cardFlags[id] || (state.cardFlags[id] = {});
        flags.downloaded = true;
        flags.dlActive = false;
        flags.dlProgress = 100;
        flags.dlError = '';
        updateThumbVisualsFor(id);
        syncCurrentFromCard(id);
      }
    }
  }

  function ensureCardObserver() {
    if (state.cardIO !== undefined) {
      return state.cardIO;
    }
    if (typeof window.IntersectionObserver !== 'function') {
      state.cardIO = null;
      return null;
    }
    try {
      state.cardIO = new window.IntersectionObserver(function (entries) {
        for (var i = 0; i < entries.length; i++) {
          var entry = entries[i];
          if (!entry || !entry.isIntersecting || !entry.target) {
            continue;
          }
          (function (node) {
            safe(function () {
              queryCardFlags(node);
            });
          })(entry.target);
        }
      }, { root: null, rootMargin: '120px', threshold: 0 });
    } catch (ignored) {
      state.cardIO = null;
    }
    return state.cardIO;
  }

  function unobserveThumb(wrap) {
    if (!wrap) {
      return;
    }
    if (wrap.__ytuObserved && state.cardIO) {
      try {
        state.cardIO.unobserve(wrap);
      } catch (ignored) {
        // Observer is best-effort.
      }
    }
    wrap.__ytuObserved = false;
  }

  function queryCardFlags(wrap, force) {
    var data = wrap && wrap.__ytuData;
    if (!data || !validId(data.videoId)) {
      return;
    }
    var id = data.videoId;
    // Флаги кэшируются по videoId: мост не дёргается на каждом тике/скане.
    if (state.cardQueried[id] && !force) {
      applyThumbVisual(wrap);
      return;
    }
    state.cardQueried[id] = 1;
    var flags = state.cardFlags[id] || (state.cardFlags[id] = {});
    var deferred = queryFlag('isDeferred', id);
    var downloaded = queryFlag('isDownloaded', id);
    if (deferred !== null) {
      flags.deferred = deferred;
    }
    if (downloaded !== null) {
      if (downloaded === true) {
        flags.downloaded = true;
        flags.dlActive = false;
        flags.dlProgress = 100;
        flags.dlError = '';
        delete state.cardDownloadActive[id];
      } else {
        // Удалённая/несостоявшаяся загрузка сбрасывает подсветку «Скачано»;
        // идущую загрузку (есть в cardDownloadActive) не трогаем.
        flags.downloaded = false;
        if (flags.dlActive === true && !state.cardDownloadActive[id]) {
          flags.dlActive = false;
        }
      }
    }
    updateThumbVisualsFor(id);
    if (state.ctx && state.ctx.videoId === id) {
      if (deferred !== null) {
        state.deferredCurrent = deferred;
      }
      if (downloaded !== null) {
        state.downloadedCurrent = downloaded;
      }
      applyCapsuleFlags();
    }
  }

  function isNearViewport(node) {
    try {
      if (!node || typeof node.getBoundingClientRect !== 'function') {
        return false;
      }
      var rect = node.getBoundingClientRect();
      if (!rect || rect.width <= 0 || rect.height <= 0) {
        return false;
      }
      var height = Number(window.innerHeight) || 0;
      if (height <= 0) {
        return true;
      }
      return rect.bottom >= -CARD_NEAR_VIEWPORT_PX &&
        rect.top <= height + CARD_NEAR_VIEWPORT_PX;
    } catch (ignored) {
      return false;
    }
  }

  // Перепроверка флагов при возврате на страницу (после удаления загрузки
  // в библиотеке и т.п.): сбрасываем кэш и опрашиваем только видимые карточки.
  function revalidateCardFlags() {
    state.cardQueried = {};
    var list = state.thumbList || [];
    for (var i = 0; i < list.length; i++) {
      var wrap = list[i];
      if (!wrap || !wrap.__ytuData || !validId(wrap.__ytuData.videoId)) {
        continue;
      }
      if (!isNearViewport(wrap)) {
        continue;
      }
      queryCardFlags(wrap, true);
    }
  }

  function observeThumb(wrap) {
    if (!wrap || wrap.__ytuObserved) {
      return;
    }
    var id = wrap.__ytuData && wrap.__ytuData.videoId;
    if (!id) {
      return;
    }
    if (state.cardQueried[id]) {
      applyThumbVisual(wrap);
    }
    var io = ensureCardObserver();
    if (io) {
      try {
        io.observe(wrap);
        wrap.__ytuObserved = true;
        return;
      } catch (ignored) {
        // Fall through to a direct query.
      }
    }
    // No IntersectionObserver (old WebView / fake DOM): query directly, but
    // limit synchronous bridge calls per scan pass.
    if ((state.thumbQueryBudget || 0) > 0) {
      state.thumbQueryBudget--;
      queryCardFlags(wrap);
    }
  }

  function patchThumbHostPosition(host) {
    var style = styleOf(host);
    if (style && style.position && style.position !== 'static') {
      return false;
    }
    if (!host.__ytuThumbPosPatched) {
      host.__ytuThumbPosPrev = host.style.getPropertyValue('position') || '';
      host.style.setProperty('position', 'relative', 'important');
      host.__ytuThumbPosPatched = true;
    }
    return true;
  }

  function restoreThumbHostPosition(host) {
    if (!host || !host.__ytuThumbPosPatched) {
      return;
    }
    var prev = host.__ytuThumbPosPrev || '';
    host.__ytuThumbPosPatched = false;
    host.__ytuThumbPosPrev = '';
    if (prev) {
      host.style.setProperty('position', prev, 'important');
    } else {
      host.style.removeProperty('position');
    }
  }

  function dropThumbWrap(wrap) {
    if (!wrap) {
      return;
    }
    unobserveThumb(wrap);
    if (wrap.parentNode) {
      wrap.parentNode.removeChild(wrap);
    }
    var host = wrap.__ytuHost;
    if (host) {
      if (host.__ytuThumbActions === wrap) {
        host.__ytuThumbActions = null;
      }
      if (wrap.__ytuPatchedHost === host) {
        restoreThumbHostPosition(host);
      }
    }
  }

  function cleanupThumbCards() {
    var list = state.thumbList || [];
    for (var i = 0; i < list.length; i++) {
      dropThumbWrap(list[i]);
    }
    state.thumbList = [];
    state.thumbById = {};
    if (state.cardIO && typeof state.cardIO.disconnect === 'function') {
      try {
        state.cardIO.disconnect();
      } catch (ignored) {
        // Best-effort.
      }
    }
    state.cardIO = undefined;
    var stale = qsa('[data-ytu-thumb-actions="1"]');
    for (var j = 0; j < stale.length; j++) {
      if (stale[j] && stale[j].parentNode) {
        stale[j].parentNode.removeChild(stale[j]);
      }
    }
  }

  function scanThumbCards() {
    state.lastCardScan = nowMs();
    if (!state.started || !document.body) {
      return;
    }
    state.scanToken = (state.scanToken || 0) + 1;
    var token = state.scanToken;
    state.thumbQueryBudget = 8;
    var cards = [];
    try {
      cards = qsa(CARD_SELECTOR);
    } catch (ignoredCards) {
      cards = [];
    }
    // O(n): помечаем карточки токеном скана, затем для каждой проверяем
    // предков вверх по DOM вместо попарного contains() (было O(n^2)).
    for (var m = 0; m < cards.length; m++) {
      if (cards[m] && cards[m].nodeType === 1) {
        cards[m].__ytuCardScan = token;
      }
    }
    for (var i = 0; i < cards.length; i++) {
      var card = cards[i];
      if (!card || card.nodeType !== 1 || isOursElement(card)) {
        continue;
      }
      if (isPlayerRegion(card)) {
        continue;
      }
      var nested = false;
      var ancestor = card.parentNode;
      while (ancestor && ancestor.nodeType === 1) {
        if (ancestor.__ytuCardScan === token) {
          nested = true;
          break;
        }
        ancestor = ancestor.parentNode;
      }
      if (nested) {
        continue;
      }
      var link = null;
      for (var l = 0; l < THUMB_LINK_SELECTORS.length && !link; l++) {
        var found = qs(THUMB_LINK_SELECTORS[l], card);
        if (found && videoIdFromHref(found.getAttribute('href'))) {
          link = found;
        }
      }
      if (!link) {
        continue;
      }
      var videoId = videoIdFromHref(link.getAttribute('href'));
      if (!videoId) {
        continue;
      }
      var info = cardThumbHost(card);
      if (!info || !info.host) {
        continue;
      }
      var host = info.host;
      var wrap = host.__ytuThumbActions;
      var compact;
      if (card.tagName === 'YTM-COMPACT-VIDEO-RENDERER') {
        compact = true;
      } else if (wrap && typeof wrap.__ytuCompact === 'boolean' &&
          wrap.__ytuCompactEpoch === state.layoutEpoch) {
        compact = wrap.__ytuCompact;
      } else {
        // Layout-read (getBoundingClientRect) только для новой карточки или
        // после смены раскладки, а не на каждом скане.
        var box = rectBox(host);
        compact = !!(box && box.width > 0 && box.width < 240);
      }
      var size = compact ? 'compact' : 'normal';
      if (!wrap || wrap.parentNode !== host) {
        if (wrap) {
          dropThumbWrap(wrap);
        }
        wrap = buildThumbActions(info.placement, compact);
        wrap.__ytuHost = host;
        host.appendChild(wrap);
        host.__ytuThumbActions = wrap;
        state.thumbList.push(wrap);
      }
      wrap.__ytuCompact = compact;
      wrap.__ytuCompactEpoch = state.layoutEpoch;
      wrap.__ytuSeen = token;
      var data = wrap.__ytuData;
      var changed = data.videoId !== videoId;
      data.videoId = videoId;
      data.title = cardTitleOf(card, link);
      data.channel = cardChannelOf(card);
      data.url = 'https://www.youtube.com/watch?v=' + videoId;
      if (wrap.getAttribute('data-video-id') !== videoId) {
        wrap.setAttribute('data-video-id', videoId);
      }
      if (wrap.getAttribute('data-placement') !== info.placement) {
        wrap.setAttribute('data-placement', info.placement);
        setStyles(wrap, thumbActionsStyle(info.placement, compact));
      }
      if (wrap.getAttribute('data-size') !== size) {
        wrap.setAttribute('data-size', size);
        setStyles(wrap, thumbActionsStyle(info.placement, compact));
        applyThumbButtonSizes(wrap, !!state.wide);
      }
      if (changed) {
        unobserveThumb(wrap);
      }
      if (!wrap.__ytuPatchedHost && patchThumbHostPosition(host)) {
        wrap.__ytuPatchedHost = host;
      }
      applyThumbVisual(wrap);
      observeThumb(wrap);
    }
    // Prune containers whose card is gone or no longer a video preview.
    var list = state.thumbList;
    for (var k = list.length - 1; k >= 0; k--) {
      var item = list[k];
      if (!item || item.__ytuSeen !== token) {
        dropThumbWrap(item);
        list.splice(k, 1);
      }
    }
    // Индекс videoId -> контейнеры: точечное обновление визуала без обхода
    // всего списка карточек при каждом изменении флага.
    var index = {};
    for (var t = 0; t < list.length; t++) {
      var indexedWrap = list[t];
      var indexedId = indexedWrap && indexedWrap.__ytuData && indexedWrap.__ytuData.videoId;
      if (!indexedId) {
        continue;
      }
      if (!index[indexedId]) {
        index[indexedId] = [];
      }
      index[indexedId].push(indexedWrap);
    }
    state.thumbById = index;
  }

  // -- Player controls: «Фон» button --------------------------------------

  function rectArea(node) {
    try {
      if (node && node.getBoundingClientRect) {
        var rect = node.getBoundingClientRect();
        return Math.max(0, (rect.width || 0) * (rect.height || 0));
      }
    } catch (ignored) {
      // Layout info is a hint only.
    }
    return 0;
  }

  // Picks the "main" video when several <video> elements exist (feed previews,
  // a minimized player): playing video with the largest area wins.
  function fallbackVideo() {
    var videos = qsa('video');
    var best = null;
    var bestScore = -Infinity;
    for (var i = 0; i < videos.length && i < 12; i++) {
      var video = videos[i];
      if (!video) {
        continue;
      }
      var shown = isShownEl(video);
      if (!shown && best) {
        continue;
      }
      var score = 0;
      if (!video.paused && !video.ended) {
        score += 4;
        if ((Number(video.currentTime) || 0) > 0) {
          score += 2;
        }
      }
      score += Math.min(rectArea(video), 1e7) / 1e8;
      if (score > bestScore) {
        bestScore = score;
        best = video;
      }
    }
    return best;
  }

  function playerRootOf(node) {
    if (!node) {
      return null;
    }
    return closestIn(node, PLAYER_ROOT_SELECTOR);
  }

  function pickControlsContainer() {
    for (var s = 0; s < CONTROL_SELECTORS.length; s++) {
      var nodes = qsa(CONTROL_SELECTORS[s]);
      var best = null;
      var bestScore = -Infinity;
      for (var i = 0; i < nodes.length && i < 8; i++) {
        var node = nodes[i];
        if (!node || isOursElement(node) || !isShownEl(node)) {
          continue;
        }
        var root = playerRootOf(node) || node.parentNode || null;
        var video = null;
        try {
          video = root && root.querySelector ? root.querySelector('video') : null;
        } catch (ignored) {
          video = null;
        }
        var score = 0;
        if (video) {
          score += 4;
          if (!video.paused && !video.ended) {
            score += 2;
          }
        }
        var area = rectArea(root);
        if (area > 0) {
          score += 1;
        }
        score += Math.min(area, 1e7) / 1e8;
        if (score > bestScore) {
          bestScore = score;
          best = { host: node, root: root };
        }
      }
      if (best) {
        return best;
      }
    }
    return null;
  }

  function rectBox(node) {
    try {
      if (node && typeof node.getBoundingClientRect === 'function') {
        var r = node.getBoundingClientRect();
        return {
          left: Number(r.left) || 0,
          top: Number(r.top) || 0,
          right: Number(r.right) || 0,
          bottom: Number(r.bottom) || 0,
          width: Number(r.width) || 0,
          height: Number(r.height) || 0,
          ok: true
        };
      }
    } catch (ignoredRect) {
      // Layout info is a hint only.
    }
    return null;
  }

  function hasVideoIn(node) {
    if (!node) {
      return false;
    }
    try {
      return !!(node.querySelector && node.querySelector('video'));
    } catch (ignoredVideo) {
      return false;
    }
  }

  function pickFallbackRoot() {
    var video = fallbackVideo();
    var root = playerRootOf(video);
    if (!root) {
      root = qs('ytm-player, .html5-video-player, #movie_player, #player, ytd-player, ' +
        'ytm-watch-player, .player-container, #player-container-id');
    }
    if (!root && video && video.parentNode &&
        video.parentNode !== document.body && video.parentNode !== document.documentElement) {
      root = video.parentNode;
    }
    // Never anchor to a zero-height wrapper (e.g. `.html5-video-container`):
    // climb to an ancestor that actually covers the video.
    var guard = 0;
    while (root && guard < 5) {
      var box = rectBox(root);
      if (!box || box.height >= 20) {
        break;
      }
      root = root.parentNode;
      if (root === document.body || root === document.documentElement) {
        root = null;
        break;
      }
      guard++;
    }
    if (root && !isShownEl(root)) {
      return null;
    }
    return root;
  }

  // m.youtube.com (mobile web player, 2025+ markup): the player lives in a
  // fixed `#player-container-id` box that covers the video exactly, and the
  // native controls live in `#player-control-overlay.new-controls` with
  // `.player-controls-bottom-right` (fullscreen) and `.player-controls-bottom-left`
  // (time). The overlay content is hidden with `visibility:hidden` together with
  // the `.ytp-*` chrome, which is removed from the DOM while autohidden.
  function mobileOverlayHost() {
    var nodes = qsa('#player-container-id');
    for (var i = 0; i < nodes.length && i < 4; i++) {
      var node = nodes[i];
      if (!node || isOursElement(node) || !isShownEl(node) || !hasVideoIn(node)) {
        continue;
      }
      var box = rectBox(node);
      if (box && (box.width < 80 || box.height < 45)) {
        continue;
      }
      return node;
    }
    return null;
  }

  // Docks «Фон» inside the player container right next to the fullscreen
  // button (same row, vertically centred) so it lines up with the native
  // bottom controls when they are shown and stays visible in the lower-right
  // corner of the video when they are autohidden. Works in fullscreen too
  // because YouTube makes `#player-container-id` itself the fullscreen element.
  function positionOverlayButton(container) {
    var bg = state.ui && state.ui.bgBtn;
    if (!bg || !container) {
      return;
    }
    var right = 80;
    var bottom = 33;
    var box = rectBox(container);
    if (box && box.width > 0) {
      if (box.width < 220 || box.height < 120) {
        right = 8;
        bottom = 8;
      } else {
        var br = null;
        try {
          br = container.querySelector('.player-controls-bottom-right');
        } catch (ignoredBr) {
          br = null;
        }
        var brBox = rectBox(br);
        if (brBox && brBox.width >= 24 && brBox.height >= 24) {
          var h = state.wide ? 44 : 38;
          right = Math.round(box.right - brBox.left + 8);
          bottom = Math.round(box.bottom - brBox.bottom + Math.max(0, (brBox.height - h) / 2));
        }
      }
      if (right < 4) {
        right = 4;
      }
      if (bottom < 4) {
        bottom = 4;
      }
    }
    bg.style.setProperty('position', 'absolute', 'important');
    bg.style.setProperty('right', right + 'px', 'important');
    bg.style.setProperty('bottom', bottom + 'px', 'important');
    bg.style.setProperty('left', 'auto', 'important');
    bg.style.setProperty('top', 'auto', 'important');
    bg.style.setProperty('z-index', '25', 'important');
    bg.style.setProperty('margin', '0', 'important');
  }

  function fallbackControlsVisible(root) {
    if (!root) {
      return true;
    }
    try {
      if (root.classList) {
        var names = ['ytp-autohide', 'ytp-hide-controls', 'ytp-autohide-active'];
        for (var i = 0; i < names.length; i++) {
          if (root.classList.contains(names[i])) {
            return false;
          }
        }
      }
    } catch (ignoredAutohide) {
      // classList is best-effort.
    }
    var bottom = qs('.ytp-chrome-bottom, .ytp-chrome-controls, .ytm-player-controls', root);
    if (bottom) {
      var style = styleOf(bottom);
      if (style && style.opacity !== '' && style.opacity !== undefined &&
          parseFloat(style.opacity) === 0) {
        return false;
      }
    }
    return true;
  }

  function restoreFallbackPosition() {
    var root = state.ui && state.ui.fallbackRoot;
    if (root && root.__ytuPosPatched !== undefined) {
      if (root.__ytuPosPatched) {
        root.style.setProperty('position', root.__ytuPosPatched, 'important');
      } else {
        root.style.removeProperty('position');
      }
      root.__ytuPosPatched = undefined;
    }
    if (state.ui) {
      state.ui.fallbackRoot = null;
    }
  }

  function applyBgModeStyles(mode) {
    var bg = state.ui && state.ui.bgBtn;
    if (!bg) {
      return;
    }
    if (mode === 'fallback') {
      bg.style.setProperty('position', 'absolute', 'important');
      bg.style.setProperty('right', '8px', 'important');
      bg.style.setProperty('bottom', '46px', 'important');
      bg.style.setProperty('left', 'auto', 'important');
      bg.style.setProperty('top', 'auto', 'important');
      bg.style.setProperty('z-index', '20', 'important');
      bg.style.setProperty('margin', '0', 'important');
    } else if (mode === 'overlay') {
      // positionOverlayButton() sets the final right/bottom/z-index.
      var host = state.ui && state.ui.bgHost;
      if (host) {
        positionOverlayButton(host);
      } else {
        bg.style.setProperty('position', 'absolute', 'important');
        bg.style.setProperty('right', '80px', 'important');
        bg.style.setProperty('bottom', '33px', 'important');
        bg.style.setProperty('z-index', '25', 'important');
        bg.style.setProperty('margin', '0', 'important');
      }
    } else {
      bg.style.setProperty('position', 'relative', 'important');
      bg.style.setProperty('right', 'auto', 'important');
      bg.style.setProperty('bottom', 'auto', 'important');
      bg.style.setProperty('left', 'auto', 'important');
      bg.style.setProperty('top', 'auto', 'important');
      bg.style.setProperty('z-index', 'auto', 'important');
      bg.style.setProperty('margin', '0 2px', 'important');
    }
    updateBgButton();
  }

  function ensurePlayerButton() {
    var bg = state.ui && state.ui.bgBtn;
    if (!bg) {
      return;
    }
    var ctx = state.ctx || getContext();
    if (!ctx.videoId) {
      if (bg.parentNode) {
        bg.parentNode.removeChild(bg);
      }
      restoreFallbackPosition();
      state.ui.bgHost = null;
      state.ui.bgMode = '';
      return;
    }
    // Fast path: the button already lives in native controls whose player is
    // still on screen with a <video>. Avoids re-picking and moving the button
    // while YouTube only toggles visibility of its own control bar.
    if (state.ui.bgMode === 'native' && bg.parentNode) {
      var currentRoot = playerRootOf(bg.parentNode);
      if (hasVideoIn(currentRoot) && isAttachedEl(bg.parentNode) && isShownEl(currentRoot)) {
        state.ui.bgHost = bg.parentNode;
        bg.style.setProperty('display', 'inline-flex', 'important');
        return;
      }
    }
    // Fast path for the mobile overlay container: keep the node where it is
    // and only refresh its coordinates (rotation / fullscreen resize).
    if (state.ui.bgMode === 'overlay' && bg.parentNode && isAttachedEl(bg.parentNode) &&
        isShownEl(bg.parentNode) && hasVideoIn(bg.parentNode)) {
      state.ui.bgHost = bg.parentNode;
      bg.style.setProperty('display', 'inline-flex', 'important');
      positionOverlayButton(bg.parentNode);
      return;
    }
    var picked = pickControlsContainer();
    var mode = 'native';
    var host = null;
    var root = null;
    if (picked) {
      host = picked.host;
      root = picked.root;
    } else {
      host = mobileOverlayHost();
      if (host) {
        mode = 'overlay';
        root = host;
      } else {
        root = pickFallbackRoot();
        if (root) {
          host = root;
          mode = 'fallback';
        }
      }
    }
    if (!host) {
      if (bg.parentNode) {
        bg.parentNode.removeChild(bg);
      }
      restoreFallbackPosition();
      state.ui.bgHost = null;
      state.ui.bgMode = '';
      return;
    }
    if (mode === 'fallback') {
      if (root && root.__ytuPosPatched === undefined) {
        var style = styleOf(root);
        var position = style ? style.position : '';
        if (!position || position === 'static') {
          root.__ytuPosPatched = root.style.getPropertyValue('position') || '';
          root.style.setProperty('position', 'relative', 'important');
        }
      }
      state.ui.fallbackRoot = root;
    } else {
      restoreFallbackPosition();
    }
    var modeChanged = state.ui.bgMode !== mode;
    state.ui.bgHost = host;
    state.ui.bgMode = mode;
    if (bg.parentNode !== host) {
      host.appendChild(bg);
    }
    if (mode === 'fallback') {
      var visible = fallbackControlsVisible(root);
      bg.style.setProperty('display', visible ? 'inline-flex' : 'none', 'important');
    } else {
      bg.style.setProperty('display', 'inline-flex', 'important');
    }
    if (mode === 'overlay') {
      // Coordinates are refreshed on every pass (cheap), the visual restyle
      // only when the mode actually changed.
      if (modeChanged) {
        applyBgModeStyles(mode);
      } else {
        positionOverlayButton(host);
      }
    } else if (modeChanged) {
      applyBgModeStyles(mode);
    }
  }

  function cleanupEmbedded() {
    var ui = state.ui;
    if (!ui) {
      return;
    }
    restoreFallbackPosition();
    restoreHiddenNav();
    cleanupThumbCards();
    var nodes = [ui.gear, ui.navDeferred, ui.navDownloads, ui.bgBtn];
    for (var i = 0; i < nodes.length; i++) {
      var node = nodes[i];
      if (node && node.parentNode) {
        node.parentNode.removeChild(node);
      }
    }
    // Stale copies marked as ours (paranoia against duplicates after rebuild).
    var marked = qsa('[data-ytu-embed="1"]');
    for (var j = 0; j < marked.length; j++) {
      if (marked[j] && marked[j].parentNode) {
        marked[j].parentNode.removeChild(marked[j]);
      }
    }
  }

  function removeLegacyCardActions() {
    var selectors = ['.ytu-card-actions', '.ytu-card-btn'];
    for (var s = 0; s < selectors.length; s++) {
      var nodes = qsa(selectors[s]);
      for (var i = 0; i < nodes.length; i++) {
        if (nodes[i] && nodes[i].parentNode) {
          nodes[i].parentNode.removeChild(nodes[i]);
        }
      }
    }
  }

  function ensureEmbedded() {
    if (!state.started || !state.ui) {
      return;
    }
    ensureGearButton();
    ensureNavButtons();
    ensurePlayerButton();
    if (state.cardsDirty) {
      state.cardsDirty = false;
      safe(scanThumbCards);
    }
  }

  // ---------------------------------------------------------------------
  // Layout / sizing.
  // ---------------------------------------------------------------------

  function isCompact() {
    return (Number(window.innerWidth) || 0) <= 400;
  }

  function isWide() {
    return (Number(window.innerWidth) || 0) >= WIDE_WIDTH;
  }

  function setBox(node, width, height) {
    if (!node || !node.style) {
      return;
    }
    node.style.setProperty('width', width + 'px', 'important');
    node.style.setProperty('height', height + 'px', 'important');
    node.style.setProperty('min-width', width + 'px', 'important');
    node.style.setProperty('min-height', height + 'px', 'important');
  }

  // Wide screens / Android TV: bigger touch/D-pad targets for our controls.
  // Inline styles use !important, so the sizes are set here as well as in CSS.
  function applyWideControls(wide) {
    if (!state.ui) {
      return;
    }
    var i;
    var button;
    setBox(state.ui.gear, wide ? 44 : 40, wide ? 44 : 40);
    if (state.ui.gearIcon) {
      setIconSize(state.ui.gearIcon, wide ? 24 : 22);
    }
    if (state.ui.bgBtn) {
      state.ui.bgBtn.style.setProperty('height', wide ? '44px' : '38px', 'important');
      state.ui.bgBtn.style.setProperty('min-height', wide ? '44px' : '38px', 'important');
      state.ui.bgBtn.style.setProperty('min-width', '44px', 'important');
      state.ui.bgBtn.style.setProperty('font-size', wide ? '14px' : '12px', 'important');
      if (state.ui.bgIcon) {
        setIconSize(state.ui.bgIcon, wide ? 20 : 18);
      }
    }
    if (state.ui.navDeferred) {
      state.ui.navDeferred.style.setProperty('height', '56px', 'important');
      state.ui.navDeferred.style.setProperty('min-height', '56px', 'important');
      state.ui.navDeferred.style.setProperty('min-width', '44px', 'important');
    }
    if (state.ui.navDownloads) {
      state.ui.navDownloads.style.setProperty('height', '56px', 'important');
      state.ui.navDownloads.style.setProperty('min-height', '56px', 'important');
      state.ui.navDownloads.style.setProperty('min-width', '44px', 'important');
    }
    setBox(state.ui.closeBtn, wide ? 44 : 36, wide ? 44 : 36);
    if (state.ui.closeBtn) {
      state.ui.closeBtn.style.setProperty('font-size', wide ? '24px' : '22px', 'important');
    }
    if (state.ui.closeFooter) {
      state.ui.closeFooter.style.setProperty('height', '44px', 'important');
      state.ui.closeFooter.style.setProperty('min-height', '44px', 'important');
      state.ui.closeFooter.style.setProperty('font-size', wide ? '14px' : '13.5px', 'important');
    }
    if (state.ui.panelActions) {
      for (i = 0; i < state.ui.panelActions.length; i++) {
        button = state.ui.panelActions[i];
        button.style.setProperty('height', wide ? '56px' : '52px', 'important');
        button.style.setProperty('min-height', '44px', 'important');
        button.style.setProperty('font-size', wide ? '14px' : '13px', 'important');
      }
    }
    if (state.ui.checkUpdate) {
      state.ui.checkUpdate.style.setProperty('height', wide ? '44px' : '36px', 'important');
      state.ui.checkUpdate.style.setProperty('min-height', wide ? '44px' : '36px', 'important');
    }
    var ctxButtons = [state.ui.ctxDefer, state.ui.ctxDownload];
    for (i = 0; i < ctxButtons.length; i++) {
      button = ctxButtons[i];
      if (!button) {
        continue;
      }
      button.style.setProperty('height', wide ? '44px' : '40px', 'important');
      button.style.setProperty('min-height', wide ? '44px' : '40px', 'important');
      button.style.setProperty('font-size', wide ? '13px' : '12px', 'important');
    }
    var thumbs = state.thumbList || [];
    for (i = 0; i < thumbs.length; i++) {
      applyThumbButtonSizes(thumbs[i], wide);
    }
    if (state.ui.bgMode === 'overlay' && state.ui.bgHost) {
      positionOverlayButton(state.ui.bgHost);
    }
  }

  function applyLayout() {
    state.layoutEpoch = (state.layoutEpoch || 0) + 1;
    state.compact = isCompact();
    state.wide = isWide();
    applyWideControls(state.wide);
    updateBgButton();
  }

  // ---------------------------------------------------------------------
  // Build / rebuild.
  // ---------------------------------------------------------------------

  function buildUi() {
    if (!document.body) {
      return;
    }
    if (state.ui && state.ui.root && state.ui.root.isConnected) {
      return;
    }
    ensureFocusStyle();
    var stale = document.getElementById(ROOT_ID);
    if (stale && stale.parentNode) {
      stale.parentNode.removeChild(stale);
    }
    if (state.ui) {
      cleanupEmbedded();
    }
    removeLegacyCardActions();
    state.panelOpen = false;
    state.ui = {};

    var root = make('div', rootStyle());
    root.id = ROOT_ID;

    root.appendChild(buildToast());
    root.appendChild(buildPanel());

    document.body.appendChild(root);
    state.ui.root = root;

    state.ui.gear = buildGearButton();
    state.ui.bgBtn = buildBgButton();
    state.ui.navDeferred = buildNavButton('deferred');
    state.ui.navDownloads = buildNavButton('downloads');
    state.ui.bgMode = '';
    state.ui.bgHost = null;
    state.ui.fallbackRoot = null;
    state.ui.hiddenNav = [];

    applyLayout();
    renderStatus(state.status || null);
    updatePlayerUi();
    applyCapsuleFlags();
    ensureEmbedded();
  }

  function ensureUi() {
    if (state.ui && state.ui.root && state.ui.root.isConnected) {
      return true;
    }
    if (!document.body) {
      return false;
    }
    buildUi();
    return !!(state.ui && state.ui.root && state.ui.root.isConnected);
  }

  // ---------------------------------------------------------------------
  // UI state and actions.
  // ---------------------------------------------------------------------

  function setBadge(node, text, red) {
    if (!node) {
      return;
    }
    if (text === null || text === undefined) {
      node.style.setProperty('display', 'none', 'important');
      setText(node, '');
      return;
    }
    setText(node, String(text));
    node.style.setProperty('display', 'flex', 'important');
    node.style.setProperty('background', red ? 'rgba(255,0,51,0.18)' : '#3A3A3A', 'important');
    node.style.setProperty('color', red ? '#FF6B84' : C_TEXT, 'important');
  }

  function renderBadges(data) {
    if (!state.ui) {
      return;
    }
    var deferred = data ? data.deferredCount : null;
    setBadge(
      state.ui.badgeDeferred,
      deferred === null || deferred === undefined ? null : String(deferred),
      false
    );
    var total = data ? data.downloadsTotal : null;
    var active = data ? data.downloadsActive : null;
    var hasTotal = total !== null && total !== undefined;
    var hasActive = active !== null && active !== undefined;
    var text = null;
    var red = false;
    if (hasTotal) {
      text = hasActive ? String(active) + '/' + String(total) : String(total);
      red = hasActive && active > 0;
    } else if (hasActive && active > 0) {
      text = String(active);
      red = true;
    }
    setBadge(state.ui.badgeDownloads, text, red);
  }

  function renderStatus(status) {
    if (!state.ui || !state.ui.vpn) {
      return;
    }
    var data = status || null;
    state.status = data;
    var enabled = data ? data.enabled : null;
    var logged = data ? data.logged : null;

    // Header pill: «Обход активен» / «Обход выключен» / нет данных.
    var pillText = 'Обход: нет данных';
    var pillBg = 'rgba(255,255,255,0.08)';
    var pillColor = '#C9C9C9';
    var pillDot = C_WARNING;
    if (data && enabled === true) {
      pillText = 'Обход активен';
      pillBg = 'rgba(76,201,125,0.14)';
      pillColor = '#7EE2A8';
      pillDot = '#4CC97D';
    } else if (data && enabled === false) {
      pillText = 'Обход выключен';
      pillDot = '#8A8A8A';
    } else if (data) {
      pillText = 'Обход: неизвестно';
    }
    if (state.ui.pillText) {
      setText(state.ui.pillText, pillText);
    }
    if (state.ui.pill) {
      state.ui.pill.style.setProperty('background', pillBg, 'important');
      state.ui.pill.style.setProperty('color', pillColor, 'important');
    }
    if (state.ui.pillDot) {
      state.ui.pillDot.style.setProperty('background', pillDot, 'important');
    }

    setText(
      state.ui.vpn.value,
      !data ? 'нет данных' : enabled === true ? 'включён' : enabled === false ? 'выключен' : 'неизвестно'
    );
    if (state.ui.vpn.dot) {
      state.ui.vpn.dot.style.setProperty(
        'background',
        enabled === true ? '#4CC97D' : enabled === false ? '#777777' : C_WARNING,
        'important'
      );
    }
    state.ui.vpn.value.style.setProperty('color', C_TEXT, 'important');

    setText(state.ui.port.value, data && data.port ? data.port : '-');
    state.ui.port.value.style.setProperty('color', C_TEXT, 'important');

    var accountText = 'нет данных';
    if (data) {
      if (logged === true) {
        accountText = data.account || 'вход выполнен';
      } else if (logged === false) {
        accountText = 'Гость';
      } else {
        accountText = 'неизвестно';
      }
    }
    setText(state.ui.account.value, accountText);
    state.ui.account.value.title = data && data.account ? data.account : '';
    state.ui.account.value.style.setProperty(
      'color',
      logged === true ? C_TEXT : '#C9C9C9',
      'important'
    );
    state.ui.account.value.style.setProperty(
      'font-weight',
      logged === true ? '600' : '500',
      'important'
    );

    renderBadges(data);
  }

  function refreshStatus() {
    var raw = null;
    try {
      if (typeof bridge.hello === 'function') {
        raw = bridge.hello();
      } else {
        var result = invoke('status', {});
        raw = result.ok ? result.res : null;
      }
    } catch (error) {
      logError('hello', error);
      raw = null;
    }
    renderStatus(parseStatus(raw));
  }

  function sameAsCurrent(videoId) {
    if (!videoId) {
      return !state.ctx || !state.ctx.videoId;
    }
    return !!(state.ctx && state.ctx.videoId === videoId);
  }

  function updateBgButton() {
    if (!state.ui || !state.ui.bgBtn) {
      return;
    }
    var player = state.player;
    var pending = state.bgPending && sameAsCurrent(state.bgVideoId);
    var active = !!(player && player.playing && player.videoId && sameAsCurrent(player.videoId));
    var bg = state.ui.bgBtn;
    var icon = state.ui.bgIcon;
    var label = state.ui.bgText;
    var mode = state.ui.bgMode;
    var fallback = mode === 'fallback';
    var overlay = mode === 'overlay';
    var pill = fallback || overlay;
    var baseBg = overlay ? 'rgba(0,0,0,0.62)' : fallback ? 'rgba(0,0,0,0.55)' : 'transparent';
    var pendingBg = pill ? 'rgba(62,166,255,0.88)' : 'rgba(62,166,255,0.34)';
    var activeBg = pill ? 'rgba(220,0,0,0.82)' : 'rgba(255,0,0,0.30)';

    bg.style.setProperty(
      'background',
      pending ? pendingBg : active ? activeBg : baseBg,
      'important'
    );
    bg.style.setProperty(
      'border',
      pill ? (overlay ? '1px solid rgba(255,255,255,0.22)' : '1px solid rgba(255,255,255,0.2)') : '0',
      'important'
    );
    bg.style.setProperty('border-radius', pill ? '18px' : '8px', 'important');
    bg.style.setProperty('color', '#ffffff', 'important');
    if (overlay) {
      bg.style.setProperty('padding', state.wide ? '0 14px 0 11px' : '0 12px 0 9px', 'important');
      bg.style.setProperty('gap', state.wide ? '5px' : '4px', 'important');
      bg.style.setProperty('box-shadow', '0 1px 4px rgba(0,0,0,0.35)', 'important');
    } else {
      bg.style.removeProperty('padding');
      bg.style.removeProperty('gap');
      bg.style.removeProperty('box-shadow');
    }
    bg.title = pending ? 'Готовим поток…' : active ? 'Играет в фоне' : 'Играть в фоне';
    bg.setAttribute('aria-label', bg.title);
    if (pending) {
      bg.setAttribute('aria-busy', 'true');
    } else {
      bg.removeAttribute('aria-busy');
    }

    if (label) {
      label.textContent = pending ? '…' : 'Фон';
      label.style.setProperty('font-size', pending ? '15px' : (state.wide ? '14px' : '12px'), 'important');
      label.style.setProperty('display', 'inline', 'important');
    }
    if (icon) {
      icon.style.setProperty('display', pending ? 'none' : 'block', 'important');
    }
  }

  function updatePlayerUi() {
    if (!state.ui) {
      return;
    }
    updateBgButton();
    if (!state.ui.playerRow) {
      return;
    }
    var player = state.player;
    var text = 'Выключен';
    var dot = 'transparent';
    var color = '#C9C9C9';
    if (player && player.state === 'error') {
      text = 'Ошибка';
      dot = C_ERROR;
      color = C_TEXT;
    } else if (player && player.state === 'resolving') {
      text = 'Готовим…';
      dot = C_WARNING;
      color = C_TEXT;
    } else if (player && player.playing) {
      text = 'Играет';
      dot = '#4CC97D';
      color = C_TEXT;
    } else if (player && player.videoId) {
      text = 'Пауза';
      dot = '#777777';
    }
    setText(state.ui.playerValue, text);
    state.ui.playerRow.title = player && player.title ? player.title : '';
    state.ui.playerRow.setAttribute('aria-label', 'Фон: ' + text);
    if (state.ui.playerDot) {
      state.ui.playerDot.style.setProperty('background', dot, 'important');
    }
    state.ui.playerValue.style.setProperty('color', color, 'important');
  }

  // Updates the sheet's context block («Отложить» / «Скачать»): visible only
  // on a video page (state.ctx.videoId), reflects isDeferred/isDownloaded and
  // the local download progress/state for the current video.
  function applyCapsuleFlags() {
    if (!state.ui) {
      return;
    }
    var ctx = state.ctx || getContext();
    var onVideo = !!(ctx && ctx.videoId);
    if (state.ui.ctxBlock) {
      state.ui.ctxBlock.style.setProperty('display', onVideo ? 'flex' : 'none', 'important');
    }

    var deferred = state.deferredCurrent === true;
    if (state.ui.ctxDefer) {
      setText(state.ui.ctxDeferText, deferred ? 'В отложенных' : 'Отложить');
      var dTitle = deferred ? 'Уже в отложенных' : 'Отложить на потом';
      state.ui.ctxDefer.title = dTitle;
      state.ui.ctxDefer.setAttribute('aria-label', dTitle);
      state.ui.ctxDefer.style.setProperty('color', deferred ? '#7EE2A8' : C_TEXT, 'important');
      state.ui.ctxDefer.style.setProperty(
        'background',
        deferred ? 'rgba(76,201,125,0.14)' : '#272727',
        'important'
      );
      setIconPath(state.ui.ctxDeferIcon, deferred ? BOOKMARK_PATH : BOOKMARK_ADD_PATH);
    }

    if (state.ui.ctxDownload) {
      var id = onVideo ? ctx.videoId : '';
      var downloaded = state.downloadedCurrent === true;
      var here = !!id && state.dlVideoId === id;
      var pendingHere = here && state.dlActive;
      var errorHere = here && !state.dlActive && !!state.dlError && !downloaded;
      var dText;
      var dColor;
      var dBg;
      var dTitle2;
      if (downloaded) {
        dText = 'Скачано';
        dColor = '#7EE2A8';
        dBg = 'rgba(76,201,125,0.14)';
        dTitle2 = 'Есть в загрузках';
      } else if (pendingHere) {
        dText = state.dlProgress !== null && state.dlProgress >= 0
          ? 'Скачивается ' + Math.round(state.dlProgress) + '%'
          : 'Скачивается…';
        dColor = '#3ea6ff';
        dBg = 'rgba(62,166,255,0.16)';
        dTitle2 = 'Скачивание идёт';
      } else if (errorHere) {
        dText = 'Ошибка загрузки';
        dColor = '#FF7A8E';
        dBg = 'rgba(255,0,51,0.12)';
        dTitle2 = 'Ошибка загрузки: ' + clip(state.dlError, 80);
      } else {
        dText = 'Скачать';
        dColor = C_TEXT;
        dBg = '#272727';
        dTitle2 = 'Скачать';
      }
      setText(state.ui.ctxDownloadText, dText);
      state.ui.ctxDownload.title = dTitle2;
      state.ui.ctxDownload.setAttribute('aria-label', dText);
      state.ui.ctxDownload.style.setProperty('color', dColor, 'important');
      state.ui.ctxDownload.style.setProperty('background', dBg, 'important');
      setIconPath(state.ui.ctxDownloadIcon, DOWNLOAD_PATH);
    }
  }

  function clearDownloadState() {
    state.dlVideoId = '';
    state.dlActive = false;
    state.dlProgress = null;
    state.dlError = '';
    state.dlStartedAt = 0;
    state.dlCheckedAt = 0;
  }

  function nowMs() {
    return new Date().getTime();
  }

  // While the sheet is open and a download started from it is still running,
  // re-check isDownloaded (throttled) so the context button switches to
  // «Скачано» once the native queue saves the file. Stops when the sheet is
  // closed or after DOWNLOAD_STALE_MS.
  function pollDownloadState() {
    var ctx = state.ctx;
    if (!state.panelOpen || !ctx || !ctx.videoId || !state.dlActive ||
        state.dlVideoId !== ctx.videoId) {
      return;
    }
    var now = nowMs();
    if (state.dlStartedAt && now - state.dlStartedAt > DOWNLOAD_STALE_MS) {
      return;
    }
    if (state.dlCheckedAt && now - state.dlCheckedAt < DOWNLOAD_POLL_MS) {
      return;
    }
    state.dlCheckedAt = now;
    var downloaded = queryFlag('isDownloaded', ctx.videoId);
    if (downloaded === true) {
      state.downloadedCurrent = true;
      state.flagsVideoId = ctx.videoId;
      state.dlActive = false;
      state.dlProgress = 100;
      state.dlError = '';
      var doneFlags = state.cardFlags[ctx.videoId] || (state.cardFlags[ctx.videoId] = {});
      doneFlags.downloaded = true;
      doneFlags.dlActive = false;
      doneFlags.dlProgress = 100;
      doneFlags.dlError = '';
      delete state.cardDownloadActive[ctx.videoId];
      updateThumbVisualsFor(ctx.videoId);
      applyCapsuleFlags();
    }
  }

  function refreshCurrentFlags(videoId) {
    if (!videoId) {
      return;
    }
    state.flagsVideoId = videoId;
    var deferred = queryFlag('isDeferred', videoId);
    var downloaded = queryFlag('isDownloaded', videoId);
    if (deferred !== null) {
      state.deferredCurrent = deferred;
    }
    if (downloaded !== null) {
      state.downloadedCurrent = downloaded;
      if (downloaded === true && state.dlVideoId === videoId) {
        state.dlActive = false;
        state.dlProgress = 100;
        state.dlError = '';
      }
    }
    var flags = state.cardFlags[videoId] || (state.cardFlags[videoId] = {});
    if (deferred !== null) {
      flags.deferred = deferred;
    }
    if (downloaded !== null) {
      flags.downloaded = downloaded;
      if (downloaded === true) {
        flags.dlActive = false;
        flags.dlProgress = 100;
        flags.dlError = '';
        delete state.cardDownloadActive[videoId];
      }
    }
    state.cardQueried[videoId] = 1;
    updateThumbVisualsFor(videoId);
    if (state.ctx && state.ctx.videoId === videoId) {
      applyCapsuleFlags();
    }
  }

  function logWarn(message) {
    try {
      if (typeof bridge.log === 'function') {
        bridge.log('warn', String(message).slice(0, 200));
      }
    } catch (ignored) {
      // Logging must never break the page.
    }
  }

  function clearBgTimer() {
    if (state.bgTimer) {
      window.clearTimeout(state.bgTimer);
      state.bgTimer = 0;
    }
  }

  function armBgTimer(delay) {
    clearBgTimer();
    state.bgTimer = window.setTimeout(function () {
      state.bgTimer = 0;
      if (!state.bgPending) {
        return;
      }
      state.bgPending = false;
      state.bgVideoId = '';
      updateBgButton();
      showToast('Фон: не удалось запустить', true, 5000);
      logWarn('inject:background: таймаут');
    }, delay || BG_TIMEOUT);
  }

  function finishBackground(ok, error) {
    if (!state.bgPending) {
      return;
    }
    state.bgPending = false;
    state.bgVideoId = '';
    clearBgTimer();
    updateBgButton();
    if (ok) {
      showToast('Играет в фоне', false, 2400);
    } else {
      var detail = error ? clip(error, 80) : '';
      showToast(detail ? 'Фон: ' + detail : 'Фон: не удалось', true, 5000);
    }
  }

  // Drops the «Фон» waiting state and the background highlight. Used when the
  // native side returns playback to the page video (__ytuResumeFromBackground).
  function resetBackgroundAfterResume() {
    clearBgTimer();
    state.bgPending = false;
    state.bgVideoId = '';
    state.hiddenBgSent = false;
    state.player = null;
    updatePlayerUi();
  }

  function findPlayingVideo() {
    var videos = null;
    try {
      videos = document.querySelectorAll('video');
    } catch (ignored) {
      return null;
    }
    if (!videos || !videos.length) {
      return null;
    }
    for (var i = 0; i < videos.length; i++) {
      var video = videos[i];
      if (!video) {
        continue;
      }
      var time = Number(video.currentTime) || 0;
      if (!video.paused && !video.ended && time > 0) {
        return video;
      }
    }
    return null;
  }

  // Auto «Фон» when the page is hidden (screen off, Home, app switch, or
  // native onStop -> window.__ytuOnHidden). Idempotent within one hiding.
  function maybeAutoBackground() {
    if (!state.started || state.hiddenBgSent) {
      return false;
    }
    var ctx = state.ctx;
    if (!ctx || !ctx.videoId) {
      return false;
    }
    var path = String(window.location.pathname || '');
    var videoPage = path === '/watch' || path === '/watch/' ||
      /^\/shorts\//.test(path) || /^\/live\//.test(path);
    if (!videoPage) {
      return false;
    }
    // Refresh from the live URL: a stale context or /embed must not trigger.
    var fresh = getContext();
    if (!fresh.videoId) {
      return false;
    }
    if (fresh.videoId !== ctx.videoId) {
      state.ctx = fresh;
      ctx = fresh;
    }
    var video = findPlayingVideo();
    if (!video) {
      return false;
    }
    // Manual or auto launch is already in flight.
    if (state.bgPending) {
      return false;
    }
    // Native player already plays this exact video in background.
    var player = state.player;
    if (player && player.videoId === ctx.videoId &&
        (player.playing || player.state === 'resolving')) {
      return false;
    }

    var payload = {
      videoId: ctx.videoId,
      title: pageTitle(),
      channel: pageChannel(),
      positionMs: Math.max(0, Math.round((Number(video.currentTime) || 0) * 1000)),
      auto: true
    };

    // Latch before the sync bridge call: a second trigger during the same
    // hiding (visibilitychange + pagehide + __ytuOnHidden) is a no-op.
    state.hiddenBgSent = true;
    state.bgPending = true;
    state.bgVideoId = ctx.videoId;
    armBgTimer(BG_TIMEOUT);
    updateBgButton();

    var result = invoke('background', payload);
    if (!result.ok) {
      state.bgPending = false;
      state.bgVideoId = '';
      clearBgTimer();
      updateBgButton();
      // The page is hidden here, so a toast would not be seen: log only.
      logWarn('inject:auto-bg: ' + clip(result.error || 'bridge error', 120));
      return false;
    }
    // Same wait-for-event flow as the manual button; toast only if visible.
    if (!document.hidden) {
      showToast('Готовим поток…', false, 3000);
    }
    return true;
  }

  function requestBackground() {
    var payload = currentPayload();
    if (!payload) {
      showToast('Не удалось определить видео', true);
      logWarn('inject:background: videoId не определён');
      return;
    }
    // Double tap protection: the same video is being resolved already.
    if (state.bgPending && state.bgVideoId === payload.videoId) {
      return;
    }
    state.bgPending = true;
    state.bgVideoId = payload.videoId;
    armBgTimer(BG_TIMEOUT);
    updateBgButton();

    var result = invoke('background', payload);
    if (!result.ok) {
      var detail = result.error ? clip(result.error, 80) : '';
      state.bgPending = false;
      state.bgVideoId = '';
      clearBgTimer();
      updateBgButton();
      showToast(detail ? 'Фон: ' + detail : 'Фон: не удалось', true, 5000);
      return;
    }
    // The bridge only accepted the command; "ready" arrives with a player event.
    showToast('Готовим поток…', false, 3000);
  }

  // Video actions triggered from the embedded player button («Фон») and from
  // the sheet's context block («Отложить» / «Скачать»).
  function handleVideoAction(action) {
    if (action === 'background') {
      requestBackground();
      return;
    }

    var payload = currentPayload();
    if (!payload) {
      return;
    }

    if (action === 'defer') {
      if (state.deferredCurrent === true) {
        showToast('Уже в отложенных');
        return;
      }
      var result = invoke('defer', payload);
      if (!result.ok) {
        var known = queryFlag('isDeferred', payload.videoId);
        if (known === true) {
          state.deferredCurrent = true;
          state.flagsVideoId = payload.videoId;
          var deferredFlags = state.cardFlags[payload.videoId] || (state.cardFlags[payload.videoId] = {});
          deferredFlags.deferred = true;
          updateThumbVisualsFor(payload.videoId);
          applyCapsuleFlags();
          showToast('Уже в отложенных');
        } else {
          showActionError(result);
        }
        return;
      }
      state.deferredCurrent = true;
      state.flagsVideoId = payload.videoId;
      var okFlags = state.cardFlags[payload.videoId] || (state.cardFlags[payload.videoId] = {});
      okFlags.deferred = true;
      updateThumbVisualsFor(payload.videoId);
      applyCapsuleFlags();
      showToast('Добавлено в отложенные');
      return;
    }

    if (action === 'download') {
      runAction('download', payload, 'Скачивание начато', function () {
        state.dlVideoId = payload.videoId;
        state.dlActive = true;
        state.dlProgress = null;
        state.dlError = '';
        state.dlStartedAt = nowMs();
        state.dlCheckedAt = 0;
        state.downloadedCurrent = false;
        if (state.ctx && state.ctx.videoId === payload.videoId) {
          state.flagsVideoId = payload.videoId;
        }
        var dlFlags = state.cardFlags[payload.videoId] || (state.cardFlags[payload.videoId] = {});
        dlFlags.downloaded = false;
        dlFlags.dlActive = true;
        dlFlags.dlProgress = null;
        dlFlags.dlError = '';
        dlFlags.dlStartedAt = state.dlStartedAt;
        state.cardDownloadActive[payload.videoId] = { startedAt: state.dlStartedAt, lastCheck: state.dlStartedAt };
        updateThumbVisualsFor(payload.videoId);
        applyCapsuleFlags();
      });
    }
  }

  function openPanel() {
    if (!ensureUi() || !state.ui || !state.ui.panel) {
      return;
    }
    state.lastFocus = document.activeElement;
    state.panelOpen = true;
    state.ui.panel.style.setProperty('display', 'flex', 'important');
    state.ui.panel.setAttribute('aria-hidden', 'false');
    var ctx = state.ctx || getContext();
    if (ctx.videoId) {
      refreshCurrentFlags(ctx.videoId);
    }
    refreshStatus();
    refreshPlayerState();
    updatePlayerUi();
    applyCapsuleFlags();
    try {
      state.ui.closeBtn.focus({ preventScroll: true });
    } catch (ignored) {
      try {
        state.ui.closeBtn.focus();
      } catch (ignoredToo) {
        // Focus is a nicety, not a requirement.
      }
    }
  }

  function closePanel() {
    if (!state.panelOpen || !state.ui || !state.ui.panel) {
      return;
    }
    state.panelOpen = false;
    state.ui.panel.style.setProperty('display', 'none', 'important');
    state.ui.panel.setAttribute('aria-hidden', 'true');
    var previous = state.lastFocus;
    state.lastFocus = null;
    if (previous && previous.focus) {
      try {
        previous.focus({ preventScroll: true });
      } catch (ignored) {
        // Ignore detached or hidden elements.
      }
    }
  }

  function showToast(text, isError, duration) {
    if (!state.ui || !state.ui.toast) {
      return;
    }
    var toast = state.ui.toast;
    toast.textContent = clip(text, 110);
    toast.style.setProperty('color', isError ? '#f3c9c9' : C_TEXT, 'important');
    toast.style.setProperty('border-color', isError ? 'rgba(201,106,106,0.75)' : C_DIVIDER, 'important');
    toast.style.setProperty(
      'bottom',
      state.ctx && state.ctx.isVideo ? '124px' : '118px',
      'important'
    );
    toast.style.setProperty('display', '-webkit-box', 'important');
    if (state.toastTimer) {
      window.clearTimeout(state.toastTimer);
    }
    state.toastTimer = window.setTimeout(function () {
      state.toastTimer = 0;
      if (state.ui && state.ui.toast) {
        state.ui.toast.style.setProperty('display', 'none', 'important');
      }
    }, duration || (isError ? 4000 : 2200));
  }

  function hideToast() {
    if (state.toastTimer) {
      window.clearTimeout(state.toastTimer);
      state.toastTimer = 0;
    }
    if (state.ui && state.ui.toast) {
      state.ui.toast.style.setProperty('display', 'none', 'important');
    }
  }

  // ---------------------------------------------------------------------
  // Page listeners, SPA tracking, fullscreen.
  // ---------------------------------------------------------------------

  function isFullscreen() {
    try {
      if (document.fullscreenElement || document.webkitFullscreenElement ||
          document.webkitCurrentFullScreenElement) {
        return true;
      }
      var names = ['ytp-fullscreen', 'ytm-fullscreen'];
      for (var i = 0; i < names.length; i++) {
        if (document.documentElement && document.documentElement.classList &&
            document.documentElement.classList.contains(names[i])) {
          return true;
        }
        if (document.body && document.body.classList &&
            document.body.classList.contains(names[i])) {
          return true;
        }
      }
    } catch (ignored) {
      return false;
    }
    return false;
  }

  function render() {
    if (!state.started) {
      return;
    }
    state.cardsDirty = true;
    var ctx = getContext();
    state.ctx = ctx;
    var fullscreen = isFullscreen();
    if (fullscreen && !state.fullscreen && state.panelOpen) {
      closePanel();
    }
    state.fullscreen = fullscreen;

    if (!ctx.videoId) {
      if (state.flagsVideoId) {
        state.flagsVideoId = '';
        state.deferredCurrent = null;
        state.downloadedCurrent = null;
      }
      if (state.dlVideoId) {
        clearDownloadState();
      }
    } else {
      if (ctx.videoId !== state.flagsVideoId) {
        state.deferredCurrent = null;
        state.downloadedCurrent = null;
      }
      if (state.dlVideoId && state.dlVideoId !== ctx.videoId) {
        clearDownloadState();
      }
    }

    if (!state.ui) {
      return;
    }
    if (fullscreen && state.ui.toast) {
      state.ui.toast.style.setProperty('display', 'none', 'important');
    }
    applyCapsuleFlags();
    updateBgButton();
    ensureEmbedded();
  }

  function maybeWarm(ctx) {
    if (!ctx || !ctx.videoId || state.warmed['v:' + ctx.videoId]) {
      return;
    }
    var path = String(window.location.pathname || '');
    var warmPage = path === '/watch' || path === '/watch/' ||
      /^\/shorts\//.test(path) || /^\/live\//.test(path);
    if (!warmPage) {
      return;
    }
    state.warmed['v:' + ctx.videoId] = 1;
    state.warmedOrder.push(ctx.videoId);
    while (state.warmedOrder.length > WARM_LIMIT) {
      var oldest = state.warmedOrder.shift();
      delete state.warmed['v:' + oldest];
    }
    // Quality is chosen natively (the same setting as for «Фон»).
    invoke('warm', { videoId: ctx.videoId });
  }

  function onUrlChanged(force) {
    if (!state.started) {
      return false;
    }
    var url = String(window.location.href || '');
    if (!force && url === state.url) {
      return false;
    }

    state.url = url;
    try {
      if (typeof bridge.onUrlChanged === 'function') {
        bridge.onUrlChanged(url);
      }
    } catch (error) {
      logError('onUrlChanged', error);
    }

    if (state.panelOpen) {
      closePanel();
    }
    hideToast();

    var ctx = getContext();
    state.ctx = ctx;
    if (!ctx.videoId || ctx.videoId !== state.flagsVideoId) {
      state.deferredCurrent = null;
      state.downloadedCurrent = null;
      if (!ctx.videoId) {
        state.flagsVideoId = '';
      }
      if (state.dlVideoId && state.dlVideoId !== ctx.videoId) {
        clearDownloadState();
      }
      applyCapsuleFlags();
    }

    render();

    if (ctx.videoId && ctx.videoId !== state.flagsVideoId) {
      refreshCurrentFlags(ctx.videoId);
    }
    maybeWarm(ctx);
    return true;
  }

  function bgEventMatches(videoId) {
    if (!state.bgPending) {
      return false;
    }
    if (!videoId || !state.bgVideoId) {
      return true;
    }
    return videoId === state.bgVideoId;
  }

  // Optional native download events (not sent by the current WebBridge, but
  // tolerated if the native layer starts pushing them): {type:'download',
  // videoId, state:'running'|'done'|'error'|'failed', progress|percent, error}.
  // Returns true when the payload was a download event (not a player event).
  function applyDownloadEvent(data) {
    if (!data || typeof data !== 'object') {
      return false;
    }
    var type = typeof data.type === 'string' ? data.type.toLowerCase() : '';
    if (type.indexOf('download') === -1) {
      return false;
    }
    var id = typeof data.videoId === 'string' ? data.videoId : '';
    if (!id) {
      return true;
    }
    var ctx = state.ctx || getContext();
    var isCurrent = !!(ctx.videoId && ctx.videoId === id);
    var stateName = String(data.state || data.status || '').toLowerCase();
    var error = '';
    if (typeof data.error === 'string') {
      error = data.error;
    } else if (data.error && typeof data.error === 'object') {
      error = String(data.error.message || data.error.text || '');
    }
    var failed = stateName === 'error' || stateName === 'failed' || !!error;
    var done = stateName === 'done' || stateName === 'completed' ||
      stateName === 'ready' || stateName === 'finished' || data.done === true;
    var progressValue = null;
    if (!failed && !done) {
      var raw = data.progress;
      if (raw === undefined || raw === null) {
        raw = data.percent !== undefined ? data.percent : data.progressPercent;
      }
      if (typeof raw === 'string') {
        raw = parseFloat(raw);
      }
      if (typeof raw === 'number' && isFinite(raw)) {
        var progress = raw;
        if (progress > 0 && progress <= 1 && data.percent === undefined &&
            data.progressPercent === undefined) {
          progress = progress * 100;
        }
        if (progress >= 0 && progress <= 100) {
          progressValue = progress;
        }
      }
    }
    // Per-video card state (works for any card in the feed, not only the
    // watch-page video).
    var flags = state.cardFlags[id] || (state.cardFlags[id] = {});
    if (failed) {
      flags.dlActive = false;
      flags.dlError = error || 'ошибка';
      delete state.cardDownloadActive[id];
    } else if (done) {
      flags.dlActive = false;
      flags.dlProgress = 100;
      flags.dlError = '';
      flags.downloaded = true;
      delete state.cardDownloadActive[id];
    } else {
      flags.dlActive = true;
      flags.dlError = '';
      if (!flags.dlStartedAt) {
        flags.dlStartedAt = nowMs();
      }
      if (progressValue !== null) {
        flags.dlProgress = progressValue;
      }
      if (state.cardDownloadActive[id]) {
        state.cardDownloadActive[id] = { startedAt: flags.dlStartedAt, lastCheck: nowMs() };
      }
    }
    updateThumbVisualsFor(id);

    if (!isCurrent) {
      return true;
    }
    if (state.dlVideoId && state.dlVideoId !== id) {
      clearDownloadState();
    }
    state.dlVideoId = id;
    if (failed) {
      state.dlActive = false;
      state.dlError = error || 'ошибка';
    } else if (done) {
      state.dlActive = false;
      state.dlProgress = 100;
      state.dlError = '';
      state.downloadedCurrent = true;
      state.flagsVideoId = id;
    } else {
      state.dlActive = true;
      state.dlError = '';
      if (!state.dlStartedAt) {
        state.dlStartedAt = nowMs();
      }
      if (progressValue !== null) {
        state.dlProgress = progressValue;
      }
    }
    applyCapsuleFlags();
    return true;
  }

  function applyPlayerState(data) {
    if (!data || typeof data !== 'object') {
      return;
    }
    if (applyDownloadEvent(data)) {
      return;
    }
    if (data.type && data.type !== 'player') {
      return;
    }
    if (data.ok === false) {
      return;
    }
    var isPlayerShape = data.type === 'player' ||
      typeof data.playing === 'boolean' ||
      data.state !== undefined ||
      data.positionMs !== undefined ||
      data.durationMs !== undefined;
    if (!isPlayerShape) {
      return;
    }
    var stateName = typeof data.state === 'string' ? data.state : '';
    var error = '';
    if (typeof data.error === 'string') {
      error = data.error;
    } else if (data.error && typeof data.error === 'object') {
      error = String(data.error.message || data.error.text || '');
    }

    state.player = {
      playing: !!data.playing,
      videoId: typeof data.videoId === 'string' ? data.videoId : '',
      title: typeof data.title === 'string' ? data.title : '',
      positionMs: Number(data.positionMs) || 0,
      durationMs: Number(data.durationMs) || 0,
      state: stateName,
      error: error
    };

    if (bgEventMatches(state.player.videoId)) {
      if (stateName === 'resolving') {
        armBgTimer(BG_TIMEOUT_RESOLVING);
      } else if (stateName === 'ready') {
        finishBackground(true, '');
      } else if (stateName === 'error') {
        finishBackground(false, error);
      }
    }
    updatePlayerUi();
  }

  function refreshPlayerState() {
    var result = invoke('playerState', {});
    if (result.ok) {
      applyPlayerState(result.res);
    }
  }

  function onNativeEvent(payload) {
    safe(function () {
      var data = parseJson(payload);
      if (Array.isArray(data)) {
        for (var i = 0; i < data.length; i++) {
          applyPlayerState(data[i]);
        }
        return;
      }
      applyPlayerState(data);
    });
  }

  function isPanelButton(node) {
    if (!node || node.disabled || node.hidden) {
      return false;
    }
    if (node.getAttribute('aria-hidden') === 'true' || node.tabIndex < 0) {
      return false;
    }
    // Walk up to the overlay: buttons inside a hidden block (e.g. #ytu-ctx on
    // a non-video page) must be skipped even if their own display is not none.
    var current = node;
    while (current && current.nodeType === 1) {
      var style = styleOf(current);
      if (style && (style.display === 'none' || style.visibility === 'hidden')) {
        return false;
      }
      if (state.ui && current === state.ui.panel) {
        break;
      }
      current = current.parentNode;
    }
    return true;
  }

  function panelButtons() {
    var list = [];
    if (!state.ui || !state.ui.panel) {
      return list;
    }
    var nodes = state.ui.panel.querySelectorAll('button');
    for (var i = 0; i < nodes.length; i++) {
      if (isPanelButton(nodes[i])) {
        list.push(nodes[i]);
      }
    }
    return list;
  }

  // D-pad / TV: arrows move through panel buttons in a loop, Home/End jump.
  // Enter/Space are left to the browser (native button click, no double fire).
  function movePanelFocus(event) {
    var key = event.key || '';
    var code = event.keyCode || 0;
    var forward = key === 'ArrowDown' || key === 'ArrowRight' || code === 40 || code === 39;
    var backward = key === 'ArrowUp' || key === 'ArrowLeft' || code === 38 || code === 37;
    var home = key === 'Home' || code === 36;
    var end = key === 'End' || code === 35;
    if (!forward && !backward && !home && !end) {
      return false;
    }
    var list = panelButtons();
    if (!list.length) {
      return false;
    }
    event.preventDefault();
    event.stopPropagation();
    if (event.stopImmediatePropagation) {
      event.stopImmediatePropagation();
    }
    var current = list.indexOf(document.activeElement);
    var next;
    if (home) {
      next = 0;
    } else if (end) {
      next = list.length - 1;
    } else if (forward) {
      next = current < 0 ? 0 : (current + 1) % list.length;
    } else {
      next = current < 0 ? list.length - 1 : (current - 1 + list.length) % list.length;
    }
    try {
      list[next].focus();
    } catch (ignored) {
      // Focus is a nicety, not a requirement.
    }
    return true;
  }

  function onKeyDown(event) {
    if (!state.panelOpen) {
      return;
    }
    if (event.key === 'Escape' || event.keyCode === 27) {
      event.preventDefault();
      event.stopPropagation();
      closePanel();
      return;
    }
    movePanelFocus(event);
  }

  function onVisibility() {
    if (document.hidden) {
      stopTicker();
      safe(maybeAutoBackground);
      return;
    }
    startTicker();
    // Back in foreground: a later hide may auto-start «Фон» again.
    state.hiddenBgSent = false;
    if (state.bgPending) {
      armBgTimer(BG_TIMEOUT_RESOLVING);
    }
    if (state.panelOpen) {
      refreshStatus();
    }
    if (state.ctx && state.ctx.videoId) {
      refreshCurrentFlags(state.ctx.videoId);
    }
    // Флаги карточек могли устареть (удаление/ошибка загрузки в библиотеке).
    safe(revalidateCardFlags);
    refreshPlayerState();
  }

  function onPageHide() {
    stopTicker();
    safe(maybeAutoBackground);
  }

  function onNavSignal() {
    safe(function () {
      onUrlChanged(false);
      ensureEmbedded();
    });
  }

  function onFullscreenChange() {
    safe(render);
  }

  function patchHistory() {
    if (!window.history || window.__ytuHistoryPatched) {
      return;
    }
    window.__ytuHistoryPatched = true;

    var names = ['pushState', 'replaceState'];
    for (var i = 0; i < names.length; i++) {
      (function (name) {
        var original = window.history[name];
        if (typeof original !== 'function' || original.__ytuWrapped) {
          return;
        }
        var wrapped = function () {
          var result = original.apply(this, arguments);
          window.setTimeout(function () {
            safe(function () {
              onUrlChanged(false);
            });
          }, 0);
          return result;
        };
        wrapped.__ytuWrapped = true;
        window.history[name] = wrapped;
      })(names[i]);
    }
  }

  function isOursNode(node) {
    var current = node;
    while (current) {
      if (current.nodeType === 1) {
        if (current.id === ROOT_ID) {
          return true;
        }
        if (current.getAttribute && current.getAttribute('data-ytu-ui') === '1') {
          return true;
        }
      }
      if (current === document.body) {
        return false;
      }
      current = current.parentNode;
    }
    return false;
  }

  function handleMutations(records) {
    for (var i = 0; i < records.length; i++) {
      var record = records[i];
      if (isOursNode(record.target)) {
        continue;
      }
      if (record.type === 'attributes') {
        if (record.attributeName === 'href') {
          scheduleScan();
          return;
        }
        continue;
      }
      if (record.type === 'childList') {
        var nodes = record.addedNodes;
        if (!nodes || nodes.length === 0) {
          continue;
        }
        var allOurs = true;
        for (var j = 0; j < nodes.length; j++) {
          if (!isOursNode(nodes[j])) {
            allOurs = false;
            break;
          }
        }
        if (allOurs) {
          continue;
        }
        scheduleScan();
        return;
      }
    }
  }

  function scheduleScan() {
    if (state.domTimer) {
      return;
    }
    state.domTimer = window.setTimeout(function () {
      state.domTimer = 0;
      safe(function () {
        render();
      });
    }, SCAN_DELAY);
  }

  function startObserver() {
    if (state.observer || !window.MutationObserver || !document.body) {
      return;
    }
    state.observer = new MutationObserver(function (records) {
      safe(function () {
        handleMutations(records);
      });
    });
    state.observer.observe(document.body, {
      childList: true,
      subtree: true,
      attributes: true,
      attributeFilter: ['href']
    });
  }

  function startTicker() {
    if (state.interval || !state.started) {
      return;
    }
    state.interval = window.setInterval(function () {
      safe(tick);
    }, 700);
  }

  function stopTicker() {
    if (state.interval) {
      window.clearInterval(state.interval);
      state.interval = 0;
    }
  }

  function tick() {
    // В фоне/при выключенном экране интервал останавливается в
    // onVisibility/onPageHide и снова запускается при возврате на страницу.
    if (!state.started) {
      return;
    }
    onUrlChanged(false);
    if (isCompact() !== state.compact || isWide() !== state.wide) {
      applyLayout();
    }
    var fullscreen = isFullscreen();
    if (fullscreen !== state.fullscreen) {
      render();
    }
    if (state.ui && state.ui.root && !state.ui.root.isConnected && document.body) {
      cleanupEmbedded();
      state.ui = null;
      buildUi();
      render();
    }
    safe(pollDownloadState);
    safe(pollCardDownloads);
    if (!state.cardsDirty && nowMs() - state.lastCardScan > 3000) {
      // Safety net for SPA re-renders that do not produce observed mutations.
      state.cardsDirty = true;
    }
    safe(ensureEmbedded);
  }

  function addPageListeners() {
    document.addEventListener('keydown', onKeyDown, true);
    document.addEventListener('fullscreenchange', onFullscreenChange, false);
    document.addEventListener('webkitfullscreenchange', onFullscreenChange, false);
    document.addEventListener('visibilitychange', onVisibility, false);
    document.addEventListener('yt-navigate-finish', onNavSignal, true);
    document.addEventListener('yt-navigate-start', function () {
      safe(closePanel);
    }, true);
    window.addEventListener('popstate', onNavSignal, false);
    window.addEventListener('hashchange', onNavSignal, false);
    window.addEventListener('pagehide', onPageHide, false);
    window.addEventListener('pageshow', function () {
      if (!document.hidden) {
        startTicker();
      }
    }, false);
  }

  function start() {
    if (state.started) {
      return;
    }
    state.started = true;

    safe(buildUi);
    safe(patchHistory);
    safe(addPageListeners);
    safe(startObserver);

    safe(function () {
      onUrlChanged(true);
    });
    safe(refreshPlayerState);
    safe(ensureEmbedded);

    startTicker();
  }

  function boot() {
    if (document.body) {
      start();
      return;
    }
    if (document.readyState === 'loading') {
      document.addEventListener('DOMContentLoaded', start, { once: true });
    }
    var tries = 0;
    var timer = window.setInterval(function () {
      tries++;
      if (document.body) {
        window.clearInterval(timer);
        start();
      } else if (tries > 100) {
        window.clearInterval(timer);
      }
    }, 100);
  }

  window.YtuNativeEvent = onNativeEvent;
  window.YtuClosePanel = function () {
    if (!state.panelOpen) {
      return false;
    }
    closePanel();
    return true;
  };
  // Native onStop() insurance: some devices do not deliver visibilitychange
  // while the screen is off. Idempotent within one hiding.
  window.__ytuOnHidden = function () {
    var sent = false;
    safe(function () {
      sent = maybeAutoBackground();
    });
    return !!sent;
  };
  // Native -> page: return to the page video after the background player is
  // stopped. positionMs - position to seek to, play === false - do not play.
  // Does not call pageAction('stop'): the native layer stops its player itself
  // if this returns true.
  window.__ytuResumeFromBackground = function (positionMs, play) {
    var ok = false;
    safe(resetBackgroundAfterResume);
    safe(function () {
      var videos = null;
      try {
        videos = document.querySelectorAll('video');
      } catch (ignored) {
        videos = null;
      }
      if (!videos || !videos.length) {
        return;
      }
      var position = Number(positionMs);
      if (!isFinite(position) || position < 0) {
        position = 0;
      }
      var seconds = position / 1000;
      for (var i = 0; i < videos.length; i++) {
        var video = videos[i];
        if (!video) {
          continue;
        }
        var unmuted = false;
        try {
          video.muted = false;
          try {
            video.removeAttribute('muted');
          } catch (ignoredAttr) {
            // Attribute cleanup is best-effort.
          }
          unmuted = video.muted === false;
        } catch (ignoredMute) {
          unmuted = false;
        }
        if (seconds > 0) {
          try {
            video.currentTime = seconds;
          } catch (ignoredSeek) {
            // Seeking is best-effort; keep the unmute result.
          }
        }
        if (play !== false) {
          try {
            var started = video.play();
            if (started && typeof started.catch === 'function') {
              started.catch(function () {});
            }
          } catch (ignoredPlay) {
            // Autoplay can be rejected; the page video stays unmuted.
          }
        }
        if (unmuted) {
          ok = true;
        }
      }
    });
    return ok ? true : false;
  };
  boot();
})();
