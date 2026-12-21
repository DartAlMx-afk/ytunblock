/* YtUnblock in-page settings.
 * Injected with CoreWebView2.AddScriptToExecuteOnDocumentCreatedAsync.
 * Lives in a shadow root so YouTube styles never leak in and ours never leak out.
 */
(() => {
  'use strict';

  // Only the top-level YouTube document gets the settings surface.
  if (window.top !== window || !/(^|\.)youtube\.com$/i.test(location.hostname)) {
    return;
  }

  if (window.__ytunblockInjected) {
    return;
  }
  window.__ytunblockInjected = true;

  const MENU_ID = 'ytub-menu-item';
  const HOST_ID = 'ytub-root';
  const DEFER_ACTION_ID = 'ytub-defer-action';
  const DEFER_GUIDE_ID = 'ytub-deferred-guide';
  const DEFER_MINI_ID = 'ytub-deferred-mini';
  const DL_ACTION_ID = 'ytub-download-action';
  const DL_GUIDE_ID = 'ytub-downloads-guide';
  const DL_MINI_ID = 'ytub-downloads-mini';
  const DL_MENU_ID = 'ytub-quality-menu';
  const CARD_SELECTOR = [
    'ytd-rich-item-renderer',
    'ytd-rich-grid-media',
    'ytd-video-renderer',
    'ytd-compact-video-renderer',
    'ytd-grid-video-renderer',
    'ytd-playlist-video-renderer',
    'ytd-reel-item-renderer',
    'ytd-playlist-panel-video-renderer',
    'yt-lockup-view-model'
  ].join(',');
  const CARD_LINK_SELECTOR = [
    'a#thumbnail[href*="/watch?v="]',
    'a#video-title[href*="/watch?v="]',
    'a#thumbnail[href*="/shorts/"]',
    'a#video-title[href*="/shorts/"]',
    'a#wc-endpoint[href*="/watch?v="]',
    'a[href*="/watch?v="]',
    'a[href*="/shorts/"]'
  ].join(',');
  const CARD_MENU_SELECTOR = 'ytd-menu-popup-renderer, ytd-menu-renderer tp-yt-iron-dropdown';
  const MENU_SELECTORS = [
    'ytd-settings-sidebar-renderer #items',
    'ytd-settings-sidebar-renderer',
    'ytd-multi-page-menu-renderer ytd-multi-page-menu-section-renderer #items',
    'ytd-multi-page-menu-renderer #items',
    'ytd-multi-page-menu-renderer'
  ];
  const ACTION_SELECTORS = [
    'ytd-watch-metadata #top-level-buttons-computed',
    'ytd-watch-metadata ytd-menu-renderer #top-level-buttons-computed',
    '#above-the-fold #top-level-buttons-computed',
    'ytd-watch-metadata #actions-inner',
    'ytd-watch-metadata #actions'
  ];
  const BROWSER_OPTIONS = [
    ['auto', 'Авто (найти, где есть вход)'],
    ['chrome', 'Chrome'],
    ['edge', 'Edge'],
    ['firefox', 'Firefox'],
    ['brave', 'Brave'],
    ['opera', 'Opera'],
    ['yandex', 'Яндекс'],
    ['vivaldi', 'Vivaldi'],
    ['chromium', 'Chromium']
  ];
  const GUIDE_SELECTORS = [
    'ytd-guide-renderer #items',
    'ytd-guide-renderer',
    '#guide-content #items'
  ];

  const state = {
    data: null,
    open: false,
    deferredOpen: false,
    downloadsOpen: false,
    qualityMenuOpen: false,
    menuFound: false,
    deferActionFound: false,
    downloadActionFound: false,
    fallbackEligible: false,
    speedBusy: false,
    lastFocus: null,
    lastToastAt: '',
    lastDeferredEventAt: '',
    undoVideoId: '',
    progressVideo: null,
    progressVideoId: '',
    progressHandler: null,
    progressEndedHandler: null,
    progressSeekingHandler: null,
    progressSeekedHandler: null,
    progressRateHandler: null,
    progressLastTime: NaN,
    progressWatched: 0,
    lastProgressAt: 0,
    sentFinishFor: '',
    emptyPreview: false,
    injectTimer: 0,
    cardTimer: 0,
    cardInstalled: false,
    cardMenuOwner: null,
    callback: null,
    signInPromptOpen: false,
    signInPromptDismissed: false,
    observer: null,
    cardObserver: null
  };

  let host = null;
  let shadow = null;
  let sheet = null;
  let backdrop = null;
  let fallback = null;
  let chip = null;
  let chipText = null;
  let strategySelect = null;
  let browserSelect = null;
  let browserImportButton = null;
  let signInPrompt = null;
  let signInPromptBackdrop = null;
  let signInPromptSelect = null;
  let signInPromptImportButton = null;
  let signInPromptLaterButton = null;
  let signInPromptNeverButton = null;
  let signInPromptCloseButton = null;
  let signInPromptStatus = null;
  let signInPromptBusy = false;
  let signInPromptLastFocus = null;
  let browserImportResetTimer = 0;
  let speedValue = null;
  let speedButton = null;
  let autoQualitySelect = null;
  let autoMaxInput = null;
  let pinsBox = null;
  let toast = null;
  let deferredSheet = null;
  let deferredBackdrop = null;
  let deferredList = null;
  let deferredCountBadge = null;
  let deferredToast = null;
  let deferredToastText = null;
  let deferredToastButton = null;
  let deferredToastItem = null;
  let deferredToastTimer = 0;
  let deferActionButton = null;
  let guideItem = null;
  let downloadActionButton = null;
  let downloadsSheet = null;
  let downloadsBackdrop = null;
  let downloadsList = null;
  let downloadsActiveList = null;
  let downloadsEmptyPreview = false;
  let qualityMenu = null;
  let qualityAnchor = null;
  let qualityOutsideHandler = null;
  const switches = {};

  const SVG_NS = 'http://www.w3.org/2000/svg';
  const GEAR_PATH = 'M19.14 12.94c.04-.3.06-.61.06-.94 0-.32-.02-.64-.07-.94l2.03-1.58a.49.49 0 0 0 .12-.61l-1.92-3.32a.49.49 0 0 0-.59-.22l-2.39.96c-.5-.38-1.03-.7-1.62-.94l-.36-2.54a.484.484 0 0 0-.48-.41h-3.84c-.24 0-.43.17-.47.41l-.36 2.54c-.59.24-1.13.57-1.62.94l-2.39-.96c-.22-.08-.47 0-.59.22L2.74 8.87c-.12.21-.08.47.12.61l2.03 1.58c-.05.3-.09.63-.09.94s.02.64.07.94l-2.03 1.58a.49.49 0 0 0-.12.61l1.92 3.32c.12.22.37.29.59.22l2.39-.96c.5.38 1.03.7 1.62.94l.36 2.54c.05.24.24.41.48.41h3.84c.24 0 .44-.17.47-.41l.36-2.54c.59-.24 1.13-.56 1.62-.94l2.39.96c.22.08.47 0 .59-.22l1.92-3.32c.12-.22.07-.47-.12-.61l-2.01-1.58zM12 15.6c-1.98 0-3.6-1.62-3.6-3.6s1.62-3.6 3.6-3.6 3.6 1.62 3.6 3.6-1.62 3.6-3.6 3.6z';

  function svgIcon(kind, size) {
    const node = document.createElementNS(SVG_NS, 'svg');
    node.setAttribute('aria-hidden', 'true');
    node.setAttribute('width', String(size));
    node.setAttribute('height', String(size));

    if (kind === 'logo') {
      node.setAttribute('viewBox', '0 0 9 11');
      node.setAttribute('fill', 'currentColor');
      const path = document.createElementNS(SVG_NS, 'path');
      path.setAttribute('d', 'M0 0l9 5.5L0 11z');
      node.appendChild(path);
      return node;
    }

    if (kind === 'gear') {
      node.setAttribute('viewBox', '0 0 24 24');
      node.setAttribute('fill', 'currentColor');
      const path = document.createElementNS(SVG_NS, 'path');
      path.setAttribute('d', GEAR_PATH);
      node.appendChild(path);
      return node;
    }

    if (kind === 'chevron') {
      node.setAttribute('viewBox', '0 0 16 16');
      node.setAttribute('fill', 'none');
      node.setAttribute('stroke', 'currentColor');
      node.setAttribute('stroke-width', '1.5');
      node.setAttribute('stroke-linecap', 'round');
      node.setAttribute('stroke-linejoin', 'round');
      const path = document.createElementNS(SVG_NS, 'path');
      path.setAttribute('d', 'M4 6l4 4 4-4');
      node.appendChild(path);
      return node;
    }

    if (kind === 'defer') {
      node.setAttribute('viewBox', '0 0 24 24');
      node.setAttribute('fill', 'none');
      node.setAttribute('stroke', 'currentColor');
      node.setAttribute('stroke-width', '1.8');
      node.setAttribute('stroke-linecap', 'round');
      node.setAttribute('stroke-linejoin', 'round');
      for (const d of [
        'M12 7v5l2.8 1.7',
        'M20.3 8.4A9 9 0 1 0 21 12',
        'M21 4.5V9h-4.5'
      ]) {
        const path = document.createElementNS(SVG_NS, 'path');
        path.setAttribute('d', d);
        node.appendChild(path);
      }
      return node;
    }

    if (kind === 'defer-filled') {
      node.setAttribute('viewBox', '0 0 24 24');
      node.setAttribute('fill', 'currentColor');
      const path = document.createElementNS(SVG_NS, 'path');
      path.setAttribute('fill-rule', 'evenodd');
      path.setAttribute('clip-rule', 'evenodd');
      path.setAttribute('d', 'M12 2a10 10 0 1 1 0 20 10 10 0 0 1 0-20Zm-1 4v6.7l5.1 3 1-1.7-4.1-2.4V6h-2Z');
      node.appendChild(path);
      return node;
    }

    if (kind === 'check') {
      node.setAttribute('viewBox', '0 0 24 24');
      node.setAttribute('fill', 'none');
      node.setAttribute('stroke', 'currentColor');
      node.setAttribute('stroke-width', '2');
      node.setAttribute('stroke-linecap', 'round');
      node.setAttribute('stroke-linejoin', 'round');
      const path = document.createElementNS(SVG_NS, 'path');
      path.setAttribute('d', 'M5 12.5l4.5 4.5L19 7');
      node.appendChild(path);
      return node;
    }

    if (kind === 'download') {
      node.setAttribute('viewBox', '0 0 24 24');
      node.setAttribute('fill', 'none');
      node.setAttribute('stroke', 'currentColor');
      node.setAttribute('stroke-width', '1.8');
      node.setAttribute('stroke-linecap', 'round');
      node.setAttribute('stroke-linejoin', 'round');
      for (const d of ['M12 3v11', 'M7.5 10.5L12 15l4.5-4.5', 'M4 17.5V19a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-1.5']) {
        const path = document.createElementNS(SVG_NS, 'path');
        path.setAttribute('d', d);
        node.appendChild(path);
      }
      return node;
    }

    if (kind === 'play') {
      node.setAttribute('viewBox', '0 0 24 24');
      node.setAttribute('fill', 'currentColor');
      const path = document.createElementNS(SVG_NS, 'path');
      path.setAttribute('d', 'M8 5v14l11-7z');
      node.appendChild(path);
      return node;
    }

    if (kind === 'trash') {
      node.setAttribute('viewBox', '0 0 24 24');
      node.setAttribute('fill', 'none');
      node.setAttribute('stroke', 'currentColor');
      node.setAttribute('stroke-width', '1.7');
      node.setAttribute('stroke-linecap', 'round');
      node.setAttribute('stroke-linejoin', 'round');
      for (const d of ['M4 7h16', 'M9 7V4h6v3', 'M6.5 7l.8 13h9.4l.8-13', 'M10 11v5.5', 'M14 11v5.5']) {
        const path = document.createElementNS(SVG_NS, 'path');
        path.setAttribute('d', d);
        node.appendChild(path);
      }
      return node;
    }

    node.setAttribute('viewBox', '0 0 24 24');
    node.setAttribute('fill', 'none');
    node.setAttribute('stroke', 'currentColor');
    node.setAttribute('stroke-width', '1.7');
    node.setAttribute('stroke-linecap', 'round');
    for (const d of ['M6 6l12 12', 'M18 6L6 18']) {
      const path = document.createElementNS(SVG_NS, 'path');
      path.setAttribute('d', d);
      node.appendChild(path);
    }
    return node;
  }

  function h(tag, attrs, children) {
    const node = document.createElement(tag);
    for (const [key, value] of Object.entries(attrs || {})) {
      if (value == null) {
        continue;
      }
      if (key === 'text') {
        node.textContent = value;
      } else if (key === 'class') {
        node.className = value;
      } else if (key === 'style') {
        node.style.cssText = value;
      } else {
        node.setAttribute(key, String(value));
      }
    }
    const list = Array.isArray(children) ? children : (children == null ? [] : [children]);
    for (const child of list) {
      if (child != null) {
        node.append(child);
      }
    }
    return node;
  }

  function switchButton(id, label, checked) {
    return h('button', {
      class: 'ytub-switch',
      id,
      type: 'button',
      role: 'switch',
      'aria-checked': checked ? 'true' : 'false',
      'aria-label': label
    }, [h('span')]);
  }

  function settingsRow(label, description, control) {
    return h('div', { class: 'ytub-row' }, [
      h('div', { class: 'ytub-rowtext' }, [
        h('div', { class: 'ytub-label', text: label }),
        h('div', { class: 'ytub-desc', text: description })
      ]),
      control
    ]);
  }

  function aboutRow(label, id) {
    return h('div', { class: 'ytub-aboutrow' }, [
      h('span', { text: label }),
      h('span', { id, text: '—' })
    ]);
  }

  function buildShell() {
    const chip = h('span', {
      class: 'ytub-chip',
      id: 'ytub-chip',
      'data-kind': 'off'
    }, [
      h('span', { class: 'ytub-chip-dot' }),
      h('span', { id: 'ytub-chip-text', text: 'Готово' })
    ]);

    const header = h('header', { class: 'ytub-head' }, [
      h('div', { class: 'ytub-brand' }, [
        h('span', { class: 'ytub-logo', 'aria-hidden': 'true' }, [svgIcon('logo', 9)]),
        h('span', { class: 'ytub-title', id: 'ytub-title', text: 'YtUnblock' }),
        chip
      ]),
      h('button', {
        class: 'ytub-iconbtn',
        id: 'ytub-close',
        type: 'button',
        'aria-label': 'Закрыть настройки'
      }, [svgIcon('close', 18)])
    ]);

    const strategySelectEl = h('select', {
      class: 'ytub-select',
      id: 'ytub-strategy',
      'aria-label': 'Стратегия обхода'
    });
    const strategyWrap = h('div', { class: 'ytub-selectwrap' }, [
      strategySelectEl,
      h('span', { class: 'ytub-chev' }, [svgIcon('chevron', 14)])
    ]);

    const speedInline = h('div', { class: 'ytub-inline' }, [
      h('span', { class: 'ytub-value', id: 'ytub-speed', text: '—' }),
      h('button', { class: 'ytub-mini', id: 'ytub-speed-btn', type: 'button', text: 'Измерить' })
    ]);

    const repick = h('button', { class: 'ytub-action', id: 'ytub-repick', type: 'button' }, [
      'Подобрать заново',
      h('span', { text: 'Проверим обходы по очереди' })
    ]);

    const pinsEl = h('div', { class: 'ytub-pins', id: 'ytub-pins' });
    const monitorValue = h('span', { class: 'ytub-value', id: 'ytub-monitor', text: '—' });

    const obhod = h('section', { class: 'ytub-section' }, [
      h('h2', { text: 'Обход' }),
      settingsRow('Обход', 'Включает и выключает обход для этого приложения', switchButton('ytub-bypass', 'Обход', true)),
      settingsRow('Стратегия', 'Текущий обход zapret', strategyWrap),
      settingsRow('Мониторинг', 'Проверка раз в 30 секунд через локальный прокси', monitorValue),
      settingsRow('Скорость', 'Загрузка через обход', speedInline),
      repick
    ]);

    const browserImportButtonEl = h('button', {
      class: 'ytub-mini',
      id: 'ytub-browser-import',
      type: 'button',
      text: 'Войти из браузера'
    });

    const account = h('section', { class: 'ytub-section' }, [
      h('h2', { text: 'Аккаунт' }),
      h('div', { class: 'ytub-row ytub-row-stack' }, [
        h('div', { class: 'ytub-rowtext' }, [
          h('div', { class: 'ytub-label', text: 'Вход в Google' }),
          h('div', {
            class: 'ytub-desc',
            text: 'Подписки и история. Нужен выполненный вход в YouTube в одном из браузеров на этом компьютере (Chrome, Edge, Firefox, Opera, Brave, Яндекс, Vivaldi). Cookies читаются локально и никуда не отправляются.'
          })
        ]),
        h('div', { class: 'ytub-inline ytub-browser-import' }, [
          h('div', { class: 'ytub-selectwrap' }, [
            h('select', {
              class: 'ytub-select ytub-select-browser',
              id: 'ytub-browser',
              'aria-label': 'Браузер для импорта входа'
            }, [
              h('option', { value: 'auto', text: 'Авто (найти, где есть вход)' }),
              h('option', { value: 'chrome', text: 'Chrome' }),
              h('option', { value: 'edge', text: 'Edge' }),
              h('option', { value: 'firefox', text: 'Firefox' }),
              h('option', { value: 'brave', text: 'Brave' }),
              h('option', { value: 'opera', text: 'Opera' }),
              h('option', { value: 'yandex', text: 'Яндекс' }),
              h('option', { value: 'vivaldi', text: 'Vivaldi' }),
              h('option', { value: 'chromium', text: 'Chromium' })
            ]),
            h('span', { class: 'ytub-chev' }, [svgIcon('chevron', 14)])
          ]),
          browserImportButtonEl
        ])
      ]),
      settingsRow(
        'Предлагать вход',
        'Показывать карточку входа при запуске, если YouTube не авторизован',
        switchButton('ytub-offer-signin', 'Предлагать вход при запуске', true)
      ),
      h('p', {
        class: 'ytub-license',
        text: 'Cookies читаются только локально и не передаются никуда, кроме YouTube и Google.'
      })
    ]);

    const seti = h('section', { class: 'ytub-section' }, [
      h('h2', { text: 'Сеть' }),
      settingsRow('DoH', 'DNS через Cloudflare. Применится при следующей проверке IP.', switchButton('ytub-doh', 'DoH', true)),
      h('div', { class: 'ytub-subhead' }, [
        h('span', { text: 'Закреплённые IP' }),
        h('button', { class: 'ytub-link', id: 'ytub-check', type: 'button', text: 'Проверить' })
      ]),
      pinsEl
    ]);

    const app = h('section', { class: 'ytub-section' }, [
      h('h2', { text: 'Приложение' }),
      settingsRow('Запускать с Windows', 'Ярлык в автозагрузке, без изменений реестра', switchButton('ytub-launch', 'Запускать с Windows', false)),
      settingsRow('Сворачивать в трей', 'Окно скрывается, обход продолжает работать', switchButton('ytub-tray', 'Сворачивать в трей', false)),
      settingsRow('Включать обход при старте', 'Применится при следующем запуске', switchButton('ytub-autostart', 'Включать обход при старте', false))
    ]);

    const updateUrlInput = h('input', {
      class: 'ytub-url',
      id: 'ytub-update-url',
      type: 'url',
      placeholder: 'http://.../update-windows.json',
      'aria-label': 'Источник обновлений',
      spellcheck: 'false',
      autocomplete: 'off',
      inputmode: 'url'
    });
    const updateStatusEl = h('div', {
      class: 'ytub-update-status',
      id: 'ytub-update-status',
      role: 'status',
      'aria-live': 'polite'
    });

    const about = h('section', { class: 'ytub-section' }, [
      h('h2', { text: 'О программе' }),
      h('div', { class: 'ytub-about' }, [
        aboutRow('YtUnblock', 'ytub-ver'),
        aboutRow('WebView2', 'ytub-wv'),
        aboutRow('.NET', 'ytub-net')
      ]),
      h('div', { class: 'ytub-update' }, [
        h('label', { class: 'ytub-update-label', for: 'ytub-update-url', text: 'Источник обновлений' }),
        updateUrlInput,
        h('div', { class: 'ytub-desc', text: 'Адрес update-windows.json. Пустое поле — адрес из сборки.' })
      ]),
      h('button', { class: 'ytub-action', id: 'ytub-check-update', type: 'button' }, [
        'Проверить обновления',
        h('span', { text: 'Скачает и установит новую версию, если она есть' })
      ]),
      updateStatusEl,
      h('p', {
        class: 'ytub-license',
        text: 'Приложение распространяется по MIT. WinDivert — LGPL. Обход построен на zapret (winws).'
      })
    ]);

    const deferredSettings = h('section', { class: 'ytub-section' }, [
      h('h2', { text: 'Отложенные' }),
      settingsRow(
        'Очередь',
        'Видео исчезают сами, когда вы досматриваете их до конца',
        h('span', { class: 'ytub-value', id: 'ytub-deferred-count', text: '0 видео' })
      ),
      h('button', { class: 'ytub-action', id: 'ytub-open-deferred', type: 'button' }, [
        'Открыть отложенные',
        h('span', { text: 'Список с прогрессом и удалением' })
      ]),
      h('button', { class: 'ytub-action', id: 'ytub-deferred-fallback', type: 'button' }, [
        'Отложить это видео',
        h('span', { text: 'Показывается, если кнопка под плеером недоступна' })
      ])
    ]);

    const qualityOptions = ['360', '720', '1080'].map((value) =>
      h('option', { value, text: `${value}p` }));
    const autoQualityEl = h('select', {
      class: 'ytub-select ytub-select-quality',
      id: 'ytub-auto-quality',
      'aria-label': 'Качество автоматических загрузок'
    }, qualityOptions);
    const autoQualityWrap = h('div', { class: 'ytub-selectwrap' }, [
      autoQualityEl,
      h('span', { class: 'ytub-chev' }, [svgIcon('chevron', 14)])
    ]);

    const autoMaxEl = h('input', {
      class: 'ytub-num',
      id: 'ytub-auto-max',
      type: 'number',
      min: '50',
      max: '20000',
      step: '50',
      inputmode: 'numeric',
      'aria-label': 'Лимит размера автоматической загрузки в мегабайтах'
    });
    const autoMaxWrap = h('div', { class: 'ytub-inline' }, [
      autoMaxEl,
      h('span', { class: 'ytub-value', text: 'МБ' })
    ]);

    const downloadsSettings = h('section', { class: 'ytub-section' }, [
      h('h2', { text: 'Загрузки' }),
      settingsRow(
        'Скачивать отложенные автоматически',
        'Новое видео из «Отложенных» сразу начнёт скачиваться',
        switchButton('ytub-auto-download', 'Скачивать отложенные автоматически', true)
      ),
      settingsRow(
        'Качество',
        'С каким качеством скачивать автоматически',
        autoQualityWrap
      ),
      settingsRow(
        'Лимит размера',
        'Не скачивать больше указанного размера автоматически',
        autoMaxWrap
      ),
      settingsRow(
        'Удалять просмотренные видео',
        'После просмотра файлы удаляются с компьютера',
        switchButton('ytub-delete-watched', 'Удалять просмотренные видео', false)
      ),
      settingsRow(
        'На компьютере',
        'Скачанные видео играют без интернета',
        h('span', { class: 'ytub-value', id: 'ytub-downloads-count', text: '0 видео' })
      ),
      settingsRow(
        'ffmpeg',
        'Нужен для 1080p: склейка видео и звука',
        h('span', { class: 'ytub-value', id: 'ytub-ffmpeg', text: 'проверяю…' })
      ),
      h('div', { class: 'ytub-dl-active', id: 'ytub-dl-active' }),
      h('button', { class: 'ytub-action', id: 'ytub-open-downloads', type: 'button' }, [
        'Открыть загрузки',
        h('span', { text: 'Размер, просмотр и удаление' })
      ])
    ]);

    const body = h('div', { class: 'ytub-body' }, [
      obhod, downloadsSettings, account, seti, app, deferredSettings, about
    ]);
    const footer = h('footer', { class: 'ytub-foot' }, [
      h('span', { id: 'ytub-foot-status', text: 'Готово' }),
      h('span', { id: 'ytub-foot-version', text: 'YtUnblock · MIT' })
    ]);
    const toastEl = h('div', {
      class: 'ytub-toast',
      id: 'ytub-toast',
      role: 'status',
      'aria-live': 'polite'
    });

    const sheetEl = h('aside', {
      class: 'ytub-sheet',
      id: 'ytub-sheet',
      role: 'dialog',
      'aria-modal': 'true',
      'aria-labelledby': 'ytub-title',
      'aria-hidden': 'true'
    }, [header, body, footer, toastEl]);

    const backdropEl = h('div', { class: 'ytub-backdrop', id: 'ytub-backdrop' });
    const fallbackEl = h('button', {
      class: 'ytub-fallback',
      id: 'ytub-fallback',
      type: 'button',
      'aria-label': 'Настройки YtUnblock',
      title: 'Настройки YtUnblock'
    }, [svgIcon('gear', 18)]);

    const deferredHeader = h('header', { class: 'ytub-head' }, [
      h('div', { class: 'ytub-brand' }, [
        h('span', { class: 'ytub-logo', 'aria-hidden': 'true' }, [svgIcon('logo', 9)]),
        h('span', { class: 'ytub-title', id: 'ytub-deferred-title', text: 'Отложенные' }),
        h('span', { class: 'ytub-chip', id: 'ytub-deferred-chip' }, [
          h('span', { class: 'ytub-chip-dot' }),
          h('span', { id: 'ytub-deferred-chip-text', text: '0' })
        ])
      ]),
      h('button', {
        class: 'ytub-iconbtn',
        id: 'ytub-deferred-close',
        type: 'button',
        'aria-label': 'Закрыть отложенные'
      }, [svgIcon('close', 18)])
    ]);

    const deferredBody = h('div', { class: 'ytub-body ytub-def-body' }, [
      h('div', { class: 'ytub-def-list', id: 'ytub-def-list' })
    ]);

    const deferredFooter = h('footer', { class: 'ytub-foot' }, [
      h('span', { id: 'ytub-def-foot', text: 'Видео исчезают после просмотра' }),
      h('span', { text: 'Хранится на этом компьютере' })
    ]);

    const deferredToastEl = h('div', {
      class: 'ytub-def-toast',
      id: 'ytub-def-toast',
      role: 'status',
      'aria-live': 'polite'
    }, [
      h('span', { id: 'ytub-def-toast-text', text: 'Убрано из отложенных' }),
      h('button', { class: 'ytub-def-undo', id: 'ytub-def-undo', type: 'button', text: 'Вернуть' })
    ]);

    const deferredSheetEl = h('aside', {
      class: 'ytub-def-sheet',
      id: 'ytub-deferred-sheet',
      role: 'dialog',
      'aria-modal': 'true',
      'aria-labelledby': 'ytub-deferred-title',
      'aria-hidden': 'true'
    }, [deferredHeader, deferredBody, deferredFooter]);

    const deferredBackdropEl = h('div', {
      class: 'ytub-def-backdrop',
      id: 'ytub-deferred-backdrop'
    });

    const downloadsHeader = h('header', { class: 'ytub-head' }, [
      h('div', { class: 'ytub-brand' }, [
        h('span', { class: 'ytub-logo', 'aria-hidden': 'true' }, [svgIcon('logo', 9)]),
        h('span', { class: 'ytub-title', id: 'ytub-downloads-title', text: 'Загрузки' }),
        h('span', { class: 'ytub-chip', id: 'ytub-downloads-chip' }, [
          h('span', { class: 'ytub-chip-dot' }),
          h('span', { id: 'ytub-downloads-chip-text', text: '0' })
        ])
      ]),
      h('button', {
        class: 'ytub-iconbtn',
        id: 'ytub-downloads-close',
        type: 'button',
        'aria-label': 'Закрыть загрузки'
      }, [svgIcon('close', 18)])
    ]);

    const downloadsBody = h('div', { class: 'ytub-body ytub-dl-body' }, [
      h('div', { class: 'ytub-dl-list', id: 'ytub-dl-list' })
    ]);

    const downloadsFooter = h('footer', { class: 'ytub-foot' }, [
      h('span', { id: 'ytub-dl-foot', text: 'Скачанные видео играют без интернета' }),
      h('span', { id: 'ytub-dl-total', text: '0 МБ' })
    ]);

    const downloadsSheetEl = h('aside', {
      class: 'ytub-dl-sheet',
      id: 'ytub-downloads-sheet',
      role: 'dialog',
      'aria-modal': 'true',
      'aria-labelledby': 'ytub-downloads-title',
      'aria-hidden': 'true'
    }, [downloadsHeader, downloadsBody, downloadsFooter]);

    const downloadsBackdropEl = h('div', {
      class: 'ytub-dl-backdrop',
      id: 'ytub-downloads-backdrop'
    });

    const signInPromptEl = h('div', {
      class: 'ytub-signin',
      id: 'ytub-signin',
      role: 'dialog',
      'aria-modal': 'true',
      'aria-labelledby': 'ytub-signin-title',
      'aria-hidden': 'true'
    }, [
      h('header', { class: 'ytub-signin-head' }, [
        h('div', { class: 'ytub-brand' }, [
          h('span', { class: 'ytub-logo', 'aria-hidden': 'true' }, [svgIcon('logo', 9)]),
          h('span', { class: 'ytub-title', id: 'ytub-signin-title', text: 'Войти в YouTube?' })
        ]),
        h('button', {
          class: 'ytub-iconbtn',
          id: 'ytub-signin-close',
          type: 'button',
          'aria-label': 'Закрыть предложение входа'
        }, [svgIcon('close', 18)])
      ]),
      h('div', { class: 'ytub-signin-body' }, [
        h('p', {
          class: 'ytub-signin-text',
          text: 'Импортируйте cookies из Chrome, Edge, Firefox или другого браузера — появятся подписки, история и «Смотреть позже». Cookies читаются локально и никуда не отправляются.'
        }),
        h('div', { class: 'ytub-selectwrap ytub-signin-field' }, [
          h('select', {
            class: 'ytub-select ytub-select-browser',
            id: 'ytub-signin-browser',
            'aria-label': 'Браузер для входа'
          }, BROWSER_OPTIONS.map(([value, label]) => h('option', { value, text: label }))),
          h('span', { class: 'ytub-chev' }, [svgIcon('chevron', 14)])
        ]),
        h('div', {
          class: 'ytub-signin-status',
          id: 'ytub-signin-status',
          role: 'status',
          'aria-live': 'polite'
        })
      ]),
      h('div', { class: 'ytub-signin-actions' }, [
        h('button', {
          class: 'ytub-signin-primary',
          id: 'ytub-signin-import',
          type: 'button',
          text: 'Войти из браузера'
        }),
        h('div', { class: 'ytub-signin-row' }, [
          h('button', { class: 'ytub-mini', id: 'ytub-signin-later', type: 'button', text: 'Позже' }),
          h('button', { class: 'ytub-signin-never', id: 'ytub-signin-never', type: 'button', text: 'Больше не предлагать' })
        ])
      ])
    ]);

    const signInPromptBackdropEl = h('div', {
      class: 'ytub-signin-backdrop',
      id: 'ytub-signin-backdrop',
      'aria-hidden': 'true'
    });

    return {
      backdrop: backdropEl,
      sheet: sheetEl,
      fallback: fallbackEl,
      deferredBackdrop: deferredBackdropEl,
      deferredSheet: deferredSheetEl,
      deferredToast: deferredToastEl,
      downloadsBackdrop: downloadsBackdropEl,
      downloadsSheet: downloadsSheetEl,
      signInPrompt: signInPromptEl,
      signInPromptBackdrop: signInPromptBackdropEl
    };
  }

  const STYLES = `
    :host {
      all: initial;
      position: fixed;
      inset: 0;
      z-index: 2147483646;
      pointer-events: none;
      color-scheme: dark;
    }
    *, *::before, *::after { box-sizing: border-box; }
    button { font: inherit; color: inherit; background: none; border: 0; padding: 0; margin: 0; }
    svg { display: block; }

    .ytub-backdrop {
      position: fixed;
      inset: 0;
      background: rgba(0, 0, 0, .52);
      opacity: 0;
      visibility: hidden;
      transition: opacity .18s ease, visibility .18s ease;
      pointer-events: none;
    }
    :host(.ytub-open) .ytub-backdrop {
      opacity: 1;
      visibility: visible;
      pointer-events: auto;
    }

    .ytub-sheet {
      position: fixed;
      top: 0;
      right: 0;
      bottom: 0;
      width: min(440px, 92vw);
      display: flex;
      flex-direction: column;
      background: #212121;
      color: #f1f1f1;
      border-left: 1px solid #303030;
      box-shadow: 0 12px 40px rgba(0, 0, 0, .55);
      transform: translateX(102%);
      visibility: hidden;
      transition: transform .2s cubic-bezier(.2, 0, 0, 1), visibility .2s;
      pointer-events: none;
      font-family: Roboto, "Segoe UI", Arial, sans-serif;
    }
    :host(.ytub-open) .ytub-sheet {
      transform: translateX(0);
      visibility: visible;
      pointer-events: auto;
    }

    .ytub-head {
      flex: 0 0 auto;
      display: flex;
      align-items: center;
      justify-content: space-between;
      gap: 12px;
      min-height: 56px;
      padding: 0 16px 0 24px;
      border-bottom: 1px solid #303030;
    }
    .ytub-brand { display: flex; align-items: center; gap: 10px; min-width: 0; }
    .ytub-logo {
      width: 24px; height: 17px; flex: 0 0 24px;
      display: grid; place-items: center;
      background: #ff0000; border-radius: 5px; color: #fff;
    }
    .ytub-logo svg { width: 9px; height: 11px; }
    .ytub-title { font-size: 16px; font-weight: 500; letter-spacing: -.01em; white-space: nowrap; }
    .ytub-chip {
      display: inline-flex; align-items: center; gap: 6px;
      min-width: 0; padding: 4px 9px;
      border: 1px solid #303030; border-radius: 999px;
      color: #aaa; font-size: 11px; line-height: 1;
      white-space: nowrap;
    }
    .ytub-chip-dot { width: 6px; height: 6px; border-radius: 50%; background: #aaa; flex: 0 0 6px; }
    .ytub-chip[data-kind="ready"] { color: #b9d8c4; border-color: #33503e; }
    .ytub-chip[data-kind="ready"] .ytub-chip-dot { background: #5fa97c; }
    .ytub-chip[data-kind="busy"] { color: #ddd0a1; border-color: #4c4426; }
    .ytub-chip[data-kind="busy"] .ytub-chip-dot { background: #c9a227; }
    .ytub-chip[data-kind="error"], .ytub-chip[data-kind="conflict"] { color: #d9b1b1; border-color: #513535; }
    .ytub-chip[data-kind="error"] .ytub-chip-dot, .ytub-chip[data-kind="conflict"] .ytub-chip-dot { background: #c96a6a; }
    .ytub-iconbtn {
      width: 32px; height: 32px; flex: 0 0 32px;
      display: grid; place-items: center;
      border-radius: 8px; color: #aaa; cursor: pointer;
      transition: background .16s ease, color .16s ease;
    }
    .ytub-iconbtn:hover { background: #272727; color: #f1f1f1; }
    .ytub-iconbtn:focus-visible { outline: 2px solid #3ea6ff; outline-offset: 1px; }

    .ytub-body {
      flex: 1 1 auto;
      overflow-y: auto;
      overscroll-behavior: contain;
      padding: 0 24px 24px;
      scrollbar-width: thin;
      scrollbar-color: #3a3a3a #212121;
    }
    .ytub-body::-webkit-scrollbar { width: 10px; }
    .ytub-body::-webkit-scrollbar-track { background: #212121; }
    .ytub-body::-webkit-scrollbar-thumb { background: #3a3a3a; border-radius: 6px; border: 3px solid #212121; }

    .ytub-section { padding: 20px 0 4px; border-bottom: 1px solid #303030; }
    .ytub-section:last-of-type { border-bottom: 0; }
    .ytub-section h2 {
      margin: 0 0 4px;
      font-size: 16px; font-weight: 500; line-height: 22px;
      color: #f1f1f1;
    }

    .ytub-row {
      display: flex; align-items: center; justify-content: space-between;
      gap: 16px; min-height: 60px; padding: 10px 0;
    }
    .ytub-rowtext { min-width: 0; flex: 1 1 auto; }
    .ytub-label { font-size: 14px; line-height: 19px; color: #f1f1f1; }
    .ytub-desc { margin-top: 3px; font-size: 12.5px; line-height: 17px; color: #aaa; max-width: 56ch; }

    .ytub-selectwrap { position: relative; flex: 0 0 auto; }
    .ytub-selectwrap .ytub-chev { position: absolute; right: 9px; top: 50%; transform: translateY(-50%); color: #aaa; pointer-events: none; }
    .ytub-select {
      appearance: none; -webkit-appearance: none;
      height: 34px; max-width: 210px; min-width: 160px;
      padding: 0 30px 0 10px;
      background: #272727; color: #f1f1f1;
      border: 1px solid #303030; border-radius: 8px;
      font-family: inherit; font-size: 12.5px;
      text-overflow: ellipsis; cursor: pointer;
    }
    .ytub-select:hover { border-color: #454545; }
    .ytub-select:focus-visible { outline: 2px solid #3ea6ff; outline-offset: 2px; }
    .ytub-select:disabled { opacity: .45; cursor: default; }
    .ytub-select-quality { min-width: 96px; max-width: 110px; }
    .ytub-row-stack { flex-direction: column; align-items: stretch; gap: 10px; }
    .ytub-browser-import { gap: 8px; align-items: stretch; }
    .ytub-browser-import .ytub-selectwrap { flex: 1 1 auto; min-width: 0; }
    .ytub-select-browser { width: 100%; max-width: none; min-width: 0; }
    .ytub-browser-import .ytub-mini { height: 34px; padding: 0 12px; flex: 0 0 auto; border-radius: 8px; }

    .ytub-num {
      width: 76px; height: 34px;
      padding: 0 8px;
      background: #272727; color: #f1f1f1;
      border: 1px solid #303030; border-radius: 8px;
      font-family: inherit; font-size: 12.5px;
      text-align: right;
      font-variant-numeric: tabular-nums;
      -moz-appearance: textfield;
      appearance: textfield;
    }
    .ytub-num::-webkit-outer-spin-button,
    .ytub-num::-webkit-inner-spin-button { -webkit-appearance: none; margin: 0; }
    .ytub-num:hover { border-color: #454545; }
    .ytub-num:focus-visible { outline: 2px solid #3ea6ff; outline-offset: 2px; }

    .ytub-inline { display: flex; align-items: center; gap: 10px; flex: 0 0 auto; }
    .ytub-value { font-size: 12.5px; color: #f1f1f1; font-variant-numeric: tabular-nums; white-space: nowrap; }
    .ytub-mini {
      height: 28px; padding: 0 10px;
      border: 1px solid #303030; border-radius: 7px;
      background: #272727; color: #f1f1f1;
      font-size: 11.5px; cursor: pointer;
      transition: background .16s ease, border-color .16s ease;
    }
    .ytub-mini:hover { background: #303030; border-color: #454545; }
    .ytub-mini:focus-visible { outline: 2px solid #3ea6ff; outline-offset: 2px; }
    .ytub-mini:disabled { opacity: .45; cursor: default; }

    .ytub-action {
      display: flex; flex-direction: column; align-items: flex-start; gap: 3px;
      width: 100%; margin: 2px 0 14px; padding: 11px 14px;
      border: 1px solid #303030; border-radius: 10px;
      background: #1b1b1b; color: #f1f1f1;
      text-align: left; font-size: 13px; cursor: pointer;
      transition: background .16s ease, border-color .16s ease;
    }
    .ytub-action span { font-size: 11.5px; color: #aaa; }
    .ytub-action:hover { background: #272727; border-color: #454545; }
    .ytub-action:focus-visible { outline: 2px solid #3ea6ff; outline-offset: 2px; }
    .ytub-action:disabled { opacity: .45; cursor: default; }
    .ytub-action:disabled:hover { background: #1b1b1b; border-color: #303030; }

    .ytub-switch {
      position: relative; flex: 0 0 40px;
      width: 40px; height: 22px; border-radius: 999px;
      background: #3a3a3a; border: 1px solid transparent;
      cursor: pointer; transition: background .16s ease;
    }
    .ytub-switch span {
      position: absolute; top: 2px; left: 2px;
      width: 16px; height: 16px; border-radius: 50%;
      background: #aaa;
      transition: transform .16s ease, background .16s ease;
    }
    .ytub-switch[aria-checked="true"] { background: #ff0000; }
    .ytub-switch[aria-checked="true"] span { transform: translateX(18px); background: #fff; }
    .ytub-switch:hover { border-color: #5a5a5a; }
    .ytub-switch:focus-visible { outline: 2px solid #3ea6ff; outline-offset: 2px; }
    .ytub-switch:disabled { opacity: .45; cursor: default; }

    .ytub-subhead {
      display: flex; align-items: center; justify-content: space-between;
      margin: 16px 0 4px; font-size: 12px; font-weight: 500; color: #aaa;
    }
    .ytub-link {
      color: #aaa; font-size: 11.5px; cursor: pointer;
      padding: 4px 0; border-radius: 4px;
    }
    .ytub-link:hover { color: #f1f1f1; text-decoration: underline; text-underline-offset: 3px; }
    .ytub-link:focus-visible { outline: 2px solid #3ea6ff; outline-offset: 2px; }
    .ytub-link:disabled { opacity: .45; cursor: default; }

    .ytub-pins { display: flex; flex-direction: column; padding-bottom: 10px; }
    .ytub-pin {
      display: grid; grid-template-columns: 8px minmax(0, 1fr) auto auto;
      align-items: center; gap: 9px;
      min-height: 34px; padding: 4px 0;
      border-bottom: 1px solid rgba(255, 255, 255, .04);
      font-variant-numeric: tabular-nums;
    }
    .ytub-pin:last-child { border-bottom: 0; }
    .ytub-pin-dot { width: 6px; height: 6px; border-radius: 50%; background: #5fa97c; }
    .ytub-pin[data-fallback="true"] .ytub-pin-dot { background: #c9a227; }
    .ytub-pin[data-tls="false"] .ytub-pin-dot { background: #c9a227; }
    .ytub-pin[data-bad="true"] .ytub-pin-dot { background: #c96a6a; }
    .ytub-pin-host { font-size: 12.5px; color: #f1f1f1; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
    .ytub-pin-ip { font-size: 11.5px; color: #aaa; white-space: nowrap; }
    .ytub-pin-note { font-size: 10.5px; color: #c9a227; white-space: nowrap; }
    .ytub-ffmpeg-warn { color: #c9a227; }
    .ytub-value[data-ok="false"] { color: #c9a227; }
    .ytub-empty { padding: 8px 0 10px; font-size: 12.5px; line-height: 17px; color: #aaa; }

    .ytub-about { display: flex; flex-direction: column; padding: 8px 0 2px; }
    .ytub-aboutrow { display: flex; justify-content: space-between; gap: 16px; padding: 5px 0; font-size: 12.5px; color: #aaa; }
    .ytub-aboutrow span:last-child { color: #f1f1f1; font-variant-numeric: tabular-nums; }
    .ytub-update { display: flex; flex-direction: column; gap: 6px; padding: 10px 0 12px; }
    .ytub-update-label { font-size: 12.5px; color: #f1f1f1; }
    .ytub-url {
      width: 100%; height: 34px;
      padding: 0 10px;
      background: #272727; color: #f1f1f1;
      border: 1px solid #303030; border-radius: 8px;
      font-family: inherit; font-size: 12.5px;
    }
    .ytub-url::placeholder { color: #7a7a7a; }
    .ytub-url:hover { border-color: #454545; }
    .ytub-url:focus-visible { outline: 2px solid #3ea6ff; outline-offset: 2px; }
    .ytub-update + .ytub-action { margin-top: 0; margin-bottom: 8px; }
    .ytub-update-status { min-height: 17px; margin: 0 0 8px; font-size: 12px; line-height: 17px; color: #aaa; overflow-wrap: anywhere; }
    .ytub-update-status[data-kind="busy"] { color: #ddd0a1; }
    .ytub-update-status[data-kind="ok"] { color: #b9d8c4; }
    .ytub-update-status[data-kind="error"] { color: #d9b1b1; }
    .ytub-license { margin: 12px 0 12px; font-size: 11.5px; line-height: 16px; color: #8f8f8f; }

    .ytub-foot {
      flex: 0 0 auto;
      display: flex; align-items: center; justify-content: space-between; gap: 12px;
      padding: 13px 24px;
      border-top: 1px solid #303030;
      font-size: 11px; color: #8f8f8f;
    }
    .ytub-foot span:first-child { color: #aaa; }

    .ytub-toast {
      position: absolute; left: 24px; right: 24px; bottom: 58px;
      padding: 10px 12px;
      background: #303030; color: #f1f1f1;
      border: 1px solid #3d3d3d; border-radius: 8px;
      font-size: 12.5px; line-height: 17px;
      opacity: 0; transform: translateY(4px);
      transition: opacity .16s ease, transform .16s ease;
      pointer-events: none;
    }
    .ytub-toast.ytub-show { opacity: 1; transform: translateY(0); }

    .ytub-signin-backdrop {
      position: fixed; inset: 0; z-index: 5;
      background: rgba(0, 0, 0, .62);
      opacity: 0; visibility: hidden;
      transition: opacity .18s ease, visibility .18s ease;
      pointer-events: none;
    }
    :host(.ytub-signin-open) .ytub-signin-backdrop {
      opacity: 1; visibility: visible; pointer-events: auto;
    }
    .ytub-signin {
      position: fixed; z-index: 6; top: 50%; left: 50%;
      width: min(420px, calc(100vw - 32px));
      max-height: calc(100vh - 48px);
      overflow-y: auto;
      display: flex; flex-direction: column;
      background: #212121; color: #f1f1f1;
      border: 1px solid #303030; border-radius: 14px;
      box-shadow: 0 18px 60px rgba(0, 0, 0, .62);
      font-family: Roboto, "Segoe UI", Arial, sans-serif;
      opacity: 0; visibility: hidden;
      transform: translate(-50%, -46%) scale(.98);
      transition: opacity .18s ease, transform .18s ease, visibility 0s linear .18s;
      pointer-events: none;
    }
    :host(.ytub-signin-open) .ytub-signin {
      opacity: 1; visibility: visible;
      transform: translate(-50%, -50%) scale(1);
      transition: opacity .18s ease, transform .18s ease, visibility 0s;
      pointer-events: auto;
    }
    .ytub-signin-head {
      display: flex; align-items: center; justify-content: space-between;
      gap: 12px; padding: 14px 14px 12px 20px;
      border-bottom: 1px solid #303030;
    }
    .ytub-signin-body { display: flex; flex-direction: column; gap: 12px; padding: 16px 20px 6px; }
    .ytub-signin-text { margin: 0; font-size: 13px; line-height: 19px; color: #cfcfcf; }
    .ytub-signin-field { width: 100%; }
    .ytub-signin-field .ytub-select { width: 100%; max-width: none; }
    .ytub-signin-status { min-height: 17px; font-size: 12px; line-height: 17px; color: #aaa; overflow-wrap: anywhere; }
    .ytub-signin-status[data-kind="busy"] { color: #ddd0a1; }
    .ytub-signin-status[data-kind="error"] { color: #d9b1b1; }
    .ytub-signin-actions { display: flex; flex-direction: column; gap: 8px; padding: 6px 20px 18px; }
    .ytub-signin-primary {
      height: 36px; padding: 0 14px;
      border: 1px solid #303030; border-radius: 8px;
      background: #272727; color: #f1f1f1;
      font-size: 13px; cursor: pointer;
      transition: background .16s ease, border-color .16s ease;
    }
    .ytub-signin-primary:hover { background: #303030; border-color: #454545; }
    .ytub-signin-primary:focus-visible { outline: 2px solid #3ea6ff; outline-offset: 2px; }
    .ytub-signin-primary:disabled { opacity: .45; cursor: default; }
    .ytub-signin-row { display: flex; align-items: center; justify-content: space-between; gap: 10px; }
    .ytub-signin-row .ytub-mini { height: 32px; padding: 0 12px; }
    .ytub-signin-never {
      padding: 6px 4px; border-radius: 6px;
      background: none; color: #8f8f8f; font-size: 11.5px;
      cursor: pointer; text-decoration: underline; text-underline-offset: 2px;
    }
    .ytub-signin-never:hover { color: #f1f1f1; }
    .ytub-signin-never:focus-visible { outline: 2px solid #3ea6ff; outline-offset: 2px; }
    .ytub-signin-never:disabled { opacity: .45; cursor: default; }

    #ytub-deferred-fallback { display: none; }
    #ytub-deferred-fallback.ytub-show { display: flex; }

    .ytub-def-backdrop {
      position: fixed;
      inset: 0;
      background: rgba(0, 0, 0, .52);
      opacity: 0;
      visibility: hidden;
      transition: opacity .18s ease, visibility .18s ease;
      pointer-events: none;
    }
    :host(.ytub-deferred-open) .ytub-def-backdrop {
      opacity: 1;
      visibility: visible;
      pointer-events: auto;
    }

    .ytub-def-sheet {
      position: fixed;
      top: 0;
      right: 0;
      bottom: 0;
      width: min(520px, 94vw);
      display: flex;
      flex-direction: column;
      background: #212121;
      color: #f1f1f1;
      border-left: 1px solid #303030;
      box-shadow: 0 12px 40px rgba(0, 0, 0, .55);
      transform: translateX(102%);
      visibility: hidden;
      transition: transform .2s cubic-bezier(.2, 0, 0, 1), visibility .2s;
      pointer-events: none;
      font-family: Roboto, "Segoe UI", Arial, sans-serif;
    }
    :host(.ytub-deferred-open) .ytub-def-sheet {
      transform: translateX(0);
      visibility: visible;
      pointer-events: auto;
    }

    .ytub-def-body { padding: 0 20px 24px; }
    .ytub-def-list { display: flex; flex-direction: column; gap: 10px; padding: 16px 0 8px; }

    .ytub-def-card {
      display: grid;
      grid-template-columns: 148px minmax(0, 1fr) 30px;
      align-items: center;
      gap: 12px;
      width: 100%;
      padding: 8px;
      border: 1px solid #303030;
      border-radius: 10px;
      background: #1b1b1b;
      text-align: left;
      cursor: pointer;
      transition: background .15s ease, border-color .15s ease;
    }
    .ytub-def-card:hover { background: #272727; border-color: #454545; }
    .ytub-def-card:focus-visible { outline: 2px solid #3ea6ff; outline-offset: 1px; }

    .ytub-def-thumbwrap {
      position: relative;
      width: 148px;
      aspect-ratio: 16 / 9;
      overflow: hidden;
      border-radius: 8px;
      background: #111;
    }
    .ytub-def-thumb { display: block; width: 100%; height: 100%; object-fit: cover; }
    .ytub-def-dur {
      position: absolute; right: 4px; bottom: 4px;
      padding: 1px 4px; border-radius: 3px;
      background: rgba(0, 0, 0, .8); color: #fff;
      font-size: 10.5px; line-height: 14px;
      font-variant-numeric: tabular-nums;
    }
    .ytub-def-meta { min-width: 0; }
    .ytub-def-title {
      display: -webkit-box;
      -webkit-line-clamp: 2;
      -webkit-box-orient: vertical;
      overflow: hidden;
      font-size: 13px; line-height: 17px; font-weight: 500; color: #f1f1f1;
    }
    .ytub-def-channel {
      margin-top: 4px;
      font-size: 11.5px; color: #aaa;
      white-space: nowrap; overflow: hidden; text-overflow: ellipsis;
    }
    .ytub-def-progress {
      display: flex; align-items: center; gap: 7px;
      margin-top: 6px; font-size: 10.5px; color: #8f8f8f;
    }
    .ytub-def-bar {
      flex: 1 1 auto; max-width: 110px; height: 2px;
      border-radius: 2px; background: #3a3a3a; overflow: hidden;
    }
    .ytub-def-bar span { display: block; height: 100%; background: #ff0000; }
    .ytub-def-remove {
      width: 30px; height: 30px;
      display: grid; place-items: center;
      border-radius: 8px; color: #aaa; cursor: pointer;
      transition: background .15s ease, color .15s ease;
    }
    .ytub-def-remove:hover { background: #3a3a3a; color: #f1f1f1; }
    .ytub-def-remove:focus-visible { outline: 2px solid #3ea6ff; outline-offset: 1px; }

    .ytub-def-dl {
      display: flex; align-items: center; gap: 8px;
      margin-top: 5px; font-size: 10.5px; line-height: 14px; color: #8f8f8f;
    }
    .ytub-def-dl-text { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
    .ytub-def-dl-ready { color: #5fa97c; }
    .ytub-def-dl-downloading { color: #c9a227; }
    .ytub-def-dl-too_large { color: #c96a6a; }
    .ytub-def-dl-error { color: #c96a6a; }
    .ytub-def-retry {
      flex: 0 0 auto;
      height: 22px; padding: 0 8px;
      border: 1px solid #454545; border-radius: 6px;
      background: #272727; color: #f1f1f1;
      font-size: 10.5px; cursor: pointer;
    }
    .ytub-def-retry:hover { background: #3a3a3a; }
    .ytub-def-retry:focus-visible { outline: 2px solid #3ea6ff; outline-offset: 1px; }

    .ytub-def-empty {
      display: flex; flex-direction: column; align-items: center;
      padding: 56px 18px 40px;
      text-align: center; color: #aaa;
    }
    .ytub-def-empty-icon {
      width: 58px; height: 58px; margin-bottom: 18px;
      display: grid; place-items: center;
      border-radius: 50%; background: #272727; color: #8f8f8f;
    }
    .ytub-def-empty-title { font-size: 15px; font-weight: 500; color: #f1f1f1; }
    .ytub-def-empty-text { max-width: 32ch; margin-top: 8px; font-size: 12.5px; line-height: 18px; }

    .ytub-def-toast {
      position: fixed; left: 50%; bottom: 24px;
      width: max-content; max-width: min(440px, calc(100vw - 32px));
      display: flex; align-items: center; gap: 10px;
      padding: 10px 12px;
      background: #303030; color: #f1f1f1;
      border: 1px solid #3d3d3d; border-radius: 8px;
      box-shadow: 0 8px 26px rgba(0, 0, 0, .5);
      font-size: 12.5px; line-height: 17px;
      opacity: 0; transform: translate(-50%, 8px);
      transition: opacity .16s ease, transform .16s ease;
      pointer-events: none;
    }
    .ytub-def-toast span { flex: 1 1 auto; min-width: 0; }
    .ytub-def-toast.ytub-show { opacity: 1; transform: translate(-50%, 0); pointer-events: auto; }
    .ytub-def-undo {
      flex: 0 0 auto;
      height: 26px; padding: 0 10px;
      border-radius: 6px;
      background: #f1f1f1; color: #0f0f0f;
      font-size: 11.5px; font-weight: 500; cursor: pointer;
    }
    .ytub-def-undo:hover { background: #fff; }
    .ytub-def-undo:focus-visible { outline: 2px solid #3ea6ff; outline-offset: 2px; }

    @media (max-width: 560px) {
      .ytub-def-card { grid-template-columns: 112px minmax(0, 1fr) 30px; }
      .ytub-def-thumbwrap { width: 112px; }
    }

    .ytub-fallback {
      position: fixed; top: 74px; right: 18px;
      width: 40px; height: 40px;
      display: none; place-items: center;
      background: #212121; color: #f1f1f1;
      border: 1px solid #303030; border-radius: 50%;
      box-shadow: 0 6px 20px rgba(0, 0, 0, .45);
      cursor: pointer; pointer-events: auto;
      transition: background .16s ease, border-color .16s ease;
    }
    .ytub-fallback:hover { background: #272727; border-color: #454545; }
    .ytub-fallback:focus-visible { outline: 2px solid #3ea6ff; outline-offset: 2px; }
    :host(.ytub-open) .ytub-fallback { opacity: 0; pointer-events: none; }
    :host(.ytub-deferred-open) .ytub-fallback { opacity: 0; pointer-events: none; }
    :host(.ytub-downloads-open) .ytub-fallback { opacity: 0; pointer-events: none; }

    @media (prefers-reduced-motion: reduce) {
      .ytub-backdrop, .ytub-sheet, .ytub-toast { transition-duration: .08s; }
      .ytub-switch span { transition-duration: 0s; }
    }

    .ytub-settings-item {
      display: flex; align-items: center; gap: 24px;
      height: 48px; padding: 0 24px; margin: 2px 12px;
      border-radius: 10px; color: #f1f1f1;
      font-family: Roboto, "Segoe UI", Arial, sans-serif;
      font-size: 14px; line-height: 20px;
      cursor: pointer; user-select: none;
      transition: background .15s ease;
    }
    .ytub-settings-item:hover { background: rgba(255, 255, 255, .08); }
    .ytub-settings-item:focus-visible { outline: 2px solid #3ea6ff; outline-offset: -2px; }
    .ytub-settings-icon { width: 24px; height: 24px; flex: 0 0 24px; display: grid; place-items: center; color: #f1f1f1; }
    .ytub-settings-label { flex: 1 1 auto; min-width: 0; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
    .ytub-settings-dot { width: 6px; height: 6px; flex: 0 0 6px; border-radius: 50%; background: #5fa97c; }

    .ytub-dl-backdrop {
      position: fixed;
      inset: 0;
      background: rgba(0, 0, 0, .52);
      opacity: 0;
      visibility: hidden;
      transition: opacity .18s ease, visibility .18s ease;
      pointer-events: none;
    }
    :host(.ytub-downloads-open) .ytub-dl-backdrop {
      opacity: 1;
      visibility: visible;
      pointer-events: auto;
    }

    .ytub-dl-sheet {
      position: fixed;
      top: 0;
      right: 0;
      bottom: 0;
      width: min(540px, 94vw);
      display: flex;
      flex-direction: column;
      background: #212121;
      color: #f1f1f1;
      border-left: 1px solid #303030;
      box-shadow: 0 12px 40px rgba(0, 0, 0, .55);
      transform: translateX(102%);
      visibility: hidden;
      transition: transform .2s cubic-bezier(.2, 0, 0, 1), visibility .2s;
      pointer-events: none;
      font-family: Roboto, "Segoe UI", Arial, sans-serif;
    }
    :host(.ytub-downloads-open) .ytub-dl-sheet {
      transform: translateX(0);
      visibility: visible;
      pointer-events: auto;
    }

    .ytub-dl-body { padding: 0 20px 24px; }
    .ytub-dl-list { display: flex; flex-direction: column; gap: 10px; padding: 16px 0 8px; }

    .ytub-dl-card {
      grid-template-columns: 148px minmax(0, 1fr) auto;
    }
    .ytub-dl-actions { display: flex; align-items: center; gap: 6px; }
    .ytub-dl-play {
      display: inline-flex; align-items: center; gap: 5px;
      height: 30px; padding: 0 12px;
      border-radius: 15px;
      background: #f1f1f1; color: #0f0f0f;
      font-size: 11.5px; font-weight: 500; cursor: pointer;
      white-space: nowrap;
    }
    .ytub-dl-play svg { width: 15px; height: 15px; }
    .ytub-dl-play:hover { background: #fff; }
    .ytub-dl-play:focus-visible { outline: 2px solid #3ea6ff; outline-offset: 2px; }

    .ytub-dl-resume {
      height: 30px; padding: 0 11px;
      border: 1px solid #303030; border-radius: 15px;
      background: #272727; color: #f1f1f1;
      font-size: 11.5px; cursor: pointer; white-space: nowrap;
    }
    .ytub-dl-resume:hover { background: #303030; border-color: #454545; }

    .ytub-dl-status { margin-top: 4px; font-size: 11px; line-height: 15px; color: #c9a227; }
    .ytub-dl-card[data-status="error"] .ytub-dl-status { color: #c96a6a; }
    .ytub-dl-card[data-status="skipped_too_large"] .ytub-dl-status { color: #c96a6a; }
    .ytub-dl-info { margin-top: 5px; font-size: 10.5px; line-height: 14px; color: #8f8f8f; }

    .ytub-dl-active { display: flex; flex-direction: column; gap: 8px; padding: 4px 0 8px; }
    .ytub-dl-active:empty { display: none; }
    .ytub-dl-activeitem {
      padding: 10px 12px;
      border: 1px solid #303030; border-radius: 10px;
      background: #1b1b1b;
    }
    .ytub-dl-activehead { display: flex; align-items: center; gap: 10px; }
    .ytub-dl-activetitle {
      flex: 1 1 auto; min-width: 0;
      font-size: 12.5px; line-height: 17px; color: #f1f1f1;
      white-space: nowrap; overflow: hidden; text-overflow: ellipsis;
    }
    .ytub-dl-activepct {
      flex: 0 0 auto;
      font-size: 11.5px; color: #aaa; font-variant-numeric: tabular-nums;
    }
    .ytub-dl-activebar {
      height: 3px; margin-top: 8px;
      border-radius: 2px; background: #3a3a3a; overflow: hidden;
    }
    .ytub-dl-activebar span { display: block; height: 100%; background: #ff0000; }
    .ytub-dl-activemeta {
      display: flex; align-items: center; gap: 8px;
      margin-top: 6px; font-size: 10.5px; color: #8f8f8f;
      font-variant-numeric: tabular-nums;
    }
    .ytub-dl-cancel {
      margin-left: auto;
      height: 24px; padding: 0 9px;
      border: 1px solid #303030; border-radius: 6px;
      background: #272727; color: #ddd;
      font-size: 10.5px; cursor: pointer;
    }
    .ytub-dl-cancel:hover { background: #3a3a3a; color: #fff; }
    .ytub-dl-cancel:focus-visible { outline: 2px solid #3ea6ff; outline-offset: 2px; }

    @media (max-width: 560px) {
      .ytub-dl-card { grid-template-columns: 112px minmax(0, 1fr) auto; }
    }
  `;

  function post(message) {
    try {
      if (window.chrome && window.chrome.webview && window.chrome.webview.postMessage) {
        window.chrome.webview.postMessage(message);
      }
    } catch {
      /* host is optional outside the app */
    }
  }

  function isVisible(element) {
    if (!element || !element.isConnected) {
      return false;
    }
    try {
      return element.getClientRects().length > 0 && getComputedStyle(element).visibility !== 'hidden';
    } catch {
      return false;
    }
  }

  function ensureMenuStyle() {
    if (document.getElementById('ytub-menu-css')) {
      return;
    }
    const style = document.createElement('style');
    style.id = 'ytub-menu-css';
    style.textContent = `
      .ytub-settings-item {
        display: flex; align-items: center; gap: 24px;
        height: 48px; padding: 0 24px; margin: 2px 12px;
        border-radius: 10px; color: #f1f1f1;
        font-family: Roboto, "Segoe UI", Arial, sans-serif;
        font-size: 14px; line-height: 20px;
        cursor: pointer; user-select: none;
        transition: background .15s ease;
      }
      .ytub-settings-item:hover { background: rgba(255, 255, 255, .08); }
      .ytub-settings-item:focus-visible { outline: 2px solid #3ea6ff; outline-offset: -2px; }
      .ytub-settings-icon { width: 24px; height: 24px; flex: 0 0 24px; display: grid; place-items: center; color: #f1f1f1; }
      .ytub-settings-label { flex: 1 1 auto; min-width: 0; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
      .ytub-settings-dot { width: 6px; height: 6px; flex: 0 0 6px; border-radius: 50%; background: #5fa97c; }

      .ytub-defer-action {
        display: inline-flex; align-items: center; gap: 6px;
        height: 36px; margin-left: 8px; padding: 0 16px;
        border: 0; border-radius: 18px;
        background: rgba(255, 255, 255, .1); color: #f1f1f1;
        font-family: Roboto, "Segoe UI", Arial, sans-serif;
        font-size: 14px; font-weight: 500; line-height: 36px;
        white-space: nowrap; cursor: pointer; user-select: none;
        transition: background .15s ease, color .15s ease;
        vertical-align: middle;
      }
      .ytub-defer-action:hover { background: rgba(255, 255, 255, .2); }
      .ytub-defer-action:focus-visible { outline: 2px solid #3ea6ff; outline-offset: 2px; }
      .ytub-defer-action[data-active="true"] { background: rgba(255, 255, 255, .18); }
      .ytub-defer-action svg { width: 20px; height: 20px; flex: 0 0 20px; }

      .ytub-deferred-guide {
        display: flex; align-items: center; gap: 24px;
        height: 40px; padding: 0 12px; margin: 1px 12px;
        border-radius: 10px; color: #f1f1f1;
        font-family: Roboto, "Segoe UI", Arial, sans-serif;
        font-size: 14px; line-height: 20px;
        cursor: pointer; user-select: none;
        transition: background .15s ease;
      }
      .ytub-deferred-guide:hover { background: rgba(255, 255, 255, .08); }
      .ytub-deferred-guide:focus-visible { outline: 2px solid #3ea6ff; outline-offset: -2px; }
      .ytub-deferred-guide-icon {
        width: 24px; height: 24px; flex: 0 0 24px;
        display: grid; place-items: center; color: #f1f1f1;
      }
      .ytub-deferred-guide-icon svg { width: 22px; height: 22px; }
      .ytub-deferred-guide-label {
        flex: 1 1 auto; min-width: 0;
        white-space: nowrap; overflow: hidden; text-overflow: ellipsis;
      }
      .ytub-deferred-guide-count {
        flex: 0 0 auto; min-width: 18px;
        font-size: 12px; color: #aaa; text-align: right;
        font-variant-numeric: tabular-nums;
      }
      .ytub-deferred-guide-count[data-active="true"] { color: #f1f1f1; }

      .ytub-deferred-mini {
        position: relative;
        display: flex; flex-direction: column; align-items: center;
        gap: 6px; width: 100%; padding: 16px 0 8px;
        border-radius: 10px; color: #f1f1f1;
        font-family: Roboto, "Segoe UI", Arial, sans-serif;
        cursor: pointer; user-select: none;
        transition: background .15s ease;
      }
      .ytub-deferred-mini:hover { background: rgba(255, 255, 255, .08); }
      .ytub-deferred-mini:focus-visible { outline: 2px solid #3ea6ff; outline-offset: -2px; }
      .ytub-deferred-mini-icon {
        position: relative; width: 24px; height: 24px;
        display: grid; place-items: center;
      }
      .ytub-deferred-mini-icon svg { width: 22px; height: 22px; }
      .ytub-deferred-mini-count {
        position: absolute; top: -5px; right: -8px;
        min-width: 14px; height: 14px; padding: 0 3px;
        border-radius: 7px; background: #ff0000; color: #fff;
        font-size: 9px; line-height: 14px; text-align: center;
        font-variant-numeric: tabular-nums;
      }
      .ytub-deferred-mini-label {
        max-width: 68px;
        font-size: 10px; line-height: 12px;
        white-space: nowrap; overflow: hidden; text-overflow: ellipsis;
      }

      .ytub-quality-menu {
        position: fixed;
        z-index: 2147483647;
        width: 214px;
        padding: 6px;
        border: 1px solid #3d3d3d;
        border-radius: 12px;
        background: #282828;
        box-shadow: 0 12px 32px rgba(0, 0, 0, .55);
        font-family: Roboto, "Segoe UI", Arial, sans-serif;
        color: #f1f1f1;
      }
      .ytub-quality-head {
        padding: 6px 10px 8px;
        font-size: 11px; color: #aaa;
      }
      .ytub-quality-item {
        display: flex; align-items: center; gap: 10px;
        width: 100%; padding: 8px 10px;
        border: 0; border-radius: 8px;
        background: none; color: #f1f1f1;
        text-align: left; cursor: pointer;
      }
      .ytub-quality-item:hover { background: rgba(255, 255, 255, .1); }
      .ytub-quality-item:focus-visible { outline: 2px solid #3ea6ff; outline-offset: -2px; }
      .ytub-quality-item[data-ready="true"] { opacity: .75; }
      .ytub-quality-text { flex: 1 1 auto; min-width: 0; }
      .ytub-quality-title { display: block; font-size: 13px; line-height: 17px; font-weight: 500; }
      .ytub-quality-desc { display: block; margin-top: 1px; font-size: 10.5px; line-height: 14px; color: #aaa; }
      .ytub-quality-item[data-warn="true"] .ytub-quality-desc { color: #c9a227; }
      .ytub-quality-mark {
        flex: 0 0 auto;
        font-size: 10.5px; color: #8f8f8f;
      }
      .ytub-quality-item[data-ready="true"] .ytub-quality-mark { color: #5fa97c; }

      .ytub-quality-menu[data-compact="true"] {
        width: 176px;
        padding: 5px;
        border-radius: 10px;
      }
      .ytub-quality-menu[data-compact="true"] .ytub-quality-head {
        padding: 4px 9px 6px;
        font-size: 10.5px;
      }
      .ytub-quality-menu[data-compact="true"] .ytub-quality-item {
        padding: 7px 9px;
        gap: 8px;
      }
      .ytub-quality-menu[data-compact="true"] .ytub-quality-title { font-size: 13px; }

      .ytub-thumb-host { position: relative; isolation: isolate; }
      .ytub-card { isolation: isolate; }
      .ytub-card.ytub-card-hover { z-index: 5; }
      .ytub-card-actions {
        position: absolute;
        right: auto;
        bottom: auto;
        left: 0;
        top: 0;
        z-index: 2147483000;
        display: flex;
        align-items: center;
        gap: 6px;
        opacity: 0;
        pointer-events: none;
        transition: opacity .15s ease;
        isolation: isolate;
      }
      .ytub-card-actions[data-duration="true"] { bottom: auto; }
      .ytub-card:hover .ytub-card-actions,
      .ytub-card:focus-within .ytub-card-actions,
      .ytub-card.ytub-card-hover .ytub-card-actions,
      .ytub-thumb-host:hover > .ytub-card-actions,
      .ytub-thumb-host:focus-within > .ytub-card-actions {
        opacity: 1;
        pointer-events: auto;
      }
      .ytub-card-btn {
        position: relative;
        display: grid;
        place-items: center;
        width: 30px;
        height: 30px;
        padding: 0;
        border: 1px solid rgba(255, 255, 255, .28);
        border-radius: 50%;
        background: rgba(15, 15, 15, .82);
        color: #fff;
        cursor: pointer;
        user-select: none;
        box-shadow: 0 2px 8px rgba(0, 0, 0, .45);
        transition: background .15s ease, color .15s ease, border-color .15s ease;
      }
      .ytub-card-btn:hover { background: rgba(255, 255, 255, .18); }
      .ytub-card-btn:focus-visible { outline: 2px solid #3ea6ff; outline-offset: 2px; }
      .ytub-card-btn[data-active="true"] {
        background: #fff;
        border-color: #fff;
        color: #0f0f0f;
      }
      .ytub-card-btn svg { width: 18px; height: 18px; }
      .ytub-card-btn[data-ready="true"]::after {
        content: '';
        position: absolute;
        right: 1px;
        bottom: 1px;
        width: 8px;
        height: 8px;
        border-radius: 50%;
        background: #5fa97c;
        border: 1.5px solid #0f0f0f;
      }

      .ytub-card-menu-item {
        display: flex;
        align-items: center;
        gap: 16px;
        width: 100%;
        box-sizing: border-box;
        height: 40px;
        padding: 0 16px;
        color: #f1f1f1;
        font-family: Roboto, "Segoe UI", Arial, sans-serif;
        font-size: 14px;
        line-height: 20px;
        cursor: pointer;
        user-select: none;
        white-space: nowrap;
      }
      .ytub-card-menu-item:hover { background: rgba(255, 255, 255, .1); }
      .ytub-card-menu-item:focus-visible { outline: 2px solid #3ea6ff; outline-offset: -2px; }
      .ytub-card-menu-icon {
        flex: 0 0 24px;
        width: 24px;
        height: 24px;
        display: grid;
        place-items: center;
      }
      .ytub-card-menu-icon svg { width: 22px; height: 22px; }
      .ytub-card-menu-label {
        flex: 1 1 auto;
        min-width: 0;
        overflow: hidden;
        text-overflow: ellipsis;
      }
    `;
    (document.head || document.documentElement).appendChild(style);
  }

  function createMenuElement() {
    const item = document.createElement('div');
    item.id = MENU_ID;
    item.className = 'ytub-settings-item';
    item.setAttribute('role', 'button');
    item.setAttribute('tabindex', '0');
    item.setAttribute('aria-label', 'YtUnblock — настройки обхода');

    const icon = document.createElement('span');
    icon.className = 'ytub-settings-icon';
    icon.appendChild(svgIcon('gear', 18));

    const label = document.createElement('span');
    label.className = 'ytub-settings-label';
    label.textContent = 'YtUnblock';

    const dot = document.createElement('span');
    dot.className = 'ytub-settings-dot';
    dot.id = 'ytub-menu-dot';

    item.append(icon, label, dot);

    const activate = (event) => {
      event.preventDefault();
      event.stopPropagation();
      open();
    };
    item.addEventListener('click', activate);
    item.addEventListener('keydown', (event) => {
      if (event.key === 'Enter' || event.key === ' ') {
        activate(event);
      }
    });

    return item;
  }

  function candidateContainers() {
    const found = [];
    for (const selector of MENU_SELECTORS) {
      for (const element of document.querySelectorAll(selector)) {
        if (element && !found.some((entry) => entry.element === element)) {
          found.push({ element, visible: isVisible(element) });
        }
      }
    }
    return found;
  }

  function injectMenu() {
    if (!document.body) {
      return;
    }

    if (host && !host.isConnected) {
      host = null;
      shadow = null;
      ensureRoot();
    }

    ensureMenuStyle();
    const containers = candidateContainers();
    if (containers.length === 0) {
      state.menuFound = false;
      syncFallback();
      return;
    }

    const visible = containers.find((entry) => entry.visible);
    const target = (visible || containers[0]).element;
    let item = document.getElementById(MENU_ID);

    if (!item) {
      item = createMenuElement();
      target.appendChild(item);
    } else if (item.parentElement !== target) {
      target.appendChild(item);
    }

    state.menuFound = isVisible(item);
    syncFallback();
    updateMenuDot();
  }

  function updateMenuDot() {
    const dot = document.getElementById('ytub-menu-dot');
    if (!dot) {
      return;
    }
    const kind = state.data && state.data.status ? state.data.status.kind : 'off';
    dot.style.background =
      kind === 'ready' ? '#5fa97c' :
      kind === 'busy' ? '#c9a227' :
      (kind === 'error' || kind === 'conflict') ? '#c96a6a' : '#8a8a8a';
  }

  function syncFallback() {
    if (!fallback) {
      return;
    }
    fallback.style.display = state.fallbackEligible && !state.menuFound ? 'grid' : 'none';
  }

  function currentVideoId() {
    if (location.pathname !== '/watch') {
      return '';
    }
    try {
      return new URL(location.href).searchParams.get('v') || '';
    } catch {
      return '';
    }
  }

  function deferredItems() {
    const deferred = state.data && state.data.deferred;
    return deferred && Array.isArray(deferred.items) ? deferred.items : [];
  }

  function deferredCount() {
    const deferred = state.data && state.data.deferred;
    if (deferred && typeof deferred.count === 'number') {
      return deferred.count;
    }
    return deferredItems().length;
  }

  function findDeferredItem(videoId) {
    if (!videoId) {
      return null;
    }
    return deferredItems().find((item) => item && item.videoId === videoId) || null;
  }

  function textOf(selectors) {
    for (const selector of selectors) {
      const element = document.querySelector(selector);
      const text = element && element.textContent ? element.textContent.replace(/\s+/g, ' ').trim() : '';
      if (text) {
        return text;
      }
    }
    return '';
  }

  function formatDuration(value) {
    const seconds = Math.max(0, Math.round(Number(value) || 0));
    const hours = Math.floor(seconds / 3600);
    const minutes = Math.floor((seconds % 3600) / 60);
    const rest = seconds % 60;
    return hours > 0
      ? `${hours}:${String(minutes).padStart(2, '0')}:${String(rest).padStart(2, '0')}`
      : `${minutes}:${String(rest).padStart(2, '0')}`;
  }

  function collectVideoInfo(videoId) {
    const video = document.querySelector('video.html5-main-video') || document.querySelector('video');
    const duration = video && Number.isFinite(video.duration) ? Math.max(0, video.duration) : 0;
    const position = video && Number.isFinite(video.currentTime) ? Math.max(0, video.currentTime) : 0;
    const title = textOf([
      'ytd-watch-metadata h1 yt-formatted-string',
      'ytd-watch-metadata #title h1',
      'h1.ytd-watch-metadata',
      'h1.title'
    ]) || document.title.replace(/\s*-\s*YouTube\s*$/i, '').trim();
    const channel = textOf([
      'ytd-watch-metadata #owner #channel-name a',
      '#owner #channel-name a',
      '#channel-name a'
    ]);

    return {
      videoId,
      title,
      channel,
      thumbnailUrl: `https://i.ytimg.com/vi/${videoId}/mqdefault.jpg`,
      durationSec: duration,
      lastPositionSec: position,
      // Adding a video that happens to be open at 60% is not "watched": only
      // real playback time accumulated by the progress tracker counts.
      watchedSec: 0
    };
  }

  function toggleDeferCurrent() {
    const videoId = currentVideoId();
    if (!videoId) {
      return false;
    }

    if (findDeferredItem(videoId)) {
      post({ type: 'ytunblock:deferred', op: 'remove', videoId });
      return true;
    }

    post({ type: 'ytunblock:deferred', op: 'add', video: collectVideoInfo(videoId) });
    return true;
  }

  function createDeferAction() {
    const button = document.createElement('button');
    button.id = DEFER_ACTION_ID;
    button.type = 'button';
    button.className = 'ytub-defer-action';
    button.setAttribute('aria-label', 'Отложить');

    const icon = document.createElement('span');
    icon.className = 'ytub-defer-icon';
    icon.appendChild(svgIcon('defer', 20));

    const label = document.createElement('span');
    label.className = 'ytub-defer-label';
    label.textContent = 'Отложить';

    button.append(icon, label);
    button.addEventListener('click', (event) => {
      event.preventDefault();
      event.stopPropagation();
      toggleDeferCurrent();
    });
    return button;
  }

  function renderDeferAction() {
    if (!deferActionButton) {
      return;
    }
    const active = !!findDeferredItem(currentVideoId());
    deferActionButton.dataset.active = active ? 'true' : 'false';
    const label = deferActionButton.querySelector('.ytub-defer-label');
    if (label) {
      label.textContent = active ? 'Убрать' : 'Отложить';
    }
    const icon = deferActionButton.querySelector('.ytub-defer-icon');
    if (icon) {
      icon.textContent = '';
      icon.appendChild(svgIcon(active ? 'check' : 'defer', 20));
    }
    const text = active ? 'Убрать из отложенных' : 'Отложить';
    deferActionButton.setAttribute('aria-label', text);
    deferActionButton.title = text;
  }

  function injectDeferAction() {
    if (!document.body) {
      return;
    }

    ensureMenuStyle();
    const videoId = currentVideoId();
    let button = document.getElementById(DEFER_ACTION_ID);

    if (!videoId) {
      if (button) {
        button.remove();
      }
      deferActionButton = null;
      state.deferActionFound = false;
      syncDeferFallback();
      return;
    }

    let target = null;
    for (const selector of ACTION_SELECTORS) {
      target = Array.from(document.querySelectorAll(selector)).find(isVisible) || null;
      if (target) {
        break;
      }
    }

    if (!target) {
      if (button) {
        button.remove();
      }
      deferActionButton = null;
      state.deferActionFound = false;
      syncDeferFallback();
      return;
    }

    if (!button) {
      button = createDeferAction();
    }
    deferActionButton = button;
    if (button.parentElement !== target) {
      target.appendChild(button);
    }

    state.deferActionFound = isVisible(button);
    renderDeferAction();
    syncDeferFallback();
  }

  function createGuideItem() {
    const item = document.createElement('div');
    item.id = DEFER_GUIDE_ID;
    item.className = 'ytub-deferred-guide';
    item.setAttribute('role', 'button');
    item.setAttribute('tabindex', '0');
    item.setAttribute('aria-label', 'Отложенные');

    const icon = document.createElement('span');
    icon.className = 'ytub-deferred-guide-icon';
    icon.appendChild(svgIcon('defer', 22));

    const label = document.createElement('span');
    label.className = 'ytub-deferred-guide-label';
    label.textContent = 'Отложенные';

    const count = document.createElement('span');
    count.className = 'ytub-deferred-guide-count';
    count.id = 'ytub-deferred-guide-count';
    count.textContent = '0';

    item.append(icon, label, count);

    const activate = (event) => {
      event.preventDefault();
      event.stopPropagation();
      openDeferred();
    };
    item.addEventListener('click', activate);
    item.addEventListener('keydown', (event) => {
      if (event.key === 'Enter' || event.key === ' ') {
        activate(event);
      }
    });
    return item;
  }

  function createMiniGuideItem() {
    const item = document.createElement('div');
    item.id = DEFER_MINI_ID;
    item.className = 'ytub-deferred-mini';
    item.setAttribute('role', 'button');
    item.setAttribute('tabindex', '0');
    item.setAttribute('aria-label', 'Отложенные');

    const icon = document.createElement('span');
    icon.className = 'ytub-deferred-mini-icon';
    icon.appendChild(svgIcon('defer', 22));

    const count = document.createElement('span');
    count.className = 'ytub-deferred-mini-count';
    count.id = 'ytub-deferred-mini-count';
    count.textContent = '0';
    count.style.display = 'none';
    icon.appendChild(count);

    const label = document.createElement('span');
    label.className = 'ytub-deferred-mini-label';
    label.textContent = 'Отложенные';

    item.append(icon, label);

    const activate = (event) => {
      event.preventDefault();
      event.stopPropagation();
      openDeferred();
    };
    item.addEventListener('click', activate);
    item.addEventListener('keydown', (event) => {
      if (event.key === 'Enter' || event.key === ' ') {
        activate(event);
      }
    });
    return item;
  }

  function injectGuideItem() {
    if (!document.body) {
      return;
    }

    ensureMenuStyle();
    const item = document.getElementById(DEFER_GUIDE_ID) || createGuideItem();
    const entries = Array.from(document.querySelectorAll('ytd-guide-entry-renderer')).filter(isVisible);
    const history = entries.find((entry) =>
      entry.querySelector('a[href*="/feed/history"]') || /История/i.test(entry.textContent || ''));
    const watchLater = entries.find((entry) =>
      entry.querySelector('a[href*="list=WL"]') || /Смотреть позже/i.test(entry.textContent || ''));

    if (history && history.parentElement) {
      if (history.nextElementSibling !== item) {
        history.insertAdjacentElement('afterend', item);
      }
    } else if (watchLater && watchLater.parentElement) {
      if (watchLater.previousElementSibling !== item) {
        watchLater.insertAdjacentElement('beforebegin', item);
      }
    } else {
      const container = GUIDE_SELECTORS
        .map((selector) => Array.from(document.querySelectorAll(selector)).find(isVisible))
        .find(Boolean);
      if (container) {
        if (item.parentElement !== container) {
          container.appendChild(item);
        }
      } else if (item.parentElement) {
        item.remove();
      }
    }

    const mini = document.getElementById(DEFER_MINI_ID) || createMiniGuideItem();
    const miniEntries = Array.from(
      document.querySelectorAll('ytd-mini-guide-renderer ytd-mini-guide-entry-renderer')
    ).filter(isVisible);
    const miniHistory = miniEntries.find((entry) =>
      entry.querySelector('a[href*="/feed/history"]') || /История/i.test(entry.textContent || ''));
    const miniLater = miniEntries.find((entry) =>
      entry.querySelector('a[href*="list=WL"]') || /Смотреть позже/i.test(entry.textContent || ''));

    if (miniHistory && miniHistory.parentElement) {
      if (miniHistory.nextElementSibling !== mini) {
        miniHistory.insertAdjacentElement('afterend', mini);
      }
    } else if (miniLater && miniLater.parentElement) {
      if (miniLater.previousElementSibling !== mini) {
        miniLater.insertAdjacentElement('beforebegin', mini);
      }
    } else {
      const miniContainer = Array.from(
        document.querySelectorAll('ytd-mini-guide-renderer #items, ytd-mini-guide-renderer')
      ).find(isVisible);
      if (miniContainer) {
        if (mini.parentElement !== miniContainer) {
          miniContainer.appendChild(mini);
        }
      } else if (mini.parentElement) {
        mini.remove();
      }
    }
  }

  function syncDeferFallback() {
    if (!shadow) {
      return;
    }
    const button = shadow.getElementById('ytub-deferred-fallback');
    if (!button) {
      return;
    }
    const videoId = currentVideoId();
    const show = !!videoId && !state.deferActionFound;
    button.classList.toggle('ytub-show', show);
    if (!show) {
      return;
    }
    const active = !!findDeferredItem(videoId);
    const label = active ? 'Убрать из отложенных' : 'Отложить это видео';
    if (button.firstChild && button.firstChild.nodeType === Node.TEXT_NODE) {
      button.firstChild.nodeValue = label;
    }
  }

  function renderDeferredCount() {
    const count = deferredCount();
    if (shadow) {
      const total = shadow.getElementById('ytub-deferred-count');
      if (total) {
        total.textContent = `${count} видео`;
      }
      const chip = shadow.getElementById('ytub-deferred-chip-text');
      if (chip) {
        chip.textContent = String(count);
      }
    }

    const guideCount = document.getElementById('ytub-deferred-guide-count');
    if (guideCount) {
      guideCount.textContent = String(count);
      guideCount.dataset.active = count > 0 ? 'true' : 'false';
    }

    const miniCount = document.getElementById('ytub-deferred-mini-count');
    if (miniCount) {
      miniCount.textContent = String(count);
      miniCount.style.display = count > 0 ? 'block' : 'none';
    }
  }

  function downloadStageText(item) {
    const percent = Math.max(0, Math.min(100, Math.round(Number(item && item.percent) || 0)));
    const phase = String((item && item.phase) || '');
    if (phase === 'merging') {
      return 'Склеиваю…';
    }
    if (phase === 'audio') {
      return `Аудио · ${percent}%`;
    }
    return `Скачивается ${percent}%`;
  }

  function deferredDownloadState(item) {
    const download = item && item.download;
    if (!download || !download.status) {
      return null;
    }

    const quality = download.quality ? ` · ${download.quality}p` : '';
    switch (download.status) {
      case 'queued':
        return { status: 'queued', text: `В очереди${quality}`, retryable: false, title: '' };
      case 'downloading': {
        const speed = download.phase === 'merging' || !download.speed ? '' : ` · ${download.speed}`;
        return {
          status: 'downloading',
          text: `${downloadStageText(download)}${quality}${speed}`,
          retryable: false,
          title: download.phase === 'merging' ? 'Идёт склейка видео и звука' : ''
        };
      }
      case 'ready':
        return {
          status: 'ready',
          text: `Готово${quality}${download.sizeLabel ? ` · ${download.sizeLabel}` : ''}`,
          retryable: false,
          title: ''
        };
      case 'too_large':
        return {
          status: 'too_large',
          text: `Слишком большое, не скачано${quality}`,
          retryable: true,
          title: 'Файл больше лимита из настроек'
        };
      case 'error':
        return {
          status: 'error',
          text: `Не скачалось, можно повторить${quality}`,
          retryable: true,
          title: String(download.error || '')
        };
      default:
        return null;
    }
  }

  function renderDeferredList() {
    if (!deferredList) {
      return;
    }

    const items = state.emptyPreview ? [] : deferredItems();
    const signature = (state.emptyPreview ? 'empty|' : '') + items
      .map((item) => `${item.videoId}:${item.watchedSec || 0}:${item.durationSec || 0}:${item.title || ''}:` +
        `${item.download ? item.download.status : ''}:${item.download ? item.download.quality || 0 : 0}:` +
        `${item.download ? item.download.percent || 0 : 0}:${item.download ? item.download.phase || '' : ''}:` +
        `${item.download ? item.download.speed || '' : ''}:${item.download ? item.download.sizeLabel || '' : ''}`)
      .join('|');
    if (deferredList.dataset.signature === signature) {
      return;
    }
    deferredList.dataset.signature = signature;
    deferredList.textContent = '';

    if (items.length === 0) {
      const empty = h('div', { class: 'ytub-def-empty' }, [
        h('div', { class: 'ytub-def-empty-icon' }, [svgIcon('defer', 28)]),
        h('div', { class: 'ytub-def-empty-title', text: 'Здесь пока пусто' }),
        h('p', {
          class: 'ytub-def-empty-text',
          text: 'Откладывайте видео, и они исчезнут, как только вы их посмотрите'
        })
      ]);
      deferredList.appendChild(empty);
      return;
    }

    for (const item of items) {
      const videoId = String(item.videoId || '');
      const title = String(item.title || 'Видео');
      const channel = String(item.channel || '');
      const duration = Number(item.durationSec) || 0;
      const watched = Number(item.watchedSec) || 0;
      const progress = duration > 0 ? Math.max(0, Math.min(100, Math.round((watched / duration) * 100))) : 0;

      const card = h('article', {
        class: 'ytub-def-card',
        role: 'button',
        tabindex: '0',
        'data-id': videoId,
        'aria-label': title
      });

      const thumbWrap = h('div', { class: 'ytub-def-thumbwrap' });
      const thumb = document.createElement('img');
      thumb.className = 'ytub-def-thumb';
      thumb.src = String(item.thumbnailUrl || `https://i.ytimg.com/vi/${videoId}/mqdefault.jpg`);
      thumb.alt = '';
      thumb.loading = 'lazy';
      thumb.addEventListener('error', () => {
        thumb.style.visibility = 'hidden';
      });
      thumbWrap.appendChild(thumb);
      if (duration > 0) {
        thumbWrap.appendChild(h('span', { class: 'ytub-def-dur', text: formatDuration(duration) }));
      }

      const meta = h('div', { class: 'ytub-def-meta' }, [
        h('div', { class: 'ytub-def-title', text: title }),
        h('div', { class: 'ytub-def-channel', text: channel || 'YouTube' })
      ]);

      if (progress > 0) {
        const bar = h('span', { class: 'ytub-def-bar' }, [
          h('span', { style: `width:${progress}%` })
        ]);
        meta.appendChild(h('div', { class: 'ytub-def-progress' }, [
          h('span', { text: `Просмотрено ${progress}%` }),
          bar
        ]));
      } else {
        meta.appendChild(h('div', { class: 'ytub-def-progress' }, [
          h('span', { text: 'Ещё не смотрели' })
        ]));
      }

      const downloadState = deferredDownloadState(item);
      if (downloadState) {
        const line = h('div', {
          class: `ytub-def-dl ytub-def-dl-${downloadState.status}`,
          title: downloadState.title
        });
        line.appendChild(h('span', { class: 'ytub-def-dl-text', text: downloadState.text }));
        if (downloadState.retryable) {
          const retry = h('button', {
            class: 'ytub-def-retry',
            type: 'button',
            text: 'Повторить',
            'aria-label': `Повторить скачивание ${title}`
          });
          retry.addEventListener('click', (event) => {
            event.preventDefault();
            event.stopPropagation();
            post({ type: 'ytunblock:deferred', op: 'retry', videoId });
          });
          line.appendChild(retry);
        }
        meta.appendChild(line);
      }

      const remove = h('button', {
        class: 'ytub-def-remove',
        type: 'button',
        'aria-label': 'Удалить из отложенных',
        title: 'Удалить из отложенных'
      }, [svgIcon('trash', 18)]);
      remove.addEventListener('click', (event) => {
        event.preventDefault();
        event.stopPropagation();
        post({ type: 'ytunblock:deferred', op: 'remove', videoId });
      });

      card.append(thumbWrap, meta, remove);

      const openVideo = (event) => {
        if (event) {
          event.preventDefault();
          event.stopPropagation();
        }
        closeDeferred();
        post({ type: 'ytunblock:deferred', op: 'open', videoId });
      };
      card.addEventListener('click', openVideo);
      card.addEventListener('keydown', (event) => {
        if (event.key === 'Enter' || event.key === ' ') {
          openVideo(event);
        }
      });

      deferredList.appendChild(card);
    }
  }

  function showDeferredToast(video, filesDeleted, filesKept) {
    if (!deferredToast) {
      return;
    }
    deferredToastItem = video || null;
    if (deferredToastText) {
      deferredToastText.textContent = filesDeleted
        ? 'Просмотрено — файл удалён'
        : filesKept
          ? 'Просмотрено — скачанные файлы сохранены'
          : 'Просмотрено — убрано из отложенных';
    }
    deferredToast.classList.add('ytub-show');
    if (deferredToastTimer) {
      window.clearTimeout(deferredToastTimer);
    }
    deferredToastTimer = window.setTimeout(() => {
      deferredToastTimer = 0;
      if (deferredToast) {
        deferredToast.classList.remove('ytub-show');
      }
    }, 5000);
  }

  function hideDeferredToast() {
    if (deferredToastTimer) {
      window.clearTimeout(deferredToastTimer);
      deferredToastTimer = 0;
    }
    if (deferredToast) {
      deferredToast.classList.remove('ytub-show');
    }
  }

  function renderDeferredEvent() {
    const deferred = state.data && state.data.deferred;
    const event = deferred && deferred.event;
    if (!event || !event.at || event.at === state.lastDeferredEventAt) {
      return;
    }
    state.lastDeferredEventAt = event.at;
    if (event.kind === 'watched' && event.video) {
      showDeferredToast(event.video, !!event.filesDeleted, !!event.filesKept);
    }
  }

  function renderDeferred() {
    renderDeferredCount();
    renderDeferAction();
    renderDeferredList();
    renderDeferredEvent();
    syncDeferFallback();
  }

  function openDeferred() {
    ensureRoot();
    if (!host || !deferredSheet) {
      return;
    }
    if (state.open) {
      close();
    }
    if (state.downloadsOpen) {
      closeDownloads();
    }
    if (state.deferredOpen) {
      return;
    }

    state.emptyPreview = false;
    state.deferredOpen = true;
    state.lastFocus = document.activeElement;
    renderDeferredList();
    host.classList.add('ytub-deferred-open');
    deferredSheet.setAttribute('aria-hidden', 'false');
    post({ type: 'ytunblock:hello' });
    const closeButton = shadow.getElementById('ytub-deferred-close');
    if (closeButton) {
      closeButton.focus({ preventScroll: true });
    }
  }

  function closeDeferred() {
    if (!host || !state.deferredOpen) {
      return;
    }
    state.deferredOpen = false;
    host.classList.remove('ytub-deferred-open');
    if (deferredSheet) {
      deferredSheet.setAttribute('aria-hidden', 'true');
    }
    if (state.lastFocus && state.lastFocus.isConnected && typeof state.lastFocus.focus === 'function') {
      try {
        state.lastFocus.focus({ preventScroll: true });
      } catch {
        /* ignore */
      }
    }
  }

  // ---------------------------------------------------------------------
  // Downloads: action button, quality menu, panel progress, local files
  // ---------------------------------------------------------------------

  function downloadItems() {
    const downloads = state.data && state.data.downloads;
    return downloads && Array.isArray(downloads.items) ? downloads.items : [];
  }

  function downloadCount() {
    const downloads = state.data && state.data.downloads;
    if (downloads && typeof downloads.count === 'number') {
      return downloads.count;
    }
    return downloadItems().filter((item) => item && item.status === 'ready').length;
  }

  function downloadTotalBytes() {
    const downloads = state.data && state.data.downloads;
    if (downloads && typeof downloads.totalBytes === 'number') {
      return downloads.totalBytes;
    }
    return downloadItems()
      .filter((item) => item && item.status === 'ready')
      .reduce((sum, item) => sum + (Number(item.bytes) || 0), 0);
  }

  function currentDownloads() {
    const videoId = currentVideoId();
    if (!videoId) {
      return [];
    }
    return downloadItems().filter((item) => item && item.videoId === videoId);
  }

  function findDownload(videoId, quality) {
    if (!videoId) {
      return null;
    }
    return downloadItems().find(
      (item) => item && item.videoId === videoId && Number(item.quality) === Number(quality)
    ) || null;
  }

  function formatBytes(value) {
    const bytes = Math.max(0, Number(value) || 0);
    if (bytes < 1024) {
      return `${bytes} Б`;
    }
    if (bytes < 1024 * 1024) {
      return `${Math.round(bytes / 1024)} КБ`;
    }
    if (bytes < 1024 * 1024 * 1024) {
      return `${(bytes / (1024 * 1024)).toFixed(1).replace('.', ',')} МБ`;
    }
    return `${(bytes / (1024 * 1024 * 1024)).toFixed(2).replace('.', ',')} ГБ`;
  }

  function formatDate(value) {
    if (!value) {
      return '';
    }
    const date = new Date(value);
    if (!Number.isFinite(date.getTime())) {
      return '';
    }
    return date.toLocaleDateString('ru-RU', { day: '2-digit', month: '2-digit', year: 'numeric' });
  }

  function createDownloadAction() {
    const button = document.createElement('button');
    button.id = DL_ACTION_ID;
    button.type = 'button';
    button.className = 'ytub-defer-action ytub-download-action';
    button.setAttribute('aria-label', 'Скачать');

    const icon = document.createElement('span');
    icon.className = 'ytub-dl-icon';
    icon.appendChild(svgIcon('download', 20));

    const label = document.createElement('span');
    label.className = 'ytub-dl-label';
    label.textContent = 'Скачать';

    button.append(icon, label);
    button.addEventListener('click', (event) => {
      event.preventDefault();
      event.stopPropagation();
      toggleQualityMenu(button);
    });
    return button;
  }

  function renderDownloadAction() {
    if (!downloadActionButton) {
      return;
    }

    const items = currentDownloads();
    const active = items.find((item) => item.status === 'downloading');
    const queued = items.find((item) => item.status === 'queued');
    const ready = items.find((item) => item.status === 'ready');

    let label = 'Скачать';
    let icon = 'download';
    if (active) {
      label = downloadStageText(active);
    } else if (queued) {
      label = 'В очереди';
    } else if (ready) {
      label = 'Скачано';
      icon = 'check';
    }

    downloadActionButton.dataset.active = (active || queued || ready) ? 'true' : 'false';
    const labelNode = downloadActionButton.querySelector('.ytub-dl-label');
    if (labelNode) {
      labelNode.textContent = label;
    }
    const iconNode = downloadActionButton.querySelector('.ytub-dl-icon');
    if (iconNode) {
      iconNode.textContent = '';
      iconNode.appendChild(svgIcon(icon, 20));
    }
    downloadActionButton.setAttribute('aria-label', label);
    downloadActionButton.title = label;
  }

  function injectDownloadAction() {
    if (!document.body) {
      return;
    }

    ensureMenuStyle();
    const videoId = currentVideoId();
    let button = document.getElementById(DL_ACTION_ID);

    if (!videoId) {
      if (button) {
        button.remove();
      }
      downloadActionButton = null;
      state.downloadActionFound = false;
      return;
    }

    let target = null;
    for (const selector of ACTION_SELECTORS) {
      target = Array.from(document.querySelectorAll(selector)).find(isVisible) || null;
      if (target) {
        break;
      }
    }

    if (!target) {
      if (button) {
        button.remove();
      }
      downloadActionButton = null;
      state.downloadActionFound = false;
      return;
    }

    if (!button) {
      button = createDownloadAction();
    }
    downloadActionButton = button;

    const defer = document.getElementById(DEFER_ACTION_ID);
    if (defer && defer.parentElement === target) {
      if (defer.nextElementSibling !== button) {
        defer.insertAdjacentElement('afterend', button);
      }
    } else if (button.parentElement !== target) {
      target.appendChild(button);
    }

    state.downloadActionFound = isVisible(button);
    renderDownloadAction();
  }

  function closeQualityMenu() {
    if (qualityOutsideHandler) {
      document.removeEventListener('click', qualityOutsideHandler, true);
      qualityOutsideHandler = null;
    }
    if (qualityMenu && qualityMenu.parentElement) {
      qualityMenu.remove();
    }
    qualityMenu = null;
    qualityAnchor = null;
    state.qualityMenuOpen = false;
  }

  function openQualityMenu(anchor, target) {
    closeQualityMenu();
    const videoId = target && target.videoId ? target.videoId : currentVideoId();
    if (!anchor || !videoId) {
      return;
    }

    const video = target && target.video ? target.video : collectVideoInfo(videoId);
    const compact = !!(target && target.compact);
    const rect = target && target.rect ? target.rect : anchor.getBoundingClientRect();

    const menu = document.createElement('div');
    menu.id = DL_MENU_ID;
    menu.className = 'ytub-quality-menu';
    menu.dataset.compact = compact ? 'true' : 'false';
    menu.setAttribute('role', 'menu');
    menu.setAttribute('aria-label', 'Качество скачивания');
    menu.appendChild(h('div', {
      class: 'ytub-quality-head',
      text: compact ? 'Скачать' : 'Скачать в качестве'
    }));

    const options = compact
      ? [
          { quality: 1080, desc: '' },
          { quality: 720, desc: '' },
          { quality: 360, desc: '' }
        ]
      : [
          { quality: 1080, desc: 'Лучшее качество · больше места' },
          { quality: 720, desc: 'Хороший баланс' },
          { quality: 360, desc: 'Быстрее · меньше места' }
        ];

    for (const option of options) {
      const existing = findDownload(videoId, option.quality);
      const ffmpegMissing = !(state.data && state.data.ffmpeg && state.data.ffmpeg.found);
      const desc = option.quality >= 1080 && ffmpegMissing && !compact
        ? 'Нужен ffmpeg — иначе недоступно'
        : option.desc;
      let mark = '';
      let ready = false;
      if (existing) {
        if (existing.status === 'ready') {
          mark = '✓ скачано';
          ready = true;
        } else if (existing.status === 'downloading') {
          mark = downloadStageText(existing);
        } else if (existing.status === 'queued') {
          mark = 'в очереди';
        } else if (existing.status === 'paused') {
          mark = 'остановлено';
        } else if (existing.status === 'skipped_too_large') {
          mark = 'слишком большое';
        } else if (existing.status === 'error') {
          mark = 'ошибка';
        }
      }

      if (!mark && option.quality >= 1080 && ffmpegMissing) {
        mark = 'нужен ffmpeg';
      }

      const item = h('button', {
        class: 'ytub-quality-item',
        type: 'button',
        role: 'menuitem',
        'data-quality': String(option.quality),
        'data-ready': ready ? 'true' : 'false',
        'data-warn': desc && desc.indexOf('ffmpeg') >= 0 ? 'true' : 'false'
      }, [
        h('span', { class: 'ytub-quality-text' }, [
          h('span', { class: 'ytub-quality-title', text: `${option.quality}p` }),
          desc ? h('span', { class: 'ytub-quality-desc', text: desc }) : null
        ]),
        h('span', { class: 'ytub-quality-mark', text: mark })
      ]);

      item.addEventListener('click', (event) => {
        event.preventDefault();
        event.stopPropagation();
        closeQualityMenu();
        if (existing && existing.status === 'paused') {
          post({ type: 'ytunblock:download', op: 'resume', id: existing.id });
          return;
        }
        if (existing && existing.status === 'ready') {
          return;
        }
        post({
          type: 'ytunblock:download',
          op: 'start',
          video,
          quality: option.quality
        });
      });

      menu.appendChild(item);
    }

    document.body.appendChild(menu);
    menu.style.visibility = 'hidden';
    const menuRect = menu.getBoundingClientRect();
    const left = Math.min(Math.max(8, rect.left), Math.max(8, window.innerWidth - menuRect.width - 8));
    let top = rect.bottom + 8;
    if (top + menuRect.height > window.innerHeight - 8) {
      top = Math.max(8, rect.top - menuRect.height - 8);
    }
    menu.style.left = `${Math.round(left)}px`;
    menu.style.top = `${Math.round(top)}px`;
    menu.style.visibility = '';

    qualityMenu = menu;
    qualityAnchor = anchor;
    state.qualityMenuOpen = true;

    qualityOutsideHandler = (event) => {
      if (menu.contains(event.target) || anchor.contains(event.target)) {
        return;
      }
      closeQualityMenu();
    };
    window.setTimeout(() => {
      if (state.qualityMenuOpen) {
        document.addEventListener('click', qualityOutsideHandler, true);
      }
    }, 0);

    const first = menu.querySelector('.ytub-quality-item');
    if (first) {
      first.focus({ preventScroll: true });
    }
  }

  function toggleQualityMenu(anchor, target) {
    if (state.qualityMenuOpen && qualityAnchor === anchor) {
      closeQualityMenu();
      return;
    }
    openQualityMenu(anchor, target);
  }

  // ---------------------------------------------------------------------
  // Card actions: quick defer/download directly from home, search, related.
  // ---------------------------------------------------------------------

  function parseVideoIdFromHref(href) {
    if (!href) {
      return '';
    }
    try {
      const url = new URL(href, location.origin);
      if (url.pathname === '/watch') {
        const id = url.searchParams.get('v') || '';
        return /^[A-Za-z0-9_-]{11}$/.test(id) ? id : '';
      }
      const short = url.pathname.match(/^\/shorts\/([A-Za-z0-9_-]{11})/);
      return short ? short[1] : '';
    } catch {
      return '';
    }
  }

  function cardVideoId(card) {
    if (!card) {
      return '';
    }
    for (const link of card.querySelectorAll(CARD_LINK_SELECTOR)) {
      const id = parseVideoIdFromHref(link.getAttribute('href'));
      if (id) {
        return id;
      }
    }
    return '';
  }

  function parseDurationText(value) {
    const match = String(value || '').trim().match(/^(\d{1,2}:)?\d{1,2}:\d{2}$/);
    if (!match) {
      return 0;
    }
    const parts = match[0].split(':').map((part) => Number(part));
    if (parts.some((part) => !Number.isFinite(part))) {
      return 0;
    }
    if (parts.length === 3) {
      return parts[0] * 3600 + parts[1] * 60 + parts[2];
    }
    return parts[0] * 60 + parts[1];
  }

  function cardDuration(card) {
    if (!card) {
      return 0;
    }
    const badge = card.querySelector([
      'ytd-thumbnail-overlay-time-status-renderer #text',
      '#time-status #text',
      'badge-shape .yt-badge-shape__text',
      '.yt-badge-shape__text',
      '.ytBadgeShapeText',
      '.ytp-time-duration'
    ].join(','));
    let seconds = badge ? parseDurationText(badge.textContent) : 0;
    if (seconds > 0) {
      return seconds;
    }
    for (const node of card.querySelectorAll('#text')) {
      const text = (node.textContent || '').trim();
      if (text.length <= 9 && text.includes(':')) {
        seconds = parseDurationText(text);
        if (seconds > 0) {
          return seconds;
        }
      }
    }
    return 0;
  }

  function cardTitle(card) {
    if (!card) {
      return '';
    }
    const node = card.querySelector([
      '#video-title',
      '#video-title-link',
      'yt-formatted-string#video-title',
      '.ytLockupMetadataViewModelTitle',
      '.yt-lockup-metadata-view-model__title',
      'h3 a'
    ].join(','));
    const raw = node
      ? (node.textContent || node.getAttribute('title') || node.getAttribute('aria-label') || '')
      : '';
    const title = raw.replace(/\s+/g, ' ').trim();
    if (title) {
      return title;
    }
    const labelled = card.querySelector('a[aria-label][href*="/watch"], a[aria-label][href*="/shorts/"]');
    return labelled
      ? (labelled.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim()
      : '';
  }

  function cardChannel(card) {
    if (!card) {
      return '';
    }
    const node = card.querySelector([
      'ytd-channel-name a',
      'ytd-channel-name #text',
      '#channel-name a',
      '#channel-name #text',
      '.ytContentMetadataViewModelMetadataRow a',
      '.yt-content-metadata-view-model__metadata-row a',
      '.yt-lockup-metadata-view-model__metadata-row a',
      'a[href^="/@"]',
      'a[href*="/channel/"]'
    ].join(','));
    return node ? (node.textContent || '').replace(/\s+/g, ' ').trim() : '';
  }

  function cardThumbHost(card) {
    if (!card) {
      return null;
    }
    const candidates = Array.from(card.querySelectorAll([
      'a#thumbnail',
      'a#wc-endpoint',
      'a.yt-lockup-view-model__content-image',
      '.ytLockupViewModelContentImage',
      'ytd-thumbnail',
      '.yt-thumbnail-view-model',
      '.yt-lockup-view-model__content-image'
    ].join(',')));
    let fallback = null;
    for (const element of candidates) {
      if (!element.querySelector('img')) {
        continue;
      }
      if (!fallback) {
        fallback = element;
      }
      const rect = element.getBoundingClientRect();
      if (rect.width >= 90 && rect.height >= 50) {
        return element;
      }
    }
    if (fallback) {
      return fallback;
    }
    const image = card.querySelector('img');
    return image ? (image.closest('a') || image.parentElement) : null;
  }

  function collectCardVideoInfo(card, videoId) {
    const image = card ? card.querySelector('img') : null;
    const thumbnail = image ? (image.currentSrc || image.src || '') : '';
    return {
      videoId,
      title: cardTitle(card),
      channel: cardChannel(card),
      thumbnailUrl: /^https?:/i.test(thumbnail)
        ? thumbnail
        : `https://i.ytimg.com/vi/${videoId}/mqdefault.jpg`,
      durationSec: cardDuration(card),
      lastPositionSec: 0,
      watchedSec: 0
    };
  }

  function createCardButton(videoId, action, label, iconKind) {
    const button = document.createElement('button');
    button.type = 'button';
    button.className = 'ytub-card-btn';
    button.dataset.action = action;
    button.dataset.videoId = videoId;
    button.setAttribute('aria-label', label);
    button.title = label;

    const icon = document.createElement('span');
    icon.className = 'ytub-card-icon';
    icon.dataset.kind = iconKind;
    icon.appendChild(svgIcon(iconKind, 18));
    button.appendChild(icon);
    return button;
  }

  function createCardActions(videoId) {
    const actions = document.createElement('div');
    actions.className = 'ytub-card-actions';
    actions.dataset.videoId = videoId;
    actions.dataset.duration = 'false';
    actions.append(
      createCardButton(videoId, 'defer', 'Отложить', 'defer'),
      createCardButton(videoId, 'download', 'Скачать', 'download')
    );
    return actions;
  }

  function syncCardStates(videoId) {
    for (const actions of document.querySelectorAll('.ytub-card-actions')) {
      const id = actions.dataset.videoId || '';
      if (videoId && id !== videoId) {
        continue;
      }

      const active = !!findDeferredItem(id);
      const defer = actions.querySelector('[data-action="defer"]');
      if (defer) {
        defer.dataset.active = active ? 'true' : 'false';
        const label = active ? 'Убрать из отложенных' : 'Отложить';
        defer.setAttribute('aria-label', label);
        defer.title = label;
        const icon = defer.querySelector('.ytub-card-icon');
        const kind = active ? 'defer-filled' : 'defer';
        if (icon && icon.dataset.kind !== kind) {
          icon.dataset.kind = kind;
          icon.textContent = '';
          icon.appendChild(svgIcon(kind, 18));
        }
      }

      const download = actions.querySelector('[data-action="download"]');
      if (download) {
        const items = downloadItems().filter((item) => item && item.videoId === id);
        const ready = items.find((item) => item.status === 'ready');
        const activeDownload = items.find((item) => item.status === 'downloading');
        const queued = items.find((item) => item.status === 'queued');
        download.dataset.active = ready ? 'true' : 'false';
        download.dataset.ready = ready ? 'true' : 'false';
        const label = ready
          ? 'Скачано'
          : activeDownload
            ? `Скачивается ${Math.round(Number(activeDownload.percent) || 0)}%`
            : queued
              ? 'Скачивание в очереди'
              : 'Скачать';
        download.setAttribute('aria-label', label);
        download.title = label;
        const icon = download.querySelector('.ytub-card-icon');
        const kind = ready ? 'check' : 'download';
        if (icon && icon.dataset.kind !== kind) {
          icon.dataset.kind = kind;
          icon.textContent = '';
          icon.appendChild(svgIcon(kind, 18));
        }
      }
    }
  }

  function applyDeferredLocal(videoId, active, video) {
    if (!state.data) {
      state.data = {};
    }
    if (!state.data.deferred || typeof state.data.deferred !== 'object') {
      state.data.deferred = { count: 0, items: [] };
    }
    const deferred = state.data.deferred;
    if (!Array.isArray(deferred.items)) {
      deferred.items = [];
    }
    if (active) {
      if (!deferred.items.some((item) => item && item.videoId === videoId)) {
        deferred.items.unshift({
          videoId,
          title: '',
          channel: '',
          thumbnailUrl: `https://i.ytimg.com/vi/${videoId}/mqdefault.jpg`,
          durationSec: 0,
          lastPositionSec: 0,
          watchedSec: 0,
          addedAt: new Date().toISOString(),
          ...(video || {})
        });
      }
    } else {
      deferred.items = deferred.items.filter((item) => !item || item.videoId !== videoId);
    }
    deferred.count = deferred.items.length;
  }

  function toggleCardDeferred(videoId, video) {
    if (!videoId) {
      return;
    }
    const active = !!findDeferredItem(videoId);
    if (active) {
      post({ type: 'ytunblock:deferred', op: 'remove', videoId });
      applyDeferredLocal(videoId, false);
    } else {
      const info = video || collectCardVideoInfo(null, videoId);
      post({ type: 'ytunblock:deferred', op: 'add', video: info });
      applyDeferredLocal(videoId, true, info);
    }
    renderDeferred();
    syncCardStates(videoId);
    syncCardMenus();
  }

  function isLeafCard(card) {
    for (const inner of card.querySelectorAll(CARD_SELECTOR)) {
      if (cardVideoId(inner)) {
        return false;
      }
    }
    return true;
  }

  function isLaidOut(element) {
    if (!element || !element.isConnected) {
      return false;
    }
    try {
      if (element.getClientRects().length === 0) {
        return false;
      }
      const style = getComputedStyle(element);
      if (style.display === 'none' || style.visibility === 'hidden') {
        return false;
      }
      // Hidden SPA pages keep cards in the DOM (BUG-82). offsetParent is null
      // for those and for fixed elements, so fixed is allowed explicitly.
      return element.offsetParent !== null || style.position === 'fixed' || style.position === 'sticky';
    } catch {
      return false;
    }
  }

  function ownCardActions(card) {
    if (!card) {
      return null;
    }
    for (const child of card.children) {
      if (child.classList && child.classList.contains('ytub-card-actions')) {
        return child;
      }
    }
    return null;
  }

  function removeOwnCardActions(card) {
    const actions = ownCardActions(card);
    if (actions) {
      actions.remove();
    }
  }

  function positionCardActions(card, host, actions) {
    const cardRect = card.getBoundingClientRect();
    const hostRect = host.getBoundingClientRect();
    const width = actions.offsetWidth || 66;
    const height = actions.offsetHeight || 30;
    const badge = cardDuration(card) > 0;
    const left = Math.max(4, hostRect.right - cardRect.left - 8 - width);
    const top = Math.max(4, hostRect.bottom - cardRect.top - (badge ? 34 : 8) - height);
    actions.style.left = `${Math.round(left)}px`;
    actions.style.top = `${Math.round(top)}px`;
    actions.dataset.duration = badge ? 'true' : 'false';
  }

  function findCardByVideoId(videoId) {
    if (!videoId) {
      return null;
    }
    for (const actions of document.querySelectorAll('.ytub-card-actions')) {
      if (actions.dataset.videoId === videoId) {
        return actions.closest(CARD_SELECTOR);
      }
    }
    return null;
  }

  function scanCards() {
    if (!document.body) {
      return;
    }

    // Old SPA pages stay in the DOM under ytd-browse[hidden]; drop their
    // injected buttons instead of leaving duplicate video ids around (BUG-82).
    for (const hidden of document.querySelectorAll([
      'ytd-browse[hidden]',
      'ytd-browse[aria-hidden="true"]',
      'ytd-browse[style*="display: none"]',
      'ytd-browse[style*="display:none"]'
    ].join(','))) {
      for (const actions of hidden.querySelectorAll('.ytub-card-actions')) {
        actions.remove();
      }
    }

    for (const card of document.querySelectorAll(CARD_SELECTOR)) {
      if (!isLeafCard(card)) {
        removeOwnCardActions(card);
        continue;
      }

      if (!isLaidOut(card)) {
        removeOwnCardActions(card);
        continue;
      }

      const videoId = cardVideoId(card);
      if (!videoId) {
        removeOwnCardActions(card);
        continue;
      }

      const host = cardThumbHost(card);
      if (!host) {
        continue;
      }

      const hostRect = host.getBoundingClientRect();
      if (hostRect.width < 40 || hostRect.height < 30) {
        removeOwnCardActions(card);
        continue;
      }

      let actions = ownCardActions(card);
      if (!actions) {
        actions = createCardActions(videoId);
        card.classList.add('ytub-card');
        if (getComputedStyle(card).position === 'static') {
          card.style.position = 'relative';
        }
        card.appendChild(actions);
      } else if (actions.dataset.videoId !== videoId) {
        actions.dataset.videoId = videoId;
        for (const button of actions.querySelectorAll('.ytub-card-btn')) {
          button.dataset.videoId = videoId;
        }
      }

      positionCardActions(card, host, actions);
    }

    syncCardStates();
    syncCardMenus();
  }

  function createCardMenuItem(action, videoId) {
    const item = document.createElement('div');
    item.className = 'ytub-card-menu-item';
    item.classList.add(action === 'defer' ? 'ytub-card-menu-defer' : 'ytub-card-menu-download');
    item.dataset.action = action;
    item.dataset.videoId = videoId;
    item.setAttribute('role', 'menuitem');
    item.setAttribute('tabindex', '0');

    const icon = document.createElement('span');
    icon.className = 'ytub-card-menu-icon';
    icon.dataset.kind = action === 'defer' ? 'defer' : 'download';
    icon.appendChild(svgIcon(icon.dataset.kind, 22));

    const label = document.createElement('span');
    label.className = 'ytub-card-menu-label';
    label.textContent = action === 'defer' ? 'Отложить' : 'Скачать';

    item.append(icon, label);
    return item;
  }

  function syncCardMenus() {
    for (const item of document.querySelectorAll('.ytub-card-menu-item')) {
      const action = item.dataset.action;
      const videoId = item.dataset.videoId || '';
      const label = item.querySelector('.ytub-card-menu-label');
      const icon = item.querySelector('.ytub-card-menu-icon');
      if (action === 'defer') {
        const active = !!findDeferredItem(videoId);
        if (label) {
          label.textContent = active ? 'Убрать из отложенных' : 'Отложить';
        }
        const kind = active ? 'defer-filled' : 'defer';
        if (icon && icon.dataset.kind !== kind) {
          icon.dataset.kind = kind;
          icon.textContent = '';
          icon.appendChild(svgIcon(kind, 22));
        }
      } else if (label && !label.textContent) {
        label.textContent = 'Скачать';
      }
    }
  }

  function cardFromActiveElement() {
    const active = document.activeElement;
    if (active && typeof active.closest === 'function') {
      const card = active.closest(CARD_SELECTOR);
      if (card) {
        return card;
      }
    }
    return null;
  }

  function cardFromExpandedTrigger() {
    const triggers = Array.from(document.querySelectorAll('[aria-expanded="true"]'));
    for (const trigger of triggers) {
      if (typeof trigger.closest === 'function') {
        const card = trigger.closest(CARD_SELECTOR);
        if (card) {
          return card;
        }
      }
    }
    return null;
  }

  function cardNearPopup(popup) {
    const rect = popup.getBoundingClientRect();
    if (rect.width <= 0 || rect.height <= 0) {
      return null;
    }

    let best = null;
    let bestDistance = Number.POSITIVE_INFINITY;
    for (const card of document.querySelectorAll(CARD_SELECTOR)) {
      if (!isLaidOut(card)) {
        continue;
      }

      const trigger = Array.from(card.querySelectorAll('button, yt-icon-button, [role="button"]'))
        .find((button) => !button.closest('.ytub-card-actions'));
      if (!trigger) {
        continue;
      }

      const triggerRect = trigger.getBoundingClientRect();
      if (triggerRect.width <= 0 || triggerRect.height <= 0) {
        continue;
      }

      const horizontal = Math.max(
        Math.abs(triggerRect.left - rect.left),
        Math.abs(triggerRect.right - rect.right)
      );
      const vertical = Math.max(
        Math.abs(triggerRect.bottom - rect.top),
        Math.abs(triggerRect.top - rect.bottom)
      );
      if (horizontal > 160 || vertical > 80) {
        continue;
      }

      const distance = horizontal + vertical;
      if (distance < bestDistance) {
        bestDistance = distance;
        best = card;
      }
    }

    return best;
  }

  /// Resolve the card that owns an open "⋮" menu. New YouTube renders the menu
  /// in a global portal, so popup.closest(card) is usually null. Prefer the
  /// focused/expanded trigger (keyboard opening), then the last click, then
  /// geometry. The time window is only a fallback (BUG-80).
  function resolveCardMenuOwner(popup) {
    const direct = popup.closest(CARD_SELECTOR);
    if (direct) {
      return direct;
    }

    const active = cardFromActiveElement();
    if (active) {
      return active;
    }

    const expanded = cardFromExpandedTrigger();
    if (expanded) {
      return expanded;
    }

    const owner = state.cardMenuOwner;
    if (owner && owner.card && owner.card.isConnected && Date.now() - owner.at < 2500) {
      return owner.card;
    }

    return cardNearPopup(popup);
  }

  function injectCardMenuItems() {
    const popups = Array.from(document.querySelectorAll('ytd-menu-popup-renderer, tp-yt-iron-dropdown')).reverse();
    for (const popup of popups) {
      if (!isVisible(popup)) {
        continue;
      }

      const card = resolveCardMenuOwner(popup);
      if (!card) {
        continue;
      }

      const videoId = cardVideoId(card);
      if (!videoId) {
        continue;
      }
      const list = popup.querySelector('yt-list-view-model[role="menu"]')
        || popup.querySelector('yt-list-view-model')
        || popup.querySelector('#items')
        || popup.querySelector('tp-yt-paper-listbox')
        || popup;
      if (!list) {
        continue;
      }

      let defer = list.querySelector('.ytub-card-menu-defer');
      let download = list.querySelector('.ytub-card-menu-download');
      if (!defer) {
        defer = createCardMenuItem('defer', videoId);
        list.insertBefore(defer, list.firstChild);
      }
      if (!download) {
        download = createCardMenuItem('download', videoId);
        list.insertBefore(download, defer.nextElementSibling);
      }
      defer.dataset.videoId = videoId;
      download.dataset.videoId = videoId;
      state.cardMenuOwner = null;
    }

    syncCardMenus();
  }

  function handleCardButton(button) {
    const action = button.dataset.action;
    const videoId = button.dataset.videoId || '';
    const card = button.closest(CARD_SELECTOR);
    if (!action || !videoId) {
      return;
    }

    if (action === 'defer') {
      closeQualityMenu();
      toggleCardDeferred(videoId, card ? collectCardVideoInfo(card, videoId) : null);
      return;
    }

    if (action === 'download') {
      toggleQualityMenu(button, {
        videoId,
        video: card ? collectCardVideoInfo(card, videoId) : collectVideoInfo(videoId),
        compact: true
      });
    }
  }

  function handleCardMenuItem(item) {
    const videoId = item.dataset.videoId || '';
    const owner = state.cardMenuOwner;
    const ownerCard = owner && owner.card && owner.card.isConnected && cardVideoId(owner.card) === videoId
      ? owner.card
      : null;
    const card = item.closest(CARD_SELECTOR) || ownerCard || findCardByVideoId(videoId);
    if (!videoId) {
      return;
    }

    const video = card ? collectCardVideoInfo(card, videoId) : collectVideoInfo(videoId);
    const rect = item.getBoundingClientRect();
    const dropdown = item.closest('tp-yt-iron-dropdown');
    const popup = item.closest('ytd-menu-popup-renderer');
    if (dropdown && typeof dropdown.close === 'function') {
      dropdown.close();
    } else if (popup && typeof popup.close === 'function') {
      popup.close();
    }
    state.cardMenuOwner = null;

    if (item.dataset.action === 'defer') {
      toggleCardDeferred(videoId, video);
    } else if (item.dataset.action === 'download') {
      openQualityMenu(item, { videoId, video, compact: true, rect });
    }
  }

  function onCardClick(event) {
    const target = event.target;
    if (!target || typeof target.closest !== 'function') {
      return;
    }

    const button = target.closest('.ytub-card-btn');
    if (button) {
      event.preventDefault();
      event.stopPropagation();
      handleCardButton(button);
      return;
    }

    const menuItem = target.closest('.ytub-card-menu-item');
    if (menuItem) {
      event.preventDefault();
      event.stopPropagation();
      handleCardMenuItem(menuItem);
      return;
    }

    const control = target.closest('button, yt-icon-button, [role="button"]');
    const ownerCard = control ? control.closest(CARD_SELECTOR) : null;
    if (ownerCard && !control.closest('.ytub-card-actions')) {
      state.cardMenuOwner = { card: ownerCard, at: Date.now() };
    }

    if (target.closest('ytd-menu-renderer, tp-yt-iron-dropdown')) {
      window.setTimeout(injectCardMenuItems, 60);
    }
  }

  function onCardPointerDown(event) {
    const target = event.target;
    if (target && typeof target.closest === 'function' && target.closest('.ytub-card-btn')) {
      // Keep the thumbnail link from reacting to presses on our buttons.
      event.stopPropagation();
    }
  }

  function onCardKeyDown(event) {
    if (event.key !== 'Enter' && event.key !== ' ') {
      return;
    }
    const target = event.target;
    if (!target || typeof target.closest !== 'function') {
      return;
    }
    const menuItem = target.closest('.ytub-card-menu-item');
    if (menuItem) {
      event.preventDefault();
      event.stopPropagation();
      handleCardMenuItem(menuItem);
    }
  }

  function scheduleCards() {
    if (state.cardTimer) {
      return;
    }
    state.cardTimer = window.setTimeout(() => {
      state.cardTimer = 0;
      scanCards();
      injectCardMenuItems();
    }, 150);
  }

  function startCardObserver() {
    if (state.cardObserver || !document.body) {
      return;
    }
    state.cardObserver = new MutationObserver((records) => {
      for (const record of records) {
        const target = record.target;
        if (record.type === 'attributes') {
          if (target && target.nodeType === 1 && typeof target.matches === 'function'
              && (target.matches('tp-yt-iron-dropdown')
                || target.matches('ytd-menu-popup-renderer')
                || target.matches('ytd-menu-renderer'))) {
            scheduleCards();
            return;
          }
          continue;
        }
        if (target && target.nodeType === 1 && typeof target.closest === 'function') {
          if (target.closest(CARD_SELECTOR)
              || target.closest('ytd-menu-renderer')
              || target.closest('tp-yt-iron-dropdown')) {
            scheduleCards();
            return;
          }
        }
        for (const node of record.addedNodes) {
          if (node.nodeType !== 1) {
            continue;
          }
          if (node.matches && (node.matches(CARD_SELECTOR)
              || node.matches('ytd-menu-popup-renderer')
              || node.matches('tp-yt-iron-dropdown'))) {
            scheduleCards();
            return;
          }
          if (node.querySelector
              && node.querySelector(`${CARD_SELECTOR}, ytd-menu-popup-renderer, tp-yt-iron-dropdown`)) {
            scheduleCards();
            return;
          }
        }
      }
    });
    state.cardObserver.observe(document.body, {
      childList: true,
      subtree: true,
      attributes: true,
      attributeFilter: ['style', 'hidden', 'aria-hidden', 'opened', 'class']
    });
  }

  function onCardNavigate() {
    closeQualityMenu();
    clearCardHover();
    state.emptyPreview = false;
    scheduleCards();
    scheduleInject();
  }

  function updateCardHover(x, y) {
    const previous = document.querySelector('.ytub-card-hover');
    let card = null;
    if (Number.isFinite(x) && Number.isFinite(y)) {
      for (const element of document.elementsFromPoint(x, y)) {
        if (element && typeof element.closest === 'function') {
          card = element.closest('.ytub-card');
          if (card) {
            break;
          }
        }
      }
    }
    if (previous && previous !== card) {
      previous.classList.remove('ytub-card-hover');
    }
    if (card && card !== previous) {
      card.classList.add('ytub-card-hover');
    }
  }

  function clearCardHover() {
    const card = document.querySelector('.ytub-card-hover');
    if (card) {
      card.classList.remove('ytub-card-hover');
    }
  }

  function installCardActions() {
    if (state.cardInstalled) {
      return;
    }
    state.cardInstalled = true;
    let hoverX = NaN;
    let hoverY = NaN;
    let hoverFrame = 0;
    document.addEventListener('click', onCardClick, true);
    document.addEventListener('pointerdown', onCardPointerDown, true);
    document.addEventListener('keydown', onCardKeyDown, true);
    document.addEventListener('contextmenu', (event) => {
      const target = event.target;
      if (target && typeof target.closest === 'function') {
        const card = target.closest(CARD_SELECTOR);
        if (card) {
          state.cardMenuOwner = { card, at: Date.now() };
        }
      }
    }, true);
    document.addEventListener('yt-navigate-finish', onCardNavigate, true);
    document.addEventListener('mousemove', (event) => {
      hoverX = event.clientX;
      hoverY = event.clientY;
      if (hoverFrame) {
        return;
      }
      hoverFrame = window.requestAnimationFrame(() => {
        hoverFrame = 0;
        updateCardHover(hoverX, hoverY);
      });
    }, { passive: true });
    document.addEventListener('mouseleave', clearCardHover, true);
    document.documentElement.addEventListener('mouseleave', clearCardHover, true);
    window.addEventListener('scroll', clearCardHover, { passive: true });
    scanCards();
    startCardObserver();
  }

  function createDownloadsGuideItem() {
    const item = document.createElement('div');
    item.id = DL_GUIDE_ID;
    item.className = 'ytub-deferred-guide ytub-downloads-guide';
    item.setAttribute('role', 'button');
    item.setAttribute('tabindex', '0');
    item.setAttribute('aria-label', 'Загрузки');

    const icon = document.createElement('span');
    icon.className = 'ytub-deferred-guide-icon';
    icon.appendChild(svgIcon('download', 22));

    const label = document.createElement('span');
    label.className = 'ytub-deferred-guide-label';
    label.textContent = 'Загрузки';

    const count = document.createElement('span');
    count.className = 'ytub-deferred-guide-count';
    count.id = 'ytub-downloads-guide-count';
    count.textContent = '0';

    item.append(icon, label, count);

    const activate = (event) => {
      event.preventDefault();
      event.stopPropagation();
      openDownloads();
    };
    item.addEventListener('click', activate);
    item.addEventListener('keydown', (event) => {
      if (event.key === 'Enter' || event.key === ' ') {
        activate(event);
      }
    });
    return item;
  }

  function createMiniDownloadsItem() {
    const item = document.createElement('div');
    item.id = DL_MINI_ID;
    item.className = 'ytub-deferred-mini ytub-downloads-mini';
    item.setAttribute('role', 'button');
    item.setAttribute('tabindex', '0');
    item.setAttribute('aria-label', 'Загрузки');

    const icon = document.createElement('span');
    icon.className = 'ytub-deferred-mini-icon';
    icon.appendChild(svgIcon('download', 22));

    const count = document.createElement('span');
    count.className = 'ytub-deferred-mini-count';
    count.id = 'ytub-downloads-mini-count';
    count.textContent = '0';
    count.style.display = 'none';
    icon.appendChild(count);

    const label = document.createElement('span');
    label.className = 'ytub-deferred-mini-label';
    label.textContent = 'Загрузки';

    item.append(icon, label);

    const activate = (event) => {
      event.preventDefault();
      event.stopPropagation();
      openDownloads();
    };
    item.addEventListener('click', activate);
    item.addEventListener('keydown', (event) => {
      if (event.key === 'Enter' || event.key === ' ') {
        activate(event);
      }
    });
    return item;
  }

  function injectDownloadsGuide() {
    if (!document.body) {
      return;
    }

    ensureMenuStyle();
    const item = document.getElementById(DL_GUIDE_ID) || createDownloadsGuideItem();

    const deferred = document.getElementById(DEFER_GUIDE_ID);
    if (deferred && deferred.parentElement) {
      if (deferred.nextElementSibling !== item) {
        deferred.insertAdjacentElement('afterend', item);
      }
    } else {
      const entries = Array.from(document.querySelectorAll('ytd-guide-entry-renderer')).filter(isVisible);
      const history = entries.find((entry) =>
        entry.querySelector('a[href*="/feed/history"]') || /История/i.test(entry.textContent || ''));
      if (history && history.parentElement) {
        if (history.nextElementSibling !== item) {
          history.insertAdjacentElement('afterend', item);
        }
      } else {
        const container = GUIDE_SELECTORS
          .map((selector) => Array.from(document.querySelectorAll(selector)).find(isVisible))
          .find(Boolean);
        if (container) {
          if (item.parentElement !== container) {
            container.appendChild(item);
          }
        } else if (item.parentElement) {
          item.remove();
        }
      }
    }

    const mini = document.getElementById(DL_MINI_ID) || createMiniDownloadsItem();
    const deferredMini = document.getElementById(DEFER_MINI_ID);
    if (deferredMini && deferredMini.parentElement) {
      if (deferredMini.nextElementSibling !== mini) {
        deferredMini.insertAdjacentElement('afterend', mini);
      }
    } else {
      const miniEntries = Array.from(
        document.querySelectorAll('ytd-mini-guide-renderer ytd-mini-guide-entry-renderer')
      ).filter(isVisible);
      const miniHistory = miniEntries.find((entry) =>
        entry.querySelector('a[href*="/feed/history"]') || /История/i.test(entry.textContent || ''));
      if (miniHistory && miniHistory.parentElement) {
        if (miniHistory.nextElementSibling !== mini) {
          miniHistory.insertAdjacentElement('afterend', mini);
        }
      } else {
        const miniContainer = Array.from(
          document.querySelectorAll('ytd-mini-guide-renderer #items, ytd-mini-guide-renderer')
        ).find(isVisible);
        if (miniContainer) {
          if (mini.parentElement !== miniContainer) {
            miniContainer.appendChild(mini);
          }
        } else if (mini.parentElement) {
          mini.remove();
        }
      }
    }
  }

  function renderDownloadsCount() {
    const count = downloadCount();
    const total = formatBytes(downloadTotalBytes());

    if (shadow) {
      const value = shadow.getElementById('ytub-downloads-count');
      if (value) {
        value.textContent = count > 0 ? `${count} видео · ${total}` : '0 видео';
      }
      const chip = shadow.getElementById('ytub-downloads-chip-text');
      if (chip) {
        chip.textContent = String(count);
      }
      const foot = shadow.getElementById('ytub-dl-total');
      if (foot) {
        foot.textContent = total;
      }
    }

    const guideCount = document.getElementById('ytub-downloads-guide-count');
    if (guideCount) {
      guideCount.textContent = String(count);
      guideCount.dataset.active = count > 0 ? 'true' : 'false';
    }

    const miniCount = document.getElementById('ytub-downloads-mini-count');
    if (miniCount) {
      miniCount.textContent = String(count);
      miniCount.style.display = count > 0 ? 'block' : 'none';
    }
  }

  function renderDownloadsActive() {
    if (!downloadsActiveList) {
      return;
    }

    const active = downloadItems().filter(
      (item) => item && (item.status === 'downloading' || item.status === 'queued')
    );
    const signature = active
      .map((item) => `${item.id}:${item.status}:${item.percent || 0}:${item.phase || ''}:${item.speed || ''}:${item.error || ''}`)
      .join('|');
    if (downloadsActiveList.dataset.signature === signature) {
      return;
    }
    downloadsActiveList.dataset.signature = signature;
    downloadsActiveList.textContent = '';

    for (const item of active) {
      const id = String(item.id || '');
      const percent = Math.max(0, Math.min(100, Number(item.percent) || 0));
      const merging = item.phase === 'merging';
      const statusText = item.status === 'queued' ? 'В очереди' : downloadStageText(item);
      const bar = h('div', { class: 'ytub-dl-activebar' }, [
        h('span', { style: `width:${merging ? 100 : percent}%` })
      ]);
      const eta = !merging && item.eta && item.eta !== 'Unknown' ? `осталось ${item.eta}` : '';
      const meta = h('div', { class: 'ytub-dl-activemeta' }, [
        h('span', { text: `${Number(item.quality) || 0}p` }),
        h('span', { text: merging ? 'склейка' : (item.speed || '') }),
        h('span', { text: eta })
      ]);

      const cancel = h('button', {
        class: 'ytub-dl-cancel',
        type: 'button',
        'aria-label': 'Остановить загрузку',
        text: 'Остановить'
      });
      cancel.addEventListener('click', (event) => {
        event.preventDefault();
        event.stopPropagation();
        post({ type: 'ytunblock:download', op: 'cancel', id });
      });
      meta.appendChild(cancel);

      downloadsActiveList.appendChild(h('div', { class: 'ytub-dl-activeitem' }, [
        h('div', { class: 'ytub-dl-activehead' }, [
          h('span', { class: 'ytub-dl-activetitle', text: String(item.title || 'Видео') }),
          h('span', { class: 'ytub-dl-activepct', text: statusText })
        ]),
        bar,
        meta
      ]));
    }
  }

  function renderDownloadsList() {
    if (!downloadsList) {
      return;
    }

    const items = downloadsEmptyPreview
      ? []
      : downloadItems().filter((item) => item && item.status !== 'queued');
    const signature = (downloadsEmptyPreview ? 'empty|' : '') + items
      .map((item) => `${item.id}:${item.status}:${item.bytes || 0}:${item.percent || 0}:${item.phase || ''}:` +
        `${item.speed || ''}:${item.title || ''}`)
      .join('|');
    if (downloadsList.dataset.signature === signature) {
      return;
    }
    downloadsList.dataset.signature = signature;
    downloadsList.textContent = '';

    if (items.length === 0) {
      downloadsList.appendChild(h('div', { class: 'ytub-def-empty' }, [
        h('div', { class: 'ytub-def-empty-icon' }, [svgIcon('download', 28)]),
        h('div', { class: 'ytub-def-empty-title', text: 'Пока ничего не скачано' }),
        h('p', {
          class: 'ytub-def-empty-text',
          text: 'Скачанные видео появятся здесь и будут играть без интернета'
        })
      ]));
      return;
    }

    for (const item of items) {
      const id = String(item.id || '');
      const videoId = String(item.videoId || '');
      const quality = Number(item.quality) || 0;
      const title = String(item.title || 'Видео');
      const channel = String(item.channel || 'YouTube');
      const status = String(item.status || '');
      const ready = status === 'ready';

      const thumbWrap = h('div', { class: 'ytub-def-thumbwrap' });
      const thumb = document.createElement('img');
      thumb.className = 'ytub-def-thumb';
      thumb.src = `https://i.ytimg.com/vi/${videoId}/mqdefault.jpg`;
      thumb.alt = '';
      thumb.loading = 'lazy';
      thumb.addEventListener('error', () => {
        thumb.style.visibility = 'hidden';
      });
      thumbWrap.appendChild(thumb);
      thumbWrap.appendChild(h('span', { class: 'ytub-def-dur', text: `${quality}p` }));

      const meta = h('div', { class: 'ytub-def-meta' }, [
        h('div', { class: 'ytub-def-title', text: title }),
        h('div', { class: 'ytub-def-channel', text: channel })
      ]);

      let info = `${quality}p`;
      if (ready) {
        info += ` · ${item.sizeLabel || formatBytes(item.bytes)}`;
        const date = formatDate(item.createdAt);
        if (date) {
          info += ` · ${date}`;
        }
        meta.appendChild(h('div', { class: 'ytub-dl-info', text: info }));
      } else if (status === 'downloading') {
        const speed = item.phase === 'merging' || !item.speed ? '' : ` · ${item.speed}`;
        meta.appendChild(h('div', {
          class: 'ytub-dl-status',
          text: `${downloadStageText(item)}${speed}`.trim()
        }));
      } else if (status === 'paused') {
        meta.appendChild(h('div', { class: 'ytub-dl-status', text: 'Остановлено · можно продолжить' }));
      } else if (status === 'error') {
        meta.appendChild(h('div', {
          class: 'ytub-dl-status',
          text: `Не удалось скачать${item.error ? `: ${item.error}` : ''}`
        }));
      } else if (status === 'skipped_too_large') {
        meta.appendChild(h('div', {
          class: 'ytub-dl-status',
          text: 'Слишком большое — не скачано'
        }));
      }

      const actions = h('div', { class: 'ytub-dl-actions' });
      if (ready) {
        const play = h('button', {
          class: 'ytub-dl-play',
          type: 'button',
          'aria-label': `Смотреть ${title}`
        }, [svgIcon('play', 15), h('span', { text: 'Смотреть' })]);
        play.addEventListener('click', (event) => {
          event.preventDefault();
          event.stopPropagation();
          closeDownloads();
          post({ type: 'ytunblock:download', op: 'open', id });
        });
        actions.appendChild(play);
      } else if (status === 'paused' || status === 'error' || status === 'skipped_too_large') {
        const resume = h('button', {
          class: 'ytub-dl-resume',
          type: 'button',
          text: status === 'skipped_too_large' ? 'Повторить' : 'Продолжить'
        });
        resume.addEventListener('click', (event) => {
          event.preventDefault();
          event.stopPropagation();
          post({ type: 'ytunblock:download', op: 'resume', id });
        });
        actions.appendChild(resume);
      }

      const remove = h('button', {
        class: 'ytub-def-remove',
        type: 'button',
        'aria-label': 'Удалить скачанное видео',
        title: 'Удалить файл'
      }, [svgIcon('trash', 18)]);
      remove.addEventListener('click', (event) => {
        event.preventDefault();
        event.stopPropagation();
        post({ type: 'ytunblock:download', op: 'delete', id });
      });
      actions.appendChild(remove);

      const card = h('article', {
        class: 'ytub-def-card ytub-dl-card',
        role: ready ? 'button' : 'group',
        tabindex: ready ? '0' : '-1',
        'data-id': id,
        'data-status': status,
        'aria-label': title
      }, [thumbWrap, meta, actions]);

      if (ready) {
        const openLocal = (event) => {
          if (event) {
            event.preventDefault();
            event.stopPropagation();
          }
          closeDownloads();
          post({ type: 'ytunblock:download', op: 'open', id });
        };
        card.addEventListener('click', openLocal);
        card.addEventListener('keydown', (event) => {
          if (event.key === 'Enter' || event.key === ' ') {
            openLocal(event);
          }
        });
      }

      downloadsList.appendChild(card);
    }
  }

  function renderDownloads() {
    renderDownloadsCount();
    renderDownloadAction();
    renderDownloadsActive();
    renderDownloadsList();
  }

  function openDownloads() {
    ensureRoot();
    if (!host || !downloadsSheet) {
      return;
    }
    if (state.open) {
      close();
    }
    if (state.deferredOpen) {
      closeDeferred();
    }
    if (state.downloadsOpen) {
      return;
    }

    downloadsEmptyPreview = false;
    state.downloadsOpen = true;
    state.lastFocus = document.activeElement;
    renderDownloadsList();
    host.classList.add('ytub-downloads-open');
    downloadsSheet.setAttribute('aria-hidden', 'false');
    post({ type: 'ytunblock:hello' });
    const closeButton = shadow.getElementById('ytub-downloads-close');
    if (closeButton) {
      closeButton.focus({ preventScroll: true });
    }
  }

  function closeDownloads() {
    if (!host || !state.downloadsOpen) {
      return;
    }
    state.downloadsOpen = false;
    host.classList.remove('ytub-downloads-open');
    if (downloadsSheet) {
      downloadsSheet.setAttribute('aria-hidden', 'true');
    }
    if (state.lastFocus && state.lastFocus.isConnected && typeof state.lastFocus.focus === 'function') {
      try {
        state.lastFocus.focus({ preventScroll: true });
      } catch {
        /* ignore */
      }
    }
  }

  function unbindProgress() {
    const video = state.progressVideo;
    if (video) {
      if (state.progressHandler) {
        video.removeEventListener('timeupdate', state.progressHandler);
      }
      if (state.progressEndedHandler) {
        video.removeEventListener('ended', state.progressEndedHandler);
      }
      if (state.progressSeekingHandler) {
        video.removeEventListener('seeking', state.progressSeekingHandler);
      }
      if (state.progressSeekedHandler) {
        video.removeEventListener('seeked', state.progressSeekedHandler);
      }
      if (state.progressRateHandler) {
        video.removeEventListener('ratechange', state.progressRateHandler);
      }
    }
    state.progressVideo = null;
    state.progressHandler = null;
    state.progressEndedHandler = null;
    state.progressSeekingHandler = null;
    state.progressSeekedHandler = null;
    state.progressRateHandler = null;
    state.progressLastTime = NaN;
    state.progressWatched = 0;
    state.progressVideoId = '';
  }

  // Called on every media timeupdate. Only normal forward playback delta counts
  // as watched time; seeks and jumps reset the reference point and add nothing.
  function trackProgressTick(video, videoId) {
    const nowTime = Math.max(0, Number(video.currentTime) || 0);
    const item = findDeferredItem(videoId);
    if (!item) {
      state.progressLastTime = video.seeking ? NaN : nowTime;
      return;
    }

    const stored = Math.max(0, Number(item.watchedSec) || 0);
    if (stored > state.progressWatched) {
      state.progressWatched = stored;
    }

    const last = state.progressLastTime;
    if (Number.isFinite(last)) {
      const delta = nowTime - last;
      const rate = Math.max(1, Number(video.playbackRate) || 1);
      const maxStep = Math.max(1.5, rate * 1.5);
      if (!video.seeking && !video.paused && delta > 0 && delta <= maxStep) {
        state.progressWatched += delta;
      }
    }

    state.progressLastTime = video.seeking ? NaN : nowTime;
  }

  function sendProgress(video, videoId, force, ended) {
    if (!videoId || videoId !== currentVideoId()) {
      return;
    }
    if (state.undoVideoId && state.undoVideoId === videoId) {
      return;
    }
    const item = findDeferredItem(videoId);
    if (!item) {
      return;
    }

    const duration = Number(video.duration);
    if (!Number.isFinite(duration) || duration <= 0) {
      return;
    }

    const position = Math.max(0, Number(video.currentTime) || 0);
    const stored = Math.max(0, Number(item.watchedSec) || 0);
    // "ended" is the media element finishing naturally; only then is the whole
    // duration counted. Otherwise use accumulated real playback time, never
    // the seek position.
    const watched = Math.min(duration, ended ? duration : Math.max(stored, state.progressWatched));
    const finished = !!ended || watched >= duration * 0.9;
    const now = Date.now();

    if (finished) {
      if (state.sentFinishFor === videoId) {
        return;
      }
      state.sentFinishFor = videoId;
    } else if (!force && now - state.lastProgressAt < 10000) {
      return;
    }

    state.lastProgressAt = now;
    post({
      type: 'ytunblock:deferred',
      op: 'progress',
      videoId,
      positionSec: position,
      watchedSec: watched,
      durationSec: duration,
      ended: !!ended
    });
  }

  function bindProgress() {
    const videoId = currentVideoId();
    if (!videoId) {
      unbindProgress();
      return;
    }

    const video = document.querySelector('video.html5-main-video') || document.querySelector('video');
    if (!video) {
      return;
    }

    if (state.progressVideo === video && state.progressVideoId === videoId) {
      return;
    }

    unbindProgress();
    if (state.undoVideoId && state.undoVideoId !== videoId) {
      state.undoVideoId = '';
    }
    state.progressVideo = video;
    state.progressVideoId = videoId;
    state.lastProgressAt = 0;
    state.sentFinishFor = '';
    state.progressWatched = Math.max(0, Number(findDeferredItem(videoId)?.watchedSec) || 0);
    state.progressLastTime = Number.isFinite(Number(video.currentTime)) ? Number(video.currentTime) : NaN;

    state.progressHandler = () => {
      trackProgressTick(video, videoId);
      sendProgress(video, videoId, false, false);
    };
    state.progressEndedHandler = () => {
      state.progressWatched = Math.max(state.progressWatched, Number(video.duration) || 0);
      sendProgress(video, videoId, true, true);
    };
    state.progressSeekingHandler = () => {
      // A seek invalidates the previous position: the jump itself is not watched.
      state.progressLastTime = NaN;
    };
    state.progressSeekedHandler = () => {
      state.progressLastTime = Math.max(0, Number(video.currentTime) || 0);
    };
    state.progressRateHandler = () => {
      state.progressLastTime = Math.max(0, Number(video.currentTime) || 0);
    };

    video.addEventListener('timeupdate', state.progressHandler);
    video.addEventListener('ended', state.progressEndedHandler);
    video.addEventListener('seeking', state.progressSeekingHandler);
    video.addEventListener('seeked', state.progressSeekedHandler);
    video.addEventListener('ratechange', state.progressRateHandler);
  }

  function bindSwitch(id, key) {
    const element = shadow.getElementById(id);
    if (!element) {
      return;
    }
    switches[key] = element;
    element.addEventListener('click', () => {
      const next = element.getAttribute('aria-checked') !== 'true';
      element.setAttribute('aria-checked', next ? 'true' : 'false');
      post({ type: 'ytunblock:set', key, value: next });
    });
  }

  function build() {
    if (host || !document.body) {
      return;
    }

    host = document.createElement('div');
    host.id = HOST_ID;
    shadow = host.attachShadow({ mode: 'open' });

    const style = document.createElement('style');
    style.textContent = STYLES;
    shadow.appendChild(style);

    const shell = buildShell();
    shadow.appendChild(shell.backdrop);
    shadow.appendChild(shell.sheet);
    shadow.appendChild(shell.deferredBackdrop);
    shadow.appendChild(shell.deferredSheet);
    shadow.appendChild(shell.downloadsBackdrop);
    shadow.appendChild(shell.downloadsSheet);
    shadow.appendChild(shell.fallback);
    shadow.appendChild(shell.deferredToast);
    shadow.appendChild(shell.signInPromptBackdrop);
    shadow.appendChild(shell.signInPrompt);

    document.body.appendChild(host);
    document.documentElement.classList.add('ytunblock-ready');

    sheet = shadow.getElementById('ytub-sheet');
    backdrop = shadow.getElementById('ytub-backdrop');
    fallback = shadow.getElementById('ytub-fallback');
    chip = shadow.getElementById('ytub-chip');
    chipText = shadow.getElementById('ytub-chip-text');
    strategySelect = shadow.getElementById('ytub-strategy');
    browserSelect = shadow.getElementById('ytub-browser');
    browserImportButton = shadow.getElementById('ytub-browser-import');
    signInPrompt = shadow.getElementById('ytub-signin');
    signInPromptBackdrop = shadow.getElementById('ytub-signin-backdrop');
    signInPromptSelect = shadow.getElementById('ytub-signin-browser');
    signInPromptImportButton = shadow.getElementById('ytub-signin-import');
    signInPromptLaterButton = shadow.getElementById('ytub-signin-later');
    signInPromptNeverButton = shadow.getElementById('ytub-signin-never');
    signInPromptCloseButton = shadow.getElementById('ytub-signin-close');
    signInPromptStatus = shadow.getElementById('ytub-signin-status');
    speedValue = shadow.getElementById('ytub-speed');
    speedButton = shadow.getElementById('ytub-speed-btn');
    autoQualitySelect = shadow.getElementById('ytub-auto-quality');
    autoMaxInput = shadow.getElementById('ytub-auto-max');
    pinsBox = shadow.getElementById('ytub-pins');
    toast = shadow.getElementById('ytub-toast');
    deferredSheet = shadow.getElementById('ytub-deferred-sheet');
    deferredBackdrop = shadow.getElementById('ytub-deferred-backdrop');
    deferredList = shadow.getElementById('ytub-def-list');
    deferredToast = shadow.getElementById('ytub-def-toast');
    deferredToastText = shadow.getElementById('ytub-def-toast-text');
    deferredToastButton = shadow.getElementById('ytub-def-undo');
    downloadsSheet = shadow.getElementById('ytub-downloads-sheet');
    downloadsBackdrop = shadow.getElementById('ytub-downloads-backdrop');
    downloadsList = shadow.getElementById('ytub-dl-list');
    downloadsActiveList = shadow.getElementById('ytub-dl-active');

    shadow.getElementById('ytub-close').addEventListener('click', close);
    backdrop.addEventListener('click', close);
    shadow.getElementById('ytub-deferred-close').addEventListener('click', closeDeferred);
    deferredBackdrop.addEventListener('click', closeDeferred);
    shadow.getElementById('ytub-downloads-close').addEventListener('click', closeDownloads);
    downloadsBackdrop.addEventListener('click', closeDownloads);

    fallback.addEventListener('click', open);

    shadow.getElementById('ytub-open-deferred').addEventListener('click', () => {
      close();
      openDeferred();
    });

    shadow.getElementById('ytub-open-downloads').addEventListener('click', () => {
      close();
      openDownloads();
    });

    shadow.getElementById('ytub-deferred-fallback').addEventListener('click', () => {
      toggleDeferCurrent();
      close();
    });

    if (deferredToastButton) {
      deferredToastButton.addEventListener('click', () => {
        const video = deferredToastItem;
        if (video && video.videoId) {
          state.undoVideoId = String(video.videoId);
          post({ type: 'ytunblock:deferred', op: 'restore', video });
        }
        deferredToastItem = null;
        hideDeferredToast();
      });
    }

    bindSwitch('ytub-doh', 'dohEnabled');
    bindSwitch('ytub-bypass', 'bypassEnabled');
    bindSwitch('ytub-launch', 'launchWithWindows');
    bindSwitch('ytub-tray', 'minimizeToTray');
    bindSwitch('ytub-autostart', 'autoStartBypass');
    bindSwitch('ytub-auto-download', 'autoDownloadDeferred');
    bindSwitch('ytub-delete-watched', 'deleteWatchedDownloads');
    bindSwitch('ytub-offer-signin', 'offerBrowserSignIn');

    if (autoQualitySelect) {
      autoQualitySelect.addEventListener('change', () => {
        const value = parseInt(autoQualitySelect.value, 10);
        if (value === 360 || value === 720 || value === 1080) {
          post({ type: 'ytunblock:set', key: 'autoDownloadQuality', value });
        }
      });
    }

    if (autoMaxInput) {
      const commitMax = () => {
        const raw = parseInt(autoMaxInput.value, 10);
        if (!Number.isFinite(raw)) {
          renderDownloadSettings((state.data && state.data.settings) || {}, state.data || {});
          return;
        }
        const value = Math.max(50, Math.min(20000, raw));
        autoMaxInput.value = String(value);
        post({ type: 'ytunblock:set', key: 'autoDownloadMaxMB', value });
      };
      autoMaxInput.addEventListener('change', commitMax);
      autoMaxInput.addEventListener('keydown', (event) => {
        if (event.key === 'Enter') {
          event.preventDefault();
          commitMax();
        }
      });
    }

    strategySelect.addEventListener('change', () => {
      post({ type: 'ytunblock:set', key: 'strategyId', value: strategySelect.value });
    });

    shadow.getElementById('ytub-repick').addEventListener('click', () => {
      post({ type: 'ytunblock:action', action: 'repick' });
      close();
    });

    shadow.getElementById('ytub-check').addEventListener('click', () => {
      post({ type: 'ytunblock:action', action: 'checkPins' });
    });

    speedButton.addEventListener('click', () => {
      if (state.speedBusy) {
        return;
      }
      state.speedBusy = true;
      speedButton.disabled = true;
      speedButton.textContent = 'Измеряю…';
      post({ type: 'ytunblock:action', action: 'speedTest' });
    });

    if (browserImportButton) {
      browserImportButton.addEventListener('click', () => {
        if (browserImportButton.disabled) {
          return;
        }
        const browser = browserSelect ? browserSelect.value : 'auto';
        browserImportButton.disabled = true;
        if (browserSelect) {
          browserSelect.disabled = true;
        }
        browserImportButton.textContent = 'Импортирую…';
        post({ type: 'ytunblock:action', action: 'importBrowser', browser });
        if (browserImportResetTimer) {
          window.clearTimeout(browserImportResetTimer);
        }
        browserImportResetTimer = window.setTimeout(resetBrowserImportButton, 20000);
      });
    }

    if (signInPromptBackdrop) {
      signInPromptBackdrop.addEventListener('click', () => hideSignInPrompt());
    }
    if (signInPromptCloseButton) {
      signInPromptCloseButton.addEventListener('click', () => hideSignInPrompt());
    }
    if (signInPromptLaterButton) {
      signInPromptLaterButton.addEventListener('click', () => hideSignInPrompt());
    }
    if (signInPromptNeverButton) {
      signInPromptNeverButton.addEventListener('click', () => {
        hideSignInPrompt();
        post({ type: 'ytunblock:set', key: 'offerBrowserSignIn', value: false });
      });
    }
    if (signInPromptImportButton) {
      signInPromptImportButton.addEventListener('click', () => {
        if (signInPromptBusy) {
          return;
        }
        const browser = signInPromptSelect ? signInPromptSelect.value : 'auto';
        setSignInPromptBusy(true);
        setSignInPromptStatus('Читаю cookies…', 'busy');
        post({ type: 'ytunblock:action', action: 'importBrowser', browser });
      });
    }
    if (signInPrompt) {
      signInPrompt.addEventListener('keydown', (event) => {
        event.stopPropagation();
        if (event.key === 'Escape') {
          event.preventDefault();
          hideSignInPrompt();
          return;
        }
        if (event.key === 'Tab') {
          const focusable = Array.from(
            signInPrompt.querySelectorAll('button:not([disabled]), select:not([disabled])')
          ).filter((element) => element.getClientRects().length > 0);
          if (focusable.length === 0) {
            return;
          }
          const first = focusable[0];
          const last = focusable[focusable.length - 1];
          const active = shadow.activeElement;
          if (!event.shiftKey && active === last) {
            event.preventDefault();
            first.focus();
          } else if (event.shiftKey && (active === first || active === signInPrompt)) {
            event.preventDefault();
            last.focus();
          }
          return;
        }
        if ((event.key === 'ArrowDown' || event.key === 'ArrowUp') && shadow.activeElement !== signInPromptSelect) {
          const controls = [
            signInPromptSelect,
            signInPromptImportButton,
            signInPromptLaterButton,
            signInPromptNeverButton
          ].filter((element) => element && !element.disabled);
          const index = controls.indexOf(shadow.activeElement);
          if (index >= 0) {
            event.preventDefault();
            const step = event.key === 'ArrowDown' ? 1 : -1;
            controls[(index + step + controls.length) % controls.length].focus();
          }
        }
      });
    }

    const updateUrlInput = shadow.getElementById('ytub-update-url');
    if (updateUrlInput) {
      const commitUpdateUrl = () => {
        const value = String(updateUrlInput.value || '').trim();
        updateUrlInput.value = value;
        post({ type: 'ytunblock:set', key: 'updateFeedUrl', value });
      };
      updateUrlInput.addEventListener('change', commitUpdateUrl);
      updateUrlInput.addEventListener('keydown', (event) => {
        if (event.key === 'Enter') {
          event.preventDefault();
          updateUrlInput.blur();
        }
      });
    }

    const checkUpdateButton = shadow.getElementById('ytub-check-update');
    if (checkUpdateButton) {
      checkUpdateButton.addEventListener('click', () => {
        if (checkUpdateButton.disabled) {
          return;
        }
        checkUpdateButton.disabled = true;
        applyUpdateStatus('Проверяем обновления…');
        post({ type: 'ytunblock:action', action: 'checkUpdate' });
      });
    }

    sheet.addEventListener('keydown', (event) => {
      event.stopPropagation();

      if (event.key === 'Escape') {
        event.preventDefault();
        close();
        return;
      }

      if (event.key !== 'Tab') {
        return;
      }

      const focusable = Array.from(sheet.querySelectorAll('button:not([disabled]), select:not([disabled]), input:not([disabled]), [tabindex="0"]'))
        .filter((element) => element.getClientRects().length > 0);
      if (focusable.length === 0) {
        return;
      }

      const first = focusable[0];
      const last = focusable[focusable.length - 1];
      const active = shadow.activeElement;

      if (!event.shiftKey && active === last) {
        event.preventDefault();
        first.focus();
      } else if (event.shiftKey && (active === first || active === sheet)) {
        event.preventDefault();
        last.focus();
      }
    });

    document.addEventListener('keydown', (event) => {
      if (event.key !== 'Escape') {
        return;
      }
      if (state.signInPromptOpen) {
        event.preventDefault();
        event.stopPropagation();
        hideSignInPrompt();
      } else if (state.qualityMenuOpen) {
        closeQualityMenu();
      } else if (state.open) {
        close();
      } else if (state.deferredOpen) {
        closeDeferred();
      } else if (state.downloadsOpen) {
        closeDownloads();
      }
    }, true);

    document.addEventListener('yt-navigate-start', () => {
      closeDeferred();
      closeDownloads();
      closeQualityMenu();
      unbindProgress();
    });

    document.addEventListener('yt-navigate-finish', () => {
      window.setTimeout(() => {
        ensureRoot();
        injectMenu();
        injectGuideItem();
        injectDeferAction();
        injectDownloadAction();
        injectDownloadsGuide();
        bindProgress();
        scanCards();
      }, 80);

      // YouTube sometimes replaces the player and the chips slightly later.
      window.setTimeout(() => {
        injectDownloadAction();
        injectDeferAction();
        bindProgress();
        scanCards();
      }, 600);
    });

    if (state.data) {
      render();
    }
  }

  function ensureRoot() {
    if (!document.body) {
      return;
    }
    if (!host || !host.isConnected) {
      host = null;
      shadow = null;
      sheet = null;
      backdrop = null;
      fallback = null;
      deferredSheet = null;
      deferredBackdrop = null;
      deferredList = null;
      deferredToast = null;
      downloadsSheet = null;
      downloadsBackdrop = null;
      downloadsList = null;
      downloadsActiveList = null;
      qualityMenu = null;
      qualityAnchor = null;
      state.deferredOpen = false;
      state.downloadsOpen = false;
      state.qualityMenuOpen = false;
      build();
    }
  }

  function open() {
    ensureRoot();
    if (!host) {
      return;
    }
    if (state.deferredOpen) {
      closeDeferred();
    }
    if (state.downloadsOpen) {
      closeDownloads();
    }
    closeQualityMenu();
    if (state.open) {
      return;
    }
    state.open = true;
    state.lastFocus = document.activeElement;
    host.classList.add('ytub-open');
    sheet.setAttribute('aria-hidden', 'false');
    post({ type: 'ytunblock:hello' });
    const closeButton = shadow.getElementById('ytub-close');
    if (closeButton) {
      closeButton.focus({ preventScroll: true });
    }
  }

  function close() {
    if (!host || !state.open) {
      return;
    }
    state.open = false;
    host.classList.remove('ytub-open');
    sheet.setAttribute('aria-hidden', 'true');
    if (state.lastFocus && state.lastFocus.isConnected && typeof state.lastFocus.focus === 'function') {
      try {
        state.lastFocus.focus({ preventScroll: true });
      } catch {
        /* ignore */
      }
    }
  }

  function setSignInPromptStatus(text, kind) {
    if (!signInPromptStatus) {
      return;
    }
    signInPromptStatus.textContent = String(text || '');
    signInPromptStatus.dataset.kind = kind || '';
  }

  function setSignInPromptBusy(busy) {
    signInPromptBusy = !!busy;
    for (const element of [
      signInPromptSelect,
      signInPromptImportButton,
      signInPromptLaterButton,
      signInPromptNeverButton,
      signInPromptCloseButton
    ]) {
      if (element) {
        element.disabled = signInPromptBusy;
      }
    }
    if (signInPromptImportButton) {
      signInPromptImportButton.textContent = signInPromptBusy ? 'Импортирую…' : 'Войти из браузера';
    }
  }

  function populateSignInPromptBrowsers(list) {
    if (!signInPromptSelect) {
      return;
    }
    const previous = signInPromptSelect.value;
    const options = Array.isArray(list) && list.length
      ? [['auto', 'Авто (найти, где есть вход)']].concat(
        list
          .filter((item) => item && item.id && String(item.id) !== 'auto')
          .map((item) => [String(item.id), String(item.name || item.id)])
      )
      : BROWSER_OPTIONS.slice();
    if (options.length === 1) {
      options.push(...BROWSER_OPTIONS.slice(1));
    }
    signInPromptSelect.textContent = '';
    for (const [value, label] of options) {
      signInPromptSelect.appendChild(h('option', { value, text: label }));
    }
    if (options.some(([value]) => value === previous)) {
      signInPromptSelect.value = previous;
    }
  }

  function showSignInPrompt(browsers) {
    if (state.signInPromptDismissed) {
      return 'dismissed';
    }
    if (!host || !signInPrompt) {
      return 'missing';
    }
    populateSignInPromptBrowsers(browsers);
    if (state.signInPromptOpen) {
      return 'shown';
    }
    closeQualityMenu();
    state.signInPromptOpen = true;
    signInPromptLastFocus = shadow.activeElement || document.activeElement;
    setSignInPromptBusy(false);
    setSignInPromptStatus('', '');
    host.classList.add('ytub-signin-open');
    signInPrompt.setAttribute('aria-hidden', 'false');
    if (signInPromptBackdrop) {
      signInPromptBackdrop.setAttribute('aria-hidden', 'false');
    }
    if (signInPromptSelect) {
      try {
        signInPromptSelect.focus({ preventScroll: true });
      } catch {
        /* ignore */
      }
    }
    for (const delay of [60, 220]) {
      window.setTimeout(() => {
        if (!state.signInPromptOpen || !signInPromptSelect || !signInPrompt) {
          return;
        }
        const active = shadow.activeElement;
        if (active && active !== host && signInPrompt.contains(active)) {
          return;
        }
        try {
          signInPromptSelect.focus({ preventScroll: true });
        } catch {
          /* ignore */
        }
      }, delay);
    }
    return 'shown';
  }

  function hideSignInPrompt(dismissed) {
    if (dismissed !== false) {
      state.signInPromptDismissed = true;
    }
    if (!state.signInPromptOpen || !host || !signInPrompt) {
      return 'hidden';
    }
    state.signInPromptOpen = false;
    host.classList.remove('ytub-signin-open');
    signInPrompt.setAttribute('aria-hidden', 'true');
    if (signInPromptBackdrop) {
      signInPromptBackdrop.setAttribute('aria-hidden', 'true');
    }
    setSignInPromptBusy(false);
    setSignInPromptStatus('', '');
    const previous = signInPromptLastFocus;
    signInPromptLastFocus = null;
    if (previous && previous.isConnected && typeof previous.focus === 'function'
      && !state.open && !state.deferredOpen && !state.downloadsOpen) {
      try {
        previous.focus({ preventScroll: true });
      } catch {
        /* ignore */
      }
    }
    return 'hidden';
  }

  function resetBrowserImportButton() {
    if (browserImportResetTimer) {
      window.clearTimeout(browserImportResetTimer);
      browserImportResetTimer = 0;
    }
    if (browserImportButton) {
      browserImportButton.disabled = false;
      browserImportButton.textContent = 'Войти из браузера';
    }
    if (browserSelect) {
      browserSelect.disabled = false;
    }
  }

  function escapeText(value) {
    return String(value == null ? '' : value);
  }

  function renderChip(status) {
    const kind = status && status.kind ? status.kind : 'off';
    const label = status && status.label ? status.label : 'Готово';
    if (chip) {
      chip.setAttribute('data-kind', kind);
    }
    if (chipText) {
      chipText.textContent = label;
    }
    const footer = shadow.getElementById('ytub-foot-status');
    if (footer) {
      footer.textContent = label;
    }
    updateMenuDot();
  }

  function renderStrategies(data) {
    if (!strategySelect) {
      return;
    }
    const list = Array.isArray(data.strategies) ? data.strategies : [];
    const signature = list.map((item) => item.id).join('|');
    if (strategySelect.dataset.signature !== signature) {
      strategySelect.textContent = '';
      for (const item of list) {
        const option = document.createElement('option');
        option.value = item.id;
        option.textContent = item.name || item.id;
        strategySelect.appendChild(option);
      }
      strategySelect.dataset.signature = signature;
    }
    const selected = data.strategy && data.strategy.id ? data.strategy.id : '';
    if (selected && strategySelect.value !== selected) {
      strategySelect.value = selected;
    }
    strategySelect.disabled = !!(data.status && data.status.kind === 'busy');
  }

  function renderSwitches(data) {
    const settings = data.settings || {};
    for (const key of Object.keys(switches)) {
      const element = switches[key];
      const value = !!settings[key];
      element.setAttribute('aria-checked', value ? 'true' : 'false');
      element.disabled = false;
    }
    renderDownloadSettings(settings, data);
  }

  function renderDownloadSettings(settings, data) {
    const auto = !!settings.autoDownloadDeferred;
    const quality = Number(settings.autoDownloadQuality) || 720;
    if (autoQualitySelect) {
      autoQualitySelect.disabled = !auto;
      if (shadow.activeElement !== autoQualitySelect && autoQualitySelect.value !== String(quality)) {
        autoQualitySelect.value = String(quality);
      }
    }

    const max = Number(settings.autoDownloadMaxMB) || 500;
    if (autoMaxInput && shadow.activeElement !== autoMaxInput && autoMaxInput.value !== String(max)) {
      autoMaxInput.value = String(max);
    }

    const ffmpeg = data && data.ffmpeg ? data.ffmpeg : null;
    const ffmpegValue = shadow.getElementById('ytub-ffmpeg');
    if (ffmpegValue) {
      const found = !!(ffmpeg && ffmpeg.found);
      ffmpegValue.textContent = found ? 'найден' : 'не найден';
      ffmpegValue.dataset.ok = found ? 'true' : 'false';
      ffmpegValue.title = ffmpeg && ffmpeg.note ? String(ffmpeg.note) : '';
    }
  }

  function renderPins(data) {
    if (!pinsBox) {
      return;
    }
    pinsBox.textContent = '';
    const pins = data.network && Array.isArray(data.network.pins) ? data.network.pins : [];
    if (pins.length === 0) {
      const empty = document.createElement('div');
      empty.className = 'ytub-empty';
      empty.textContent = 'IP не закреплены — используется системный DNS.';
      pinsBox.appendChild(empty);
      return;
    }

    for (const pin of pins) {
      const row = document.createElement('div');
      row.className = 'ytub-pin';
      row.dataset.bad = pin.alive === false ? 'true' : 'false';
      row.dataset.fallback = pin.source && pin.source !== 'DoH' ? 'true' : 'false';
      row.dataset.tls = pin.tlsVerified === false ? 'false' : 'true';
      const tlsNote = String(pin.tlsNote || '');
      row.title = [
        pin.source ? `Источник: ${pin.source === 'DoH' ? 'DoH' : 'системный DNS'}` : '',
        tlsNote
      ].filter(Boolean).join(' · ');

      const dot = document.createElement('span');
      dot.className = 'ytub-pin-dot';

      const host = document.createElement('span');
      host.className = 'ytub-pin-host';
      host.textContent = escapeText(pin.host);

      const meta = document.createElement('span');
      meta.className = 'ytub-pin-ip';
      const ms = pin.tcpConnectMs != null ? ` · ${pin.tcpConnectMs} мс` : '';
      meta.textContent = `${escapeText(pin.ip)}${ms}`;

      row.append(dot, host, meta);
      if (pin.tlsVerified === false) {
        const note = document.createElement('span');
        note.className = 'ytub-pin-note';
        note.textContent = 'TLS не проверен';
        row.appendChild(note);
      }
      pinsBox.appendChild(row);
    }
  }

  function renderMonitor(data) {
    const element = shadow.getElementById('ytub-monitor');
    if (!element) {
      return;
    }
    const monitor = data.monitor || {};
    element.textContent = monitor.label || '—';
    element.title = monitor.detail || '';
  }

  function renderSpeed(data) {
    if (speedValue) {
      const value = Number(data.speedMbps);
      speedValue.textContent = value > 0 ? `${value.toFixed(1)} Мбит/с` : '—';
    }
    const busy = !!data.speedBusy;
    state.speedBusy = busy;
    if (speedButton) {
      speedButton.disabled = busy;
      speedButton.textContent = busy ? 'Измеряю…' : 'Измерить';
    }
  }

  function renderAbout(data) {
    const app = data.app || {};
    const version = shadow.getElementById('ytub-ver');
    const webview = shadow.getElementById('ytub-wv');
    const net = shadow.getElementById('ytub-net');
    if (version) {
      version.textContent = app.version || '—';
    }
    if (webview) {
      webview.textContent = app.webview2 || '—';
    }
    if (net) {
      net.textContent = app.dotnet || '—';
    }

    const footVersion = shadow.getElementById('ytub-foot-version');
    if (footVersion && app.version) {
      const text = `YtUnblock ${app.version} · MIT`;
      if (footVersion.textContent !== text) {
        footVersion.textContent = text;
      }
    }

    const feedInput = shadow.getElementById('ytub-update-url');
    const feedUrl = typeof data.updateFeedUrl === 'string' ? data.updateFeedUrl : '';
    if (feedInput && shadow.activeElement !== feedInput && feedInput.value !== feedUrl) {
      feedInput.value = feedUrl;
    }
  }

  const UPDATE_BUSY_PREFIXES = [
    'Проверяем обновления…',
    'Скачивание обновления…',
    'Проверяем контрольную сумму…',
    'Запускаем установщик…'
  ];
  const UPDATE_ERROR_PREFIXES = ['Не удалось', 'Адрес обновлений не задан'];
  const UPDATE_OK_PREFIXES = ['У вас последняя версия', 'Установщик обновления запущен'];

  // Called from C# (window.__ytubUpdateStatus(jsonString)); never touches state.data,
  // so a coalesced applyState push does not reset the updater status line.
  function applyUpdateStatus(text) {
    const message = String(text == null ? '' : text);
    if (!shadow) {
      return;
    }
    const statusEl = shadow.getElementById('ytub-update-status');
    if (statusEl) {
      const busy = UPDATE_BUSY_PREFIXES.some((prefix) => message.startsWith(prefix));
      const bad = UPDATE_ERROR_PREFIXES.some((prefix) => message.startsWith(prefix));
      const good = UPDATE_OK_PREFIXES.some((prefix) => message.startsWith(prefix));
      statusEl.textContent = message;
      statusEl.dataset.kind = busy ? 'busy' : (bad ? 'error' : (good ? 'ok' : ''));
    }
    const button = shadow.getElementById('ytub-check-update');
    if (button) {
      button.disabled = UPDATE_BUSY_PREFIXES.some((prefix) => message.startsWith(prefix));
    }
  }

  function renderToast(data) {
    if (!toast || !data.toast || !data.toast.text) {
      return;
    }
    const stamp = String(data.toast.at || '');
    if (stamp === state.lastToastAt) {
      return;
    }
    state.lastToastAt = stamp;
    toast.textContent = data.toast.text;
    toast.classList.add('ytub-show');
    window.setTimeout(() => toast.classList.remove('ytub-show'), 3200);
  }

  function render() {
    if (!shadow || !state.data) {
      return;
    }
    const data = state.data;
    renderChip(data.status);
    renderStrategies(data);
    renderSwitches(data);
    renderPins(data);
    renderMonitor(data);
    renderSpeed(data);
    renderAbout(data);
    renderToast(data);
    renderDeferred();
    renderDownloads();
    syncCardStates();
    syncCardMenus();
  }

  function scheduleInject() {
    if (state.injectTimer) {
      return;
    }
    state.injectTimer = window.setTimeout(() => {
      state.injectTimer = 0;
      injectMenu();
      injectGuideItem();
      injectDeferAction();
      injectDownloadAction();
      injectDownloadsGuide();
      bindProgress();
    }, 220);
  }

  function startObserver() {
    if (state.observer || !document.documentElement) {
      return;
    }
    state.observer = new MutationObserver(scheduleInject);
    state.observer.observe(document.documentElement, { childList: true, subtree: true });
  }

  function onReady() {
    if (!document.body) {
      window.setTimeout(onReady, 100);
      return;
    }
    build();
    injectMenu();
    injectGuideItem();
    injectDeferAction();
    injectDownloadAction();
    injectDownloadsGuide();
    bindProgress();
    installCardActions();
    startObserver();
    post({ type: 'ytunblock:ready' });

    window.setTimeout(() => {
      state.fallbackEligible = true;
      syncFallback();
    }, 5000);

    window.setTimeout(() => {
      post({ type: 'ytunblock:hello' });
    }, 350);
  }

  window.__ytubUpdateStatus = function (text) {
    applyUpdateStatus(text);
  };

  window.__ytubShowSignInPrompt = function (browsers) {
    return showSignInPrompt(browsers);
  };

  window.__ytubHideSignInPrompt = function () {
    return hideSignInPrompt();
  };

  window.__ytubBrowserImportResult = function (result) {
    resetBrowserImportButton();
    const data = result || {};
    if (!state.signInPromptOpen) {
      return 'idle';
    }
    if (data.success) {
      hideSignInPrompt();
      return 'closed';
    }
    setSignInPromptBusy(false);
    setSignInPromptStatus(
      String(data.message || 'Не удалось импортировать cookies. Попробуйте другой браузер.'),
      'error'
    );
    return 'error';
  };

  window.YtUnblock = {
    open,
    close,
    isOpen: () => state.open,
    applyState(payload) {
      state.data = payload || {};
      render();
      updateMenuDot();
    },
    setSpeedBusy(value) {
      state.speedBusy = !!value;
      renderSpeed({ speedBusy: state.speedBusy, speedMbps: state.data ? state.data.speedMbps : 0 });
    },
    toast(text) {
      if (!toast) {
        return;
      }
      toast.textContent = String(text || '');
      toast.classList.add('ytub-show');
      window.setTimeout(() => toast.classList.remove('ytub-show'), 3200);
    },
    _debug: {
      menuFound: () => state.menuFound,
      signInPromptOpen: () => state.signInPromptOpen,
      signInPromptDismissed: () => state.signInPromptDismissed,
      injectMenu,
      fallback: () => fallback,
      open,
      openDeferred,
      openDeferredEmpty() {
        openDeferred();
        state.emptyPreview = true;
        renderDeferredList();
      },
      closeDeferred,
      openDownloads,
      openDownloadsEmpty() {
        openDownloads();
        downloadsEmptyPreview = true;
        renderDownloadsList();
      },
      closeDownloads,
      toggleQuality: () => {
        if (!downloadActionButton) {
          return state.downloadActionFound ? 'not-ready' : 'missing';
        }
        toggleQualityMenu(downloadActionButton);
        return state.qualityMenuOpen ? 'opened' : 'closed';
      },
      clickQuality(quality) {
        if (!qualityMenu) {
          toggleQualityMenu(downloadActionButton);
        }
        const item = qualityMenu && qualityMenu.querySelector(`[data-quality="${Number(quality)}"]`);
        if (!item) {
          return 'missing';
        }
        item.click();
        return 'clicked';
      },
      downloadActionFound: () => state.downloadActionFound,
      downloadGuideFound: () => !!document.getElementById(DL_GUIDE_ID),
      downloadsCount: downloadCount,
      scrollDownloads() {
        if (!shadow) {
          return 'no-shadow';
        }
        const element = shadow.getElementById('ytub-dl-active');
        if (!element) {
          return 'missing';
        }
        element.scrollIntoView({ block: 'center' });
        return 'ok';
      },
      downloadItems: () => downloadItems().map((item) => `${item.id}:${item.status}:${item.percent || 0}`),
      clickDelete(id) {
        if (!downloadsList) {
          return 'no-list';
        }
        const card = downloadsList.querySelector(`[data-id="${String(id)}"]`);
        if (!card) {
          return 'missing';
        }
        const button = card.querySelector('.ytub-def-remove');
        if (!button) {
          return 'no-button';
        }
        button.click();
        return 'clicked';
      },
      clickResume(id) {
        if (!downloadsList) {
          return 'no-list';
        }
        const card = downloadsList.querySelector(`[data-id="${String(id)}"]`);
        if (!card) {
          return 'missing';
        }
        const button = card.querySelector('.ytub-dl-resume');
        if (!button) {
          return 'no-button';
        }
        button.click();
        return 'clicked';
      },
      clickDefer: () => {
        if (deferActionButton) {
          deferActionButton.click();
          return 'clicked';
        }
        return state.deferActionFound ? 'not-ready' : 'missing';
      },
      ensureDeferred() {
        const videoId = currentVideoId();
        if (!videoId) {
          return 'no-video';
        }
        if (findDeferredItem(videoId)) {
          return 'already';
        }
        post({ type: 'ytunblock:deferred', op: 'add', video: collectVideoInfo(videoId) });
        return 'added';
      },
      progress() {
        const video = state.progressVideo;
        const item = findDeferredItem(state.progressVideoId);
        return {
          videoId: state.progressVideoId,
          bound: !!video,
          current: video ? Number(video.currentTime) || 0 : 0,
          duration: video ? Number(video.duration) || 0 : 0,
          watched: item ? Number(item.watchedSec) || 0 : 0,
          deferred: !!item
        };
      },
      seekToRatio(ratio) {
        const video = document.querySelector('video.html5-main-video') || document.querySelector('video');
        if (!video || !Number.isFinite(video.duration) || video.duration <= 0) {
          return 'no-video';
        }
        const value = Math.max(0, Math.min(1, Number(ratio) || 0));
        video.currentTime = video.duration * value;
        // Real timeupdate path, not a direct store call (BUG-60).
        video.dispatchEvent(new Event('timeupdate'));
        return `seek:${value.toFixed(2)}`;
      },
      deferActionFound: () => state.deferActionFound,
      guideFound: () => !!document.getElementById(DEFER_GUIDE_ID),
      miniGuideFound: () => !!document.getElementById(DEFER_MINI_ID),
      cardCount: () => document.querySelectorAll('.ytub-card-actions').length,
      cards() {
        return Array.from(document.querySelectorAll('.ytub-card-actions')).slice(0, 30).map((actions) => {
          const card = actions.closest(CARD_SELECTOR);
          const rect = actions.getBoundingClientRect();
          return {
            videoId: actions.dataset.videoId || '',
            title: card ? cardTitle(card) : '',
            channel: card ? cardChannel(card) : '',
            duration: card ? cardDuration(card) : 0,
            deferred: !!findDeferredItem(actions.dataset.videoId),
            width: Math.round(rect.width),
            height: Math.round(rect.height)
          };
        });
      },
      cardRects() {
        return Array.from(document.querySelectorAll('.ytub-card-actions')).slice(0, 30).map((actions) => {
          const rect = actions.getBoundingClientRect();
          return {
            videoId: actions.dataset.videoId || '',
            left: Math.round(rect.left),
            top: Math.round(rect.top),
            right: Math.round(rect.right),
            bottom: Math.round(rect.bottom)
          };
        });
      },
      clickCardAction(index, action) {
        const actions = document.querySelectorAll('.ytub-card-actions')[Number(index) || 0];
        if (!actions) {
          return 'missing';
        }
        const button = actions.querySelector(`[data-action="${String(action)}"]`);
        if (!button) {
          return 'no-button';
        }
        button.click();
        return 'clicked';
      },
      openCardMenu(index) {
        const actions = document.querySelectorAll('.ytub-card-actions')[Number(index) || 0];
        const card = actions && actions.closest(CARD_SELECTOR);
        if (!card) {
          return 'missing';
        }
        const trigger = [...card.querySelectorAll('button, yt-icon-button, [role="button"]')]
          .find((button) => !button.closest('.ytub-card-actions') && (
            button.matches('ytd-menu-renderer #button, ytd-menu-renderer button')
            || button.matches('button[aria-label="Ещё"], button[aria-label="More"], button[aria-label*="Действия"], button[aria-label*="меню"]')
            || button.matches('yt-icon-button[aria-label="Ещё"], yt-icon-button[aria-label="More"]')));
        if (!trigger) {
          return 'no-trigger';
        }
        state.cardMenuOwner = { card, at: Date.now() };
        trigger.click();
        return 'clicked';
      },
      cardMenuItems: () => document.querySelectorAll('.ytub-card-menu-item').length,
      cardMenuLabels: () => Array.from(document.querySelectorAll('.ytub-card-menu-item'))
        .map((item) => `${item.dataset.action}:${item.textContent.trim()}`),
      hoverCard(index) {
        const actions = document.querySelectorAll('.ytub-card-actions')[Number(index) || 0];
        const card = actions && actions.closest('.ytub-card');
        if (!card) {
          return 'missing';
        }
        clearCardHover();
        card.classList.add('ytub-card-hover');
        return getComputedStyle(actions).opacity;
      },
      clearHover: clearCardHover,
      scanCards,
      deferredCount
    }
  };

  window.addEventListener('error', (event) => {
    post({ type: 'ytunblock:scriptError', message: String(event.message || 'unknown') });
  });

  post({ type: 'ytunblock:boot', href: location.href });
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', onReady, { once: true });
  } else {
    onReady();
  }
})();
