# Web injection protocol (Android WebView)

Файл: `app/src/main/assets/web/inject.js`.
Назначение: встроить кнопки YtUnblock в родной интерфейс `m.youtube.com` (шапка, нижняя навигация, панель плеера, превью видео в лентах) и связать их с нативным мостом. Отдельной плавающей капсулы нет; на превью карточек выводятся компактные кнопки «Отложить»/«Скачать» поверх миниатюры (см. раздел 4). Скрипт не является частью YouTube: при отсутствии моста или на чужом хосте он молча выходит.

## 1. Загрузка и guard

- Загружается в main frame на `document start` (WebViewAssetLoader или `evaluateJavascript`).
- Выходит, если:
  - уже стоит `window.__ytuInjected`;
  - `window.top !== window`;
  - host не `youtube.com` / поддомен / `youtu.be` (страницы входа Google остаются чистыми);
  - нет `window.YtuNative` или `YtuNative.pageAction` не функция.
- Весь код в IIFE, `'use strict'`, ES5-синтаксис, без библиотек, сети, `eval`, `new Function`, `innerHTML`. SVG-иконки создаются через `createElementNS`.
- После старта: один `MutationObserver`, один постоянный `setInterval(700)`, один набор слушателей.
  Временный poll (100 мс) ждёт появления `document.body` и очищается.
- В фоне (`document.hidden`, `pagehide`) основной `setInterval` останавливается и перезапускается при возврате на страницу (`visibilitychange`/`pageshow`), чтобы не тратить батарею и CPU.

## 2. Мост

Точные имена, синхронные вызовы:

```js
YtuNative.pageAction(action: string, payloadJson: string): string // JSON
YtuNative.hello(): string                                          // JSON
YtuNative.log(level: string, message: string)
YtuNative.onUrlChanged(url: string)
window.YtuNativeEvent(json: string)                                // вызов из Kotlin
```

`pageAction` может вернуть `""`, `"null"`, `"true"`, JSON-объект или JSON-строку. Ответ разбирается терпимо:
успех - если нет `ok:false` / `success:false` и нет непустого `error`. Ошибка показывается как
`Не удалось: <error>`.

### Используемые действия

| action | Когда | payload |
|---|---|---|
| `background` | кнопка «Фон» в панели управления плеером (`#ytu-bg`); авто-фон при скрытии страницы | вручную `{videoId,title,channel}`; автоматически `{videoId,title,channel,positionMs,auto:true}` |
| `warm` | один раз на `videoId` при входе на `/watch`, `/shorts/`, `/live/` | `{videoId}` |
| `defer` | «Отложить» в контекстном блоке шторки на странице видео; кнопка-закладка на превью любой карточки в ленте/поиске/канале/рекомендациях/шортсах | `{videoId,title,channel,url}` (`url` — `https://www.youtube.com/watch?v=<id>`; на watch-странице из шторки — `{videoId,title,channel}` без `url`, нативный слой сам строит watch-URL) |
| `download` | «Скачать» в контекстном блоке шторки и кнопка-стрелка на превью карточки | те же поля, что у `defer` |
| `isDeferred` | при входе на видео, при открытии шторки, после возврата в приложение; для карточек — лениво через `IntersectionObserver`, когда превью появляется на экране | `{videoId}` |
| `isDownloaded` | то же + троттлинг-опрос, пока шторка открыта и идёт скачивание; для карточек — опрос активных скачиваний с backoff 1.5→15 с (до 5 минут); `true` только при статусе `DONE` | `{videoId}` |
| `openDeferred` | кнопка «Отложенные» в нижней навигации (`#ytu-nav-deferred`) и большая кнопка в шторке (`#ytu-open-deferred`) | `{}` |
| `openDownloads` | кнопка «Загрузки» в нижней навигации (`#ytu-nav-downloads`) и большая кнопка в шторке (`#ytu-open-downloads`) | `{}` |
| `checkUpdate` | текстовая кнопка «Проверить обновления» в шторке (`#ytu-check-update`) | `{}` |
| `playerState` | при старте, открытии шторки, возврате в foreground | `{}` |
| `status` | fallback, если нет `hello()` | `{}` |
| `openDiagnostics` | страницей не вызывается | - |
| `openSettings` | страницей не вызывается: шестерёнка `#ytu-gear` открывает нашу шторку | - |
| `playPause`, `stop`, `toast` | страницей не вызываются; остаются доступными для нативного UI | - |

`hello()` вызывается при открытии шторки (и повторно при возврате в foreground, если шторка открыта).
`openDeferred` и `openDownloads` (из навигации или шторки) открывают нативный экран библиотеки внутри приложения; шторка закрывается после успешного вызова (при ошибке показывается тост `Не удалось: <error>`, шторка остаётся открытой; для кнопок навигации она и так закрыта).
`openDiagnostics`/`openSettings` нативный мост может поддерживать, но web-оболочка их не отправляет: `openSettings` в web-сборке всё равно пропускается (`openMain` не запускает `MainActivity`).

`checkUpdate`: страница вызывает `YtuNative.pageAction('checkUpdate', '{}')` и **всегда закрывает шторку**. Если нативный слой ещё не знает действие (`{"ok":false,"error":"unknown action"}`) или вернул ошибку, в лог уходит `warn` `inject:checkUpdate: ...`, тост не показывается. Нативный обработчик `checkUpdate` добавляется отдельной задачей.

### Поток «Фон»

`background` — это только команда: `{"ok":true}` значит «принято», а не «играет». После `ok` страница
показывает нейтральный тост `Готовим поток…` (3 с) и ждёт событие плеера:

| `state` | Поведение страницы |
|---|---|
| `resolving` | тост не меняется; кнопка «Фон» показывает `…` (иконка скрыта), повторный тап по тому же `videoId` игнорируется |
| `ready` | тост `Играет в фоне`, кнопка подсвечивается красным фоном, защита от двойного тапа снимается |
| `error` | тост `Фон: <error>` (5 с), кнопка возвращается в обычный вид; нативная сторона сама возвращает видео на странице |

Таймаут страховки: 20 с от команды (30 с после `resolving`), затем `Фон: не удалось запустить`.
Если `videoId` не определён — тост `Не удалось определить видео` и `log("warn", ...)`.
Ошибка моста (`{"ok":false,"error":...}`) показывается как `Фон: <error>`, а не как «Играет в фоне».

Кнопка «Фон» (`#ytu-bg`) живёт в плеере (см. раздел 4): на мобильном плеере `m.youtube.com` она закреплена внутри `#player-container-id` справа от кнопки полноэкранного режима, ручной запуск идёт оттуда.
Payload ручной кнопки — `{videoId,title,channel}` без `auto` и `positionMs`.

`warm` вызывается один раз на `videoId` (карта на 64 id) после определения контекста; повторные события
навигации для того же id запрос не повторяют. Поле `quality` не передаётся: нативный слой берёт
настройку приложения — ту же, что использует `background`.

### Авто-фон при скрытии страницы

Чтобы звук не прерывался при выключении экрана, Home и переключении приложения, страница сама
инициирует тот же `background`, что и кнопка «Фон», но только если на странице прямо сейчас играет видео.
Решение принимает `maybeAutoBackground()`; все триггеры идемпотентны в пределах одного скрытия.

- Триггеры: `visibilitychange` при `document.hidden === true`; `pagehide`; глобальная синхронная
  `window.__ytuOnHidden()` — страховка из нативного `onStop()` (WebView может не прислать
  `visibilitychange` при погашенном экране).
- Условия запуска (все обязательны):
  - скрипт запущен, `state.ctx` существует и `state.ctx.videoId` не пуст;
  - путь страницы `/watch` (с `/`), `/shorts/<id>` или `/live/<id>`; `/embed/...` и `youtu.be`
    без редиректа игнорируются; контекст сверяется с текущим URL (при расхождении берётся свежий);
  - найден `<video>` (перебор `document.querySelectorAll('video')`) с `!paused && !ended && currentTime > 0`;
    если видео нет, оно на паузе или `currentTime === 0` — ничего не происходит;
  - не активен `state.bgPending` (ручной или авто-запуск уже идёт);
  - `state.player` не сообщает уже играющий (`playing`) или `resolving` фоновый плеер с тем же `videoId`;
  - в этом скрытии авто-фон ещё не отправлялся (`state.hiddenBgSent === false`).
- Payload: `{videoId, title, channel, positionMs: Math.round(currentTime * 1000), auto: true}`.
  Ручная кнопка «Фон» шлёт `{videoId, title, channel}` без `auto` и `positionMs`.
- Латч `state.hiddenBgSent` ставится до синхронного вызова моста. Повторные триггеры в том же
  скрытии (`visibilitychange` + `pagehide` + `__ytuOnHidden`) возвращают `false` и второй `background`
  не шлют. Латч сбрасывается при возврате в foreground (`visibilitychange` с `hidden === false`)
  и в `__ytuResumeFromBackground`; при ошибке моста в том же скрытии повтора нет.
- Ответ `ok` обрабатывается как ручной поток: `bgPending = true`, `bgVideoId`, таймер 20 с,
  ожидание событий плеера `resolving`/`ready`/`error`; тост «Готовим поток…» показывается только
  если страница ещё видима (`!document.hidden`). Ошибка моста (`ok:false`) приходит без тоста —
  только `log("warn", "inject:auto-bg: ...")`.
- Нативный слой сам ставит страницу на паузу и mute (как для ручной кнопки); страница только
  инициирует команду и не мешает существующему ожиданию события.
- Опрос `isDownloaded` (`pollDownloadState()` в `tick`) на авто-фон не влияет.

Глобальные функции для нативного слоя:

| Функция | Назначение |
|---|---|
| `window.__ytuOnHidden(): boolean` | синхронная страховка из `onStop()`; `true` — авто-команда `background` отправлена этим вызовом, `false` — нет (не видео, видео не играет, уже идёт запуск или уже отправлено в этом скрытии) |
| `window.__ytuResumeFromBackground(positionMs, play): boolean` | вернуть воспроизведение на страницу: для всех `<video>` снимает mute (`muted = false` и удаление атрибута `muted`), при конечном `positionMs > 0` выставляет `currentTime = positionMs / 1000`, при `play !== false` вызывает `v.play()` (promise `.catch` игнорируется); сбрасывает состояние фонового ожидания/подсветки (`bgPending`, `bgVideoId`, таймер, `state.player = null`, `updatePlayerUi()`) и латч скрытия. Возвращает `true`, если найден хотя бы один `<video>` и удалось снять mute; иначе `false`. `YtuNative.pageAction('stop')` не вызывает — нативный слой останавливает ExoPlayer сам, если получил `true`. |
| `window.YtuClosePanel(): boolean` | закрыть шторку, если она открыта (для нативной кнопки back до `goBack()`); `true` — шторка была закрыта |

Эти функции, как и `window.__ytuInjected`, определяются только после прохождения guard (youtube.com и
рабочий `YtuNative.pageAction`); при отсутствии моста скрипт молча выходит и глобалы не создаются.

### Ответ `hello()` и `isDeferred` / `isDownloaded`

Точная схема не зафиксирована, парсер принимает плоские и вложенные варианты:

```json
{
  "ok": true,
  "version": "1.0.0",
  "tunnel": true,
  "httpPort": 1080,
  "signedIn": true
}
```

Это фактический ответ `WebBridge.hello()` (`tunnel` - обход запущен, `httpPort` - порт локального
HTTP-прокси, `signedIn` - cookies аккаунта). Парсер также принимает вложенный вариант:

```json
{
  "vpn": { "enabled": true, "port": 1080 },
  "account": { "loggedIn": true, "email": "user@example.com" }
}
```

Поддерживаются `vpnEnabled`, `bypassEnabled`, `enabled`, `running`, `connected`, `vpnOn`,
`tunnel`, `tunnelRunning`; `port`, `httpPort`, `proxyPort`, `socksPort`, `proxy_port`;
`loggedIn`, `signedIn`, `authenticated`, `account`, `cookies.valid`. Неизвестное значение
показывается как `неизвестно` / `нет данных` / `-`.

Флаги `isDeferred` / `isDownloaded` принимают `true/false`, `"true"/"false"`, `1/0`, `{value:...}`,
`{deferred:...}`, `{downloaded:...}`, `{exists:...}`. Если ответ не распознан, состояние кнопок
не меняется (остаётся нейтральным).

Необязательные счётчики для бейджей шторки (текущий `WebBridge.hello()` их не присылает — бейджи скрыты):
`deferredCount` / `deferredTotal` / `deferredSize` / `deferredItems` (или `deferred` как массив/объект с `length`/`items`);
`downloadsTotal` / `downloadCount` / `downloadsCount` / `downloadItems` (или `downloads`); `downloadsActive` / `activeDownloads` / `downloadsRunning` / `downloads_active` / `activeDownloadCount`.
Значение — число, числовая строка, массив или `{items:[...]}`.

### События `YtuNativeEvent`

Фактический `WebBridge.pushEvent()` отправляет состояние плеера без поля `type`:

```json
{"ok":true,"playing":true,"videoId":"...","title":"...","positionMs":0,"durationMs":0,"state":"ready","error":null}
```

Контракт также допускает `"type":"player"`. Парсер принимает оба варианта; событие с другим
`type` игнорируется. `state` — `idle` / `resolving` / `ready` / `error`, `error` — текст или `null`.
Состояние влияет на оформление: кнопка «Фон» подсвечивается, плитка `Фон` в шторке показывает
`Играет` / `Пауза` / `Готовим…` / `Ошибка` / `Выключен`. Поток «Фон» описан в разделе 2.
`playerState` возвращает ту же схему и используется для начальной синхронизации.

Дополнительно (на будущее; текущий `WebBridge` таких событий не шлёт) страница терпимо принимает
события скачивания: `{"type":"download","videoId":"...","state":"running"|"done"|"error"|"failed","progress":0.42|"42%"|42,"percent":42,"error":"..."}`
(или массив таких объектов). `progress` в диапазоне `(0..1]` без `percent`/`progressPercent` считается долей и
умножается на 100; `done/completed/ready/finished` → «Скачано»; `error/failed` → «Ошибка загрузки».
События для другого `videoId` игнорируются. Пока родной слой не шлёт такие события, статус скачивания
для текущего видео определяется локально: после успешного `download` кнопка показывает «Скачивается…»,
пока шторка открыта — троттлинг-опрос `isDownloaded` раз в 1.5 с (не дольше 5 минут), плюс свежий
`isDownloaded` при каждом открытии шторки и возврате в приложение.

## 3. Определение контекста (приоритет - URL)

| Страница | Правило | videoId |
|---|---|---|
| Видео | `/watch` + `?v=` | из query |
| Shorts | `/shorts/<id>` | из path |
| Live | `/live/<id>` | из path |
| Embed | `/embed/<id>` | из path |
| youtu.be | `/<id>` | из path |

ID проверяется как `[A-Za-z0-9_-]{11}`. Если ID нет - это лента/поиск/канал.
Заголовок: профильные `h1` YouTube, иначе `document.title` с удалением `(n)` и ` - YouTube`.
Канал: ссылка `/@...` или `/channel/...` в блоке владельца, иначе поиск такой ссылки
в 4 родителях заголовка. Если не найдено - пустая строка; videoId всё равно уходит нативно.

## 4. UI

Корень `#ytu-root`: `position:fixed; inset:0; z-index:2147483000; pointer-events:none`,
`max-width:100vw`, `-webkit-text-size-adjust:100%`. Внутри `#ytu-root` только два узла: `#ytu-toast` и
`#ytu-panel` (оверлей шторки). Все стили inline с `!important`, у всех элементов `box-sizing:border-box`.
Плавающей капсулы (`#ytu-capsule`) и плавающей шестерёнки нет; старые `.ytu-card-actions`/`.ytu-card-btn`
при сборке UI удаляются. Кнопки на превью карточек — отдельный слой `[data-ytu-thumb-actions="1"]`
(см. «Кнопки на превью видео» ниже), он живёт внутри карточек YouTube, а не в `#ytu-root`.

### Встраивание в родной интерфейс

Общий принцип: `ensureEmbedded()` вызывается из `render()`, `tick()` (раз в 700 мс), `scheduleScan()`
(debounce 800 мс после мутаций DOM), `yt-navigate-finish`/`popstate`/`hashchange` и сразу после сборки UI.
Все встроенные кнопки — настоящие `<button type="button">` с `data-ytu-ui="1"`, `data-ytu-embed="1"`, `data-ytu="1"`,
фокусируемые без `tabindex`, без дубликатов (один и тот же узел переставляется/переиспользуется, а не создаётся заново).
`cleanupEmbedded()` при пересборке `#ytu-root` снимает встроенные кнопки, восстанавливает `position` fallback-контейнера
и снимает нашу скрытость родных пунктов навигации.

#### Шестерёнка в верхней панели (`#ytu-gear`)

- Якорь ищется в областях по порядку: `ytm-mobile-topbar-renderer`, `ytm-header-renderer`, `header`,
  `ytd-masthead`, `#masthead`, `[role="banner"]` (берётся первый видимый).
- Внутри области кандидаты по порядку: `a#logo`, `#logo`, `ytm-logo`, `.mobile-topbar-logo`, `.yt-logo`,
  `.mobile-topbar-title`, `.yt-mobile-topbar-title`, `[class*="topbar-logo"]`, `[class*="topbar-title"]`,
  `[class*="masthead-logo"]`. Если кандидат — не ссылка, но лежит внутри `<a>`, якорем становится эта ссылка.
- Fallback: первая ссылка `a[href="/"]` (или `href=""`), содержащая `svg`/`img`/`yt-icon`/`ytm-logo`/`[class*="logo"]`
  либо текст/`aria-label` со словом YouTube.
- Если сразу за ссылкой-логотипом (или внутри неё) есть отдельный элемент с текстом ровно `YouTube` (`.mobile-topbar-title`
  и т.п., без вложенных ссылок), кнопка вставляется **после названия**, иначе — сразу после ссылки-логотипа. Вставка идемпотентна:
  если `#ytu-gear` уже следующий элемент после якоря, DOM не трогается; если YouTube пересоздал шапку — узел переставляется в новую.
- Стиль: `inline-flex` 40×40 (на ширине ≥600px — 44×44), прозрачный фон, `border-radius:50%`, цвет `#f1f1f1`,
  SVG-шестерёнка 22px (24px на широких), `margin:0 2px 0 0`, `flex:0 0 auto`, `aria-haspopup="dialog"`,
  `title`/`aria-label` «Настройки YtUnblock». Клик открывает нашу шторку (`openPanel`), не вызывая `openSettings`.
- Если якорь не найден (нет шапки/логотипа), кнопка отсоединяется; других плавающих запасных кнопок нет.

#### Нижняя навигация (`#ytu-nav-deferred`, `#ytu-nav-downloads`)

- Панель ищется по селекторам: `ytm-pivot-bar-renderer`, `ytm-bottom-bar-renderer`, `ytm-bottom-navigation-renderer`,
  `#pivot-bar`, `.pivot-bar` (первая видимая). Если панели нет (полноэкранный режим без неё, страница без навигации) —
  кнопки не вставляются (отсоединяются), скрытые родные пункты восстанавливаются.
- Пункты: `ytm-pivot-bar-item-renderer` внутри панели; если таких нет — `[class*="pivot-bar-item"]` (вложенные дубликаты
  отбрасываются). Если не найдено и это — контейнер разворачивается через `navContainerGuess`/разворачивание
  одно-дочерних обёрток (пока тег/класс не похож на `item`), а его дочерние элементы считаются пунктами.
- Наши кнопки никогда не принимаются за обёртку/пункт: `navContainerGuess` берёт первый «чужой» дочерний элемент
  (`firstForeignChild`, пропуская `data-ytu-ui="1"`), разворот останавливается на нашем узле, а `placeNavPair`
  не вызывается для `container`, совпадающего с нашей кнопкой или её потомком. Это чинит реальный кейс
  `m.youtube.com`: при загрузке `ytm-pivot-bar-renderer` бывает пустым, мы вставляем туда пару кнопок, а YouTube
  затем дорисовывает свои вкладки (раньше `bar.children[0]` оказывался нашей кнопкой с двумя span-детьми,
  и `appendChild` бросал «The new child element contains the parent»).
- Скрытие Shorts: текст/`aria-label`/`title`/`icon`/`href` пункта содержит `shorts` или `шортс`. Скрытие «+»/создания:
  текст ровно `+`/`＋`/`plus`, либо слова `создать`/`создание`/`create`/`upload`/`загрузить`, либо `icon`-атрибуты
  `add`/`plus`/`create`/`upload`, либо `create_video`/`video_create`/`plus_create`/`/create` в атрибутах.
  Защита от ложного скрытия: если один элемент содержит также `главная`/`home`/`подписки`/`subscriptions` (это обёртка,
  а не пункт), он не скрывается.
- Скрытие обратимо: пункту ставится `data-ytu-hidden="1"` и inline `display:none !important` (прежнее значение
  `display` запоминается в expandо `__ytuPrevDisplay`). На каждом проходе пункты перепроверяются: если YouTube
  переиспользовал элемент под другую вкладку (текст больше не Shorts/create) — `display` возвращается, атрибут снимается.
  `display:none` не оставляет пустых дыр в flex-панели. Родные «Главная», «Подписки», «Вы» не трогаются.
- Наши кнопки — `<button type="button">` с id `ytu-nav-deferred` (`data-a="openDeferred"`) и `ytu-nav-downloads`
  (`data-a="openDownloads"`), вставляются в тот же контейнер, что и родные пункты (обычно `.pivot-bar`).
  Порядок: после «Главная» / перед «Подписки» / перед «Вы»; итог — Главная, Отложенные, Загрузки, Подписки, Вы.
  Если «Подписки»/«Вы» не найдены, паровое размещение идёт после «Главная» или в конец контейнера. Повторный проход
  не меняет DOM, если порядок уже верный.
- Стиль: `display:flex; flex-direction:column; align-items:center; justify-content:center; gap:2px; flex:1 1 0;
  min-width:44px; max-width:96px; height:56px; min-height:56px; padding:4px 2px 2px; background:transparent; border:0;
  border-radius:0; color:#AAAAAA; font: 500 10px/1 Roboto...; white-space:nowrap`. Иконка 22px в обёртке 24×24
  (bookmark для «Отложенные», download-стрелка в лотке для «Загрузки»), подпись 10px. Нажатие/фокус/наведение —
  `#F1F1F1 !important` (правила в `#ytu-focus-style`). `title`/`aria-label` «Отложенные»/«Загрузки».
  Клик вызывает `openDeferred`/`openDownloads` (`{}`), как кнопки разделов в шторке.

#### Кнопка «Фон» в плеере (`#ytu-bg`)

- Показывается только на странице видео (`state.ctx.videoId` не пуст: `/watch`, `/shorts/`, `/live/` и т.п.).
  На ленте/поиске/канале кнопка отсоединяется от DOM; при возврате на видео — встраивается снова.
- Три режима (`state.ui.bgMode`), выбор по реальному DOM:
  1. **`native`** — родная панель управления десктопного типа. Селекторы по порядку (в каждом берутся только видимые узлы,
     до 8): `.html5-video-player .ytp-right-controls`, `.ytp-right-controls`, `.html5-video-player .ytp-chrome-controls`,
     `.ytp-chrome-controls`, `.html5-video-player .ytp-chrome-bottom`, `.ytp-chrome-bottom`, `ytm-player .ytm-player-controls`,
     `ytm-player .ytp-right-controls`, `ytm-player .ytp-chrome-bottom`, `.ytm-player-controls`, `.ytm-player-controls-right`,
     `.ytm-player-right-controls`, `ytm-player-controls`, `.ytm-player .player-controls`, `.player-controls-right`.
     Кандидаты скорируются (корневой плеер содержит `<video>` +4, видео не на паузе +2, ненулевая площадь +1 и вес площади);
     кнопка добавляется последним ребёнком в контейнер контролов. Быстрый путь: если кнопка уже в native-контейнере,
     контейнер присоединён, корневой плеер видим и содержит `<video>` — хост не перевыбирается.
  2. **`overlay`** — реальный мобильный плеер `m.youtube.com` (см. раздел «Реальный DOM»). Хост — `#player-container-id`
     (фиксированный контейнер с точным прямоугольником плеера, содержит `<video>`; берётся только видимый, с ненулевой
     площадью ≥80×45). Кнопка добавляется последним ребёнком `#player-container-id`:
     `position:absolute; z-index:25; right:80px; bottom:33px` — справа от кнопки полноэкранного режима
     (`.player-controls-bottom-right`, 48×44, `right:24px; bottom:30px`), в одном ряду с таймером
     (`.player-controls-bottom-left`) и дорожкой прогресса, поверх видео. Координаты пересчитываются на каждом проходе
     `ensureEmbedded()` из прямоугольников контейнера и `.player-controls-bottom-right`
     (`right = container.right − fullscreen.left + 8`, `bottom = container.bottom − fullscreen.bottom + (h_fullscreen − h_button)/2`,
     высота кнопки 38px / 44px на широких экранах): при полноэкранном режиме `#player-container-id` растягивается на весь
     экран (и сам становится `document.fullscreenElement`), кнопка автоматически переезжает в правый нижний угол
     (`right:80px; bottom:97px` при 412×915). Если контролы ещё не отрисованы (нулевые прямоугольники) — дефолт 80/33px;
     для мини-плеера (<220×120) — 8/8px. **Кнопка видна всегда**, в том числе когда контролы YouTube автоскрыты
     (`ytp-hide-controls`/`ytp-autohide` и `visibility:hidden` у `.player-controls-content` её не скрывают) — именно этого
     не хватало на реальном телефоне: раньше fallback выбирал `.html5-video-container` (высота 0) и кнопка уезжала за экран.
  3. **`fallback`** — родные контролы не найдены и `#player-container-id` нет: кнопка **не** становится плавающей капсулой,
     а вставляется внутрь контейнера плеера (`PLAYER_ROOT_SELECTOR`: `ytm-player, ytd-player, .html5-video-player,
     #movie_player, #player, .player-container, #player-container-id, ytm-watch-player`; `.html5-video-container`
     намеренно исключён; нулевые по высоте контейнеры пропускаются подъёмом к родителю), которому при необходимости
     ставится `position:relative` (прежнее inline-значение запоминается и восстанавливается). Позиция:
     `position:absolute; right:8px; bottom:46px; z-index:20; background:rgba(0,0,0,0.55);
     border:1px solid rgba(255,255,255,0.2); border-radius:18px`. Видимость: скрывается (`display:none`), если у корня есть
     класс `ytp-autohide` / `ytp-hide-controls` / `ytp-autohide-active` или вычисленная `opacity` у
     `.ytp-chrome-bottom`/`.ytp-chrome-controls`/`.ytm-player-controls` равна 0; иначе показывается. Если родные
     контролы/overlay-контейнер появились позже — кнопка переезжает туда, `position` корня восстанавливается.
     Если не найден ни контрол-container, ни контейнер плеера (нет `<video>`/плеера) — кнопка отсоединяется.
- В fullscreen кнопка остаётся внутри контролов/плеера/`#player-container-id` (шторка закрывается, тост скрывается).
- Стиль (native-режим): `inline-flex; align-items:center; justify-content:center; gap:4px; height:38px; min-height:38px;
  min-width:44px; padding:0 10px; margin:0 2px; background:transparent; color:#fff; border:0; border-radius:8px;
  font: 600 12px/1 Roboto...`. В overlay- и fallback-режимах — тёмная полупрозрачная пилюля: `background:rgba(0,0,0,0.62)`
  (overlay) / `rgba(0,0,0,0.55)` (fallback), `border:1px solid rgba(255,255,255,0.22)`, `border-radius:18px`,
  `padding:0 12px 0 9px`, `gap:4px`, лёгкая тень. На ширине ≥600px высота 44px, `font-size:14px`, иконка 20px, padding
  `0 14px 0 11px`. Содержимое: SVG-наушники 18px + подпись «Фон» (подпись видна всегда, в т.ч. на телефоне).
- Состояния: обычное — прозрачный фон в native / тёмная пилюля в overlay/fallback, `title`/`aria-label` «Играть в фоне»;
  ожидание (`bgPending` для текущего видео) — фон `rgba(62,166,255,0.34)` в native и `rgba(62,166,255,0.88)` в пилюле,
  подпись `…` (15px), иконка скрыта, `aria-busy="true"`, `title` «Готовим поток…»; играет в фоне — фон
  `rgba(255,0,0,0.30)` в native и `rgba(220,0,0,0.82)` в пилюле, `title` «Играет в фоне». Цвет текста/иконки всегда
  `#ffffff`. Клик вызывает `requestBackground()` (payload `{videoId,title,channel}` без `auto`/`positionMs`).

#### Кнопки на превью видео (`[data-ytu-thumb-actions="1"]`)

- На каждой карточке-видео в лентах (главная, поиск, подписки, канал, рекомендации под видео, полка Shorts) поверх
  миниатюры — контейнер `div[data-ytu-thumb-actions="1"][data-ytu-ui="1"][data-video-id][data-placement="tr|tl"]
  [data-size="normal|compact"]` с двумя настоящими `<button type="button">`: `.ytu-thumb-defer` (иконка bookmark-plus,
  `data-a="defer"`, `title`/`aria-label` «Отложить в Отложенные») и `.ytu-thumb-download` (иконка download,
  `data-a="download"`, «Скачать видео»). У контейнера нет `data-ytu-embed`, чтобы не смешивать его с 4 встроенными узлами
  (`#ytu-gear`, `#ytu-nav-deferred`, `#ytu-nav-downloads`, `#ytu-bg`).
- Расположение: `position:absolute; top:8px; right:8px; display:flex; align-items:center; gap:6px; z-index:4;
  pointer-events:auto` (обычные карточки: `YTM-RICH-ITEM-RENDERER > YT-LOCKUP-VIEW-MODEL > .ytLockupViewModelHost`,
  `YTM-VIDEO-WITH-CONTEXT-RENDERER > YTM-MEDIA-ITEM > ytm-thumbnail-cover.video-thumbnail-container-large`).
  Для `ytm-compact-thumbnail` (компактные карточки канала, 160×90) — `top:5px; right:5px; gap:4px`, кнопки 32×32
  (`data-size="compact"`, иконка 18px). Для Shorts (`ytm-shorts-lockup-view-model > a.shortsLockupViewModelHostEndpoint >
  … > yt-thumbnail-view-model`, `placement="tl"`): `left:8px; right:auto; top:32px` (compact: `left:5px; top:28px`) —
  ниже бейджа «New»/«Прямой эфир» и левее кнопки меню 40×40, над заголовком. Хост получает `position:relative`, если был
  `static` (прежнее значение восстанавливается при очистке).
- Размеры кнопок: 36×36, иконка 20px (обычные), 32×32/18px (compact), 44×44/24px на ширине ≥600px (`applyWideControls`
  обновляет все существующие контейнеры). Стиль: `display:inline-flex; align-items:center; justify-content:center;
  padding:0; margin:0; flex:0 0 auto; border-radius:50%; background:rgba(0,0,0,0.62); color:#fff;
  border:1px solid rgba(255,255,255,0.22); cursor:pointer; touch-action:manipulation`; focus-ring — общее правило
  `[data-ytu-ui] button:focus` (`2px solid #ff3d3d`), `:active` — `transform:scale(0.9)`; для активного скачивания класс
  `.is-dl-active` — пульсация `@keyframes ytu-thumb-pulse` (opacity 1↔0.55, 1s).
- Клик: `bindTap` делает `preventDefault()` + `stopPropagation()` (+ `stopImmediatePropagation`), гасит
  `pointerdown`/`mousedown`/`touchstart` — видео не открывается, ссылка-миниатюра не срабатывает. Обработчики:
  - «Отложить»: если `isDeferred` уже `true` — тост «Уже в отложенных», без вызова моста; иначе
    `YtuNative.pageAction('defer', {videoId,title,channel,url})`; успех — `flags.deferred=true`, тост «Добавлено в
    отложенные», кнопка: залитая закладка (`BOOKMARK_PATH`), фон `rgba(31,122,74,0.94)`, рамка `rgba(126,226,168,0.9)`,
    `aria-label`/`title` «Уже в отложенных», `aria-pressed="true"`. При ошибке моста — повторная проверка `isDeferred`;
    если и она `false` — тост «Не удалось: …».
  - «Скачать»: если `isDownloaded` уже `true` — «Уже скачано»; если локально идёт скачивание (`dlActive`) —
    «Скачивание уже идёт» (повторный `download` не шлётся); иначе `pageAction('download', …)`; успех — тост
    «Скачивание начато», кнопка синяя `rgba(24,98,170,0.94)` с пульсацией `.is-dl-active`, `aria-label`
    «Скачивается…» / «Скачивается NN%». Первый `isDownloaded`-опрос — не раньше чем через 1.5 с после старта
    (`pollCardDownloads`, backoff 1.5→15 с, до 5 минут на видео; при отсутствии активных загрузок не опрашивает);
    `isDownloaded === true` → `downloaded=true`, галочка (`CHECK_PATH`), зелёный фон `rgba(31,122,74,0.94)`, «Скачано»;
    `isDownloaded === false` при возврате на страницу сбрасывает устаревшую подсветку «Скачано». События `type:"download"` (если нативный слой
    начнёт их слать) обновляют состояние карточки для любого `videoId` мгновенно (`running`/`done`/`error`), ошибка —
    фон `rgba(120,30,30,0.92)`, «Ошибка загрузки». Общее состояние хранится в `state.cardFlags[videoId]`
    (`deferred`, `downloaded`, `dlActive`, `dlProgress`, `dlError`, `dlStartedAt`), синхронизируется с флагами
    watch-страницы (`refreshCurrentFlags`, шторка, `applyDownloadEvent`, `pollDownloadState`) в обе стороны.
- Данные карточки: `videoId` — из ссылки миниатюры (`a.ytLockupViewModelContentImage`, `a.media-item-thumbnail-container`,
  `a.shortsLockupViewModelHostEndpoint`, `a.YtmCompactMediaItemImage`, запасные `a[href*="/watch?v="]`,
  `a[href*="/shorts/"]`, `a[href*="/live/"]`, `a[href*="youtu.be/"]`; regex по `v=`, `/shorts/`, `/live/`, `/embed/`,
  `youtu.be/`; ID проверяется как `[A-Za-z0-9_-]{11}`). `title`: `h3[title]`/`h4[title]`, иначе
  `a.ytLockupMetadataViewModelTitle`, `h3.media-item-headline`, `h4.YtmCompactMediaItemHeadline`,
  `h3.shortsLockupViewModelHostMetadataTitle`, `h3`/`h4`, `span[aria-label]`, `aria-label`/`title` ссылки или `img[alt]`
  (у Shorts срезается суффикс ` - play Short`). `channel`: первый сегмент до `•`/`·` из `yt-content-metadata-view-model`,
  иначе первый осмысленный `.ytmBadgeAndBylineRendererItemByline` (не «views»/«ago»/число), иначе `aria-label`
  аватара «Go to channel …»/«Перейти на канал …»; для компактных карточек канала канал пустой. `url` —
  `https://www.youtube.com/watch?v=<id>`.
- Что не получает кнопок: карточки-плейлисты/подборки (`yt-collection-thumbnail-view-model` внутри карточки), ссылки без
  валидного `videoId`, всё внутри `#ytu-root`, `#player-container-id`, `#movie_player`, `#player`, `ytm-player`,
  `ytm-watch-player`, `.html5-video-player`, `#player-control-overlay` (сам плеер и мини-плеер), вложенные карточки
  (например `ytm-media-item` внутри `ytm-video-with-context-renderer` — кнопки получает только внешняя).
- Обновление: `scanThumbCards()` вызывается из `ensureEmbedded()`, когда `state.cardsDirty` (выставляется в `render()`,
  при смене URL, по debounce `scheduleScan()` после мутаций DOM, а также страховочно в `tick()` раз в ~3 с). Контейнер
  кэшируется на хосте (`host.__ytuThumbActions`) и переиспользуется при перерисовках: при смене `videoId`/заголовка
  данные обновляются, при исчезновении карточки/превращении в плейлист контейнер удаляется (проход по `state.thumbList`
  с токеном `__ytuSeen`). Дубликатов нет: один контейнер на хост.
- Флаги для карточек: `isDeferred`/`isDownloaded` запрашиваются лениво, когда контейнер попадает в зону видимости
  (`IntersectionObserver`, `rootMargin:120px`) — по одному разу на `videoId` (`state.cardQueried`); без
  `IntersectionObserver` (старый WebView/fake DOM) — сразу, но не более 8 карточек за проход (`thumbQueryBudget`).
  При переиспользовании хоста под другой `videoId` наблюдение перезапускается, флаги нового id запрашиваются заново.

### Шторка (`#ytu-panel`)

Оверлей: `position:fixed; inset:0; z-index:2147483003; display:none→flex; align-items:flex-end; justify-content:center;
background:rgba(0,0,0,0.62); pointer-events:auto; touch-action:none`. Клик по оверлею вне листа закрывает шторку.
Лист `#ytu-sheet`: `width:100%; max-width:520px; max-height:min(88vh,760px); overflow-y:auto; overscroll-behavior:contain;
padding:9px 16px 18px; background:#1F1F1F; color:#f1f1f1; border-radius:22px 22px 0 0;
box-shadow:0 -16px 40px rgba(0,0,0,0.5)`. Стиль повторяет утверждённый мокап `android/design/mockup/02-youtube-sheet.html`.

Сверху вниз:

1. **Handle**: полоска 38×4, `border-radius:2px`, `#5A5A5A`, по центру, `margin:0 auto 12px`.
2. **Шапка**: бренд-плашка 28×28 (`border-radius:9px`, `#FF0033`, белый play-треугольник 14px) → заголовок
   «YtUnblock» (16px/700) → пилюля `#ytu-status-pill` (высота 24, radius 12, 10.5px/600, точка 6px + текст):
   - обход включён: «Обход активен», фон `rgba(76,201,125,0.14)`, текст `#7EE2A8`, точка `#4CC97D`;
   - выключен: «Обход выключен», фон `rgba(255,255,255,0.08)`, текст `#C9C9C9`, точка `#8A8A8A`;
   - неизвестно/нет данных: «Обход: неизвестно» / «Обход: нет данных», точка `#C9A227`.
   Справа `×` (`#ytu-panel-x`, `aria-label="Закрыть"`, 36×36 narrow / 44×44 wide, `margin-left:auto`).
3. **Сетка статуса 2×2** (`display:grid; grid-template-columns:1fr 1fr; gap:8px`): плитки `#272727`, radius 12,
   `padding:10px 12px; min-height:58px`; подпись 10.5px `#AAAAAA`, значение 13px/600. Плитки:
   - `Обход` — точка (зелёная/серая/жёлтая) + `включён` / `выключен` / `неизвестно` / `нет данных`;
   - `Порт` — порт или `-` (без точки);
   - `Аккаунт` — `data.account` или «вход выполнен» (белым), «Гость» при `logged === false` (тусклый `#C9C9C9`, 500),
     «неизвестно»/«нет данных»;
   - `Фон` — точка + значение по `state.player`: `Играет` (зелёная точка), `Готовим…` (жёлтая), `Ошибка` (красная),
     `Пауза` (серая точка), `Выключен` (прозрачная точка, тусклый текст). Плитка видна всегда.
4. **Контекстный блок текущего видео** `#ytu-ctx` (`display:flex` только когда `state.ctx.videoId` не пуст; на ленте/поиске
   `display:none`): две компактные кнопки `#ytu-ctx-defer` (`data-a="defer"`, иконка bookmark-plus → bookmark, 18px,
   подпись «Отложить» → «В отложенных» зелёным `#7EE2A8` на `rgba(76,201,125,0.14)`) и `#ytu-ctx-download`
   (`data-a="download"`, иконка download 18px). Стиль кнопок: `flex:1 1 0; height:40px` (44px на ≥600px), radius 11,
   `#272727`, border `1px solid rgba(255,255,255,0.06)`, 12px/600 (13px на ≥600px).
   Состояние «Скачать»: обычное — «Скачать»; идёт скачивание — «Скачивается…» или «Скачивается NN%» (`#3ea6ff` на
   `rgba(62,166,255,0.16)`); готово (`isDownloaded === true`) — «Скачано» (`#7EE2A8`); ошибка события — «Ошибка загрузки»
   (`#FF7A8E`). Флаги обновляются при входе на видео, открытии шторки, возврате в приложение и по событиям.
   Клик «Отложить» шлёт `defer` один раз (повторный — тост «Уже в отложенных», без вызова моста), «Скачать» шлёт
   `download`; шторка при этом остаётся открытой. Логика `isDeferred`/`isDownloaded`/события описана в разделах 2.
5. **Две большие кнопки-раздела** (`display:flex; gap:10px; margin-top:12px`): `#ytu-open-deferred`
   (`data-a="openDeferred"`, иконка bookmark 19px, текст «Отложенные») и `#ytu-open-downloads`
   (`data-a="openDownloads"`, иконка download 19px, текст «Загрузки»). Стиль: `flex:1 1 0; height:52px` (56px на ≥600px),
   radius 14, `#272727`, border `1px solid rgba(255,255,255,0.06)`, gap 9, padding `0 12px`, 13px/600 (14px на ≥600px).
   Бейджи `#ytu-badge-deferred` / `#ytu-badge-downloads` (22px, radius 11, 11px/700, `margin-left:auto`): показываются
   только если `hello()`/`status` вернул необязательные счётчики (см. раздел 2); иначе `display:none`. «Отложенные» —
   нейтральный бейдж `#3A3A3A`; «Загрузки» — `active/total` (или `total` / `active`) красным `rgba(255,0,51,0.18)`/`#FF6B84`,
   когда есть активные (`active > 0`), иначе нейтральный.
6. **«Проверить обновления»** `#ytu-check-update` (`data-a="checkUpdate"`): текстовая кнопка по центру, 100% ширины,
   высота 36px (44px на ≥600px), прозрачный фон, 12px/500, `#AAAAAA`, `margin-top:6px`. Клик: `pageAction('checkUpdate','{}')`
   и закрытие шторки (всегда, см. раздел 2).
7. **«Закрыть»** `#ytu-panel-close`: 100% ширины, высота 44px, radius 12, прозрачный фон, 13.5px/600 (14px на ≥600px),
   `#AAAAAA`, `margin-top:2px`.

Кнопки шторки (кроме `×`) не имеют `disabled`; состояние передаётся текстом/цветом/иконкой. Все кнопки — `<button type="button">`.

**Фокус и клавиатура.** При открытии шторки фокус ставится на `×` (`state.ui.closeBtn`); при закрытии возвращается на элемент,
с которого шторка открывалась (`state.lastFocus`, обычно `#ytu-gear`). `panelButtons()` собирает кнопки шторки в порядке DOM
и пропускает невидимые (включая кнопки внутри скрытого `#ytu-ctx`). Порядок обхода:
- на странице видео: `×` → «Отложить» → «Скачать» → «Отложенные» → «Загрузки» → «Проверить обновления» → «Закрыть»;
- вне видео: `×` → «Отложенные» → «Загрузки» → «Проверить обновления» → «Закрыть».

`keydown` на `document` в capture-фазе работает только при `state.panelOpen` (вне шторки глобальные стрелки/Enter не перехватываются):
`Escape` закрывает шторку; `ArrowUp`/`ArrowDown`/`ArrowLeft`/`ArrowRight` переводят фокус по кругу с `preventDefault`;
`Home`/`End` — первая/последняя кнопка; `Enter`/`Space` не перехватываются — срабатывает штатный клик браузера по `<button>`.

**Широкие экраны (≥600px).** `applyWideControls()` в `applyLayout()` (пересчёт в `tick()` при смене `isWide()`) выставляет inline
размеры: `#ytu-gear` 44×44 (иконка 24), `#ytu-bg` высота 44 / 14px (иконка 20, в overlay-режиме padding `0 14px 0 11px` и
пересчёт координат), `×` 44×44, `#ytu-check-update` 44px, контекстные кнопки 44px/13px, кнопки разделов 56px/14px,
«Закрыть» 44px/14px, кнопки на превью карточек 44×44 (иконка 24). Пункты нижней навигации остаются 56px высотой,
`min-width:44px`, подпись 10px. В `#ytu-focus-style` есть дублирующее `@media (min-width:600px){min-width:44px;min-height:44px}`
для `#ytu-root button, #ytu-bg, #ytu-gear, #ytu-nav-deferred, #ytu-nav-downloads`.

**`#ytu-focus-style`** — один `<style>` в `document.head` (`textContent`, без `innerHTML`, повторно не вставляется):
- `#ytu-root button:focus,[data-ytu-ui] button:focus,button[data-ytu-ui]:focus { outline:2px solid #ff3d3d !important; outline-offset:2px !important; }`
  (покрывает кнопки в шторке, встроенные `#ytu-gear`, `#ytu-bg`, `#ytu-nav-*` и кнопки на превью `.ytu-thumb-btn`);
- `#ytu-nav-deferred:active,#ytu-nav-downloads:active,#ytu-nav-deferred:focus,#ytu-nav-downloads:focus { color:#F1F1F1 !important; }`
  плюс `:hover` и `#ytu-gear:active,#ytu-bg:active { opacity:0.82 !important; }`;
- `.ytu-thumb-btn { transition: background .15s ease, border-color .15s ease, transform .1s ease; }`,
  `.ytu-thumb-btn:active { transform: scale(0.9) !important; }`,
  `@keyframes ytu-thumb-pulse { 0%,100%{opacity:1} 50%{opacity:0.55} }`,
  `.ytu-thumb-btn.is-dl-active { animation: ytu-thumb-pulse 1s ease-in-out infinite !important; }`;
- `@media (min-width:600px)` — `min-width:44px !important; min-height:44px !important` для наших кнопок.

**`#ytu-toast`** — снизу по центру, `max-width:calc(100vw - 24px)`, 12px, radius 10px, не больше двух строк
(`-webkit-line-clamp:2`), `z-index` выше шторки. 2.2 с по умолчанию, 3 с для «Готовим поток…», 5 с для ошибок,
`aria-live=polite`; на странице видео `bottom:124px`, иначе `118px`; в fullscreen скрывается.

## 5. Селекторы и fallback

Селекторы встраивания — вспомогательные; при их отсутствии скрипт не падает и не создаёт плавающих элементов:
- нет шапки/логотипа → `#ytu-gear` не вставлена (шторка недоступна, пока YouTube не отрисует шапку);
- нет нижней панели → пункты «Отложенные»/«Загрузки» не вставлены;
- нет родных `.ytp-*` контролов и нет `#player-container-id` → компактная кнопка «Фон» внутри контейнера плеера
  (`fallback`, см. раздел 4);
- нет ни контролов, ни контейнера плеера → «Фон» не показывается;
- карточка без ссылки на видео/миниатюры или плейлист-подборка → кнопок на превью нет; если разметка карточек YouTube
  изменится и селекторы карточек перестанут находить элементы, кнопки на превью просто не появятся (остальные функции
  работают как раньше).

### Реальный DOM m.youtube.com (снято через CDP на эмуляторе, Android 15, WebView 124, 412×842 CSS px)

Плеер (watch-страница, мобильный UA):
```
#player-container-id.player-container.sticky-player   position:fixed, rect [0,48 412×232], z-index:2
  #player.player-api.player-size
    #movie_player.html5-video-player.ytp-hide-controls.ytp-autohide...
      .html5-video-container            position:relative, ВЫСОТА 0 (ловушка для absolute-якорей!)
        video.video-stream.html5-main-video
  #player-control-container
    YTM-CUSTOM-CONTROL > YTM-WATCH-PLAYER-CONTROLS
      #player-control-overlay.new-controls   position:absolute, inset:0 (весь прямоугольник плеера)
        .player-controls-content              visibility:hidden, пока контролы скрыты (тап по видео → видимы ~2 с)
          .player-controls-bottom-left        [12,206 322×44] таймер «1:59 / 10:34»
          .player-controls-bottom-right       [340,206 48×44] кнопка fullscreen (button.fullscreen-icon)
          YT-PROGRESS-BAR                     [30,236 352×44]
        .player-controls-top                  [244,48 144×48] автовоспроизведение / CC / настройки
        .player-controls-middle               кнопки prev / pause / next
```
Классы `ytp-chrome-bottom` / `ytp-right-controls` в мобильном DOM отсутствуют (скрытая десктопная хромка удаляется из DOM
вместе с `ytp-hide-controls`). В fullscreen (`document.fullscreenElement`) YouTube делает `#player-container-id`
`position:fixed; inset:0` (412×915), контролы уезжают вниз (`bottom:94px`), кнопка «Фон» пересчитывает координаты.

Карточки:
- **Главная / подписки / rich-grid** (`YTM-RICH-ITEM-RENDERER`): `YT-LOCKUP-VIEW-MODEL > .ytLockupViewModelHost
  (position:relative, content-id-<ID>)` → `A.ytLockupViewModelContentImage[href="/watch?v=…"]` → `YT-THUMBNAIL-VIEW-MODEL`
  (relative) → `.ytThumbnailViewModelImage > IMG.ytCoreImageHost`; бейдж длительности снизу справа
  (`YT-THUMBNAIL-BOTTOM-OVERLAY-VIEW-MODEL`), заголовок `H3.ytLockupMetadataViewModelHeadingReset[title]` /
  `A.ytLockupMetadataViewModelTitle`, канал — `YT-CONTENT-METADATA-VIEW-MODEL` («Blender Studio • 172K views • 13 years ago»).
  Плейлист-подборка: `YT-COLLECTION-THUMBNAIL-VIEW-MODEL` внутри `A.ytLockupViewModelContentImage` (href с `list=`) — пропускается.
- **Поиск и рекомендации под видео** (`YTM-VIDEO-WITH-CONTEXT-RENDERER > YTM-MEDIA-ITEM`):
  `A.media-item-thumbnail-container[href="/watch?v=…&list=…"]` → `YTM-THUMBNAIL-COVER.video-thumbnail-container-large`
  (relative, overflow:hidden) → `IMG.ytCoreImageHost.video-thumbnail-img` + `YTM-THUMBNAIL-OVERLAY-TIME-STATUS-RENDERER`
  (снизу справа); заголовок `H3.media-item-headline`, канал — первый `SPAN.ytmBadgeAndBylineRendererItemByline`
  («Helios Deep»); меню `YTM-BOTTOM-SHEET-RENDERER.media-item-menu`.
- **Канал, вкладка «Видео»** (`YTM-COMPACT-VIDEO-RENDERER`): `A.YtmCompactMediaItemImage[href="/watch?v=…"]` →
  `YTM-COMPACT-THUMBNAIL.video-thumbnail-container-compact` (relative, 160×90) → `IMG` + time-status-renderer; заголовок
  `H4.YtmCompactMediaItemHeadline`; канал в DOM не показан.
- **Полка Shorts** (`YTM-SHORTS-LOCKUP-VIEW-MODEL`): `A.shortsLockupViewModelHostEndpoint[href="/shorts/<id>"]` →
  `DIV.shortsLockupViewModelHostThumbnailParentContainer > YT-THUMBNAIL-VIEW-MODEL` (relative, 186×279) → `IMG`; бейдж
  «New» слева сверху (32×20), кнопка меню 40×40 справа сверху (`DIV.shortsLockupViewModelHostInlineMetadataMenu`),
  заголовок `H3.shortsLockupViewModelHostMetadataTitle` (aria-label «… - play Short»).
- **Нижняя навигация**: `YTM-PIVOT-BAR-RENDERER.frosted-glass` с тремя `YTM-PIVOT-BAR-ITEM-RENDERER` (Home, Shorts, You);
  на watch-странице нижней панели нет (кнопки `#ytu-nav-*` не вставляются — штатно). Шапка:
  `YTM-MOBILE-TOPBAR-RENDERER#header-bar` → `YTM-HOME-LOGO` (`.mobile-topbar-logo` + `.mobile-topbar-title`), затем наши
  `#ytu-gear`.

### Заголовок видео

1. `ytd-watch-metadata h1 yt-formatted-string`
2. `ytd-watch-metadata h1`, `ytd-watch-metadata #title h1`, `h1.ytd-watch-metadata`
3. `ytm-slim-video-metadata-section-renderer h1`, `ytm-slim-video-information-renderer h1`
4. первый `h1`
5. `document.title` с очисткой

### Канал

1. `ytd-watch-metadata #owner #channel-name a`
2. `#owner #channel-name a`, `ytd-video-owner-renderer #channel-name a`, `#channel-name a`
3. `ytm-slim-owner-renderer a[href^="/@"]`, `... a[href*="/channel/"]`, `ytm-video-owner-renderer ...`
4. подъём от `h1` на 4 уровня с поиском `a[href^="/@"]`, `a[href*="/channel/"]`
5. пусто

### Карточки и кнопки на превью

Старые `scanCards`/`.ytu-card-actions`/`.ytu-card-btn` (плавающие кнопки прежней версии) удалены; их место заняли
`scanThumbCards()` и контейнеры `[data-ytu-thumb-actions="1"]` (см. раздел 4, «Кнопки на превью видео»):
- список карточек — `CARD_SELECTOR`: `yt-lockup-view-model`, `ytm-video-with-context-renderer`, `ytm-media-item`,
  `ytm-compact-video-renderer`, `ytm-shorts-lockup-view-model`, `ytm-video-renderer`, `ytm-grid-video-renderer`,
  `ytm-playlist-video-renderer`, `ytm-playlist-panel-video-renderer`, `ytm-channel-video-renderer`, `ytd-rich-item-renderer`,
  `ytd-video-renderer`, `ytd-compact-video-renderer`, `ytd-grid-video-renderer`, `ytd-playlist-video-renderer`;
- вложенные карточки (внешняя + внутренняя) дают один контейнер; карточки внутри `PLAYER_REGION_SELECTOR` и `#ytu-root`
  пропускаются;
- хост контейнера — `.ytLockupViewModelHost`, `ytm-thumbnail-cover`, `ytm-compact-thumbnail`, `yt-thumbnail-view-model`,
  `.video-thumbnail-container-large`, `.video-thumbnail-container-compact` (первый найденный);
- селекторы заголовка/канала/ссылки перечислены в разделе 4.

## 6. SPA и устойчивость

- `MutationObserver(document.body)`: `childList`, `subtree`, `attributes` с фильтром `href`.
  Debounce-окно 800 мс (первое изменение запускает таймер, следующие не сбрасывают его).
  Мутации внутри `#ytu-root` и наших встроенных кнопок игнорируются (`isOursNode` поднимается по родителям;
  у встроенных кнопок и контейнеров на превью `data-ytu-ui="1"`, поэтому вставка/перемещение/удаление наших узлов не
  запускает цикл сканирования). По таймеру выполняется `render()` → `state.cardsDirty = true` → `ensureEmbedded()` →
  `scanThumbCards()`. Дополнительно `tick()` раз в ~3 с сам выставляет `cardsDirty`, если с последнего сканирования
  прошло больше 3 с (страховка от SPA-перерисовок без наблюдаемых мутаций).
- Перехват `history.pushState` / `replaceState` (однократно, guard), плюс `popstate`, `hashchange`,
  `yt-navigate-start` (закрывает шторку), `yt-navigate-finish` (`onUrlChanged` + `ensureEmbedded`).
- Интервал 700 мс (`tick`): останавливается при `document.hidden`/`pagehide` и возобновляется при `visibilitychange`
  (visible)/`pageshow`. `onUrlChanged(false)`; при смене `isCompact()`/`isWide()` — `applyLayout()`;
  при смене fullscreen — `render()`; если `#ytu-root` отсоединён — `cleanupEmbedded()` + пересборка UI;
  `pollDownloadState()`; `pollCardDownloads()` (троттлинг-опрос `isDownloaded` для активных скачиваний с карточек);
  проверка устаревания `lastCardScan` (>3 с → `cardsDirty`); `ensureEmbedded()` (каждые 700 мс — троттлинг повторных
  попыток встраивания; сканирование карточек только при `cardsDirty`, при неизменном DOM операции идемпотентны и не
  пересоздают узлы: вложенность карточек проверяется обходом предков O(n), визуал кнопок не переписывается без смены
  флагов, `getBoundingClientRect` для compact-размера кэшируется до смены раскладки).
- `onUrlChanged`: `YtuNative.onUrlChanged(url)`, закрытие шторки и тоста, сброс флагов/состояния скачивания при смене
  видео/уходе с видео, `render()`, `refreshCurrentFlags(newVideoId)`, `maybeWarm(ctx)`.
- При смене videoId флаги сбрасываются, затем `isDeferred` / `isDownloaded` запрашиваются заново. При возврате из нативного
  экрана (`visibilitychange` foreground) сбрасывается латч авто-фона `hiddenBgSent`, флаги и состояние плеера обновляются
  повторно, кэш флагов карточек сбрасывается и перепроверяются только видимые карточки (`revalidateCardFlags`), а таймаут
  «Фон» продлевается; если шторка открыта — обновляется статус (`hello()`).
- При скрытии страницы (`visibilitychange` hidden, `pagehide`, `window.__ytuOnHidden()`) работает авто-фон (раздел «Авто-фон при скрытии страницы»).
- Прогрев: при входе на `/watch`, `/shorts/`, `/live/` один раз на `videoId` уходит `warm`.
- Fullscreen: `fullscreenchange` / `webkitfullscreenchange`, а также классы `ytp-fullscreen` / `ytm-fullscreen`.
  В fullscreen шторка закрывается, тост скрывается; встроенные кнопки остаются в шапке/плеере (кнопка «Фон» внутри контролов
  или в `#player-container-id`, который сам становится fullscreen-элементом, доступна и в полноэкранном режиме;
  `positionOverlayButton` пересчитывает координаты от нового прямоугольника контейнера). После выхода из fullscreen
  видимость тоста возвращается.
- Перерисовка YouTube: если заменена шапка/нижняя панель/контролы плеера, `ensureEmbedded()` (тик/`yt-navigate-finish`/
  debounce после мутаций) переставляет те же узлы в новые контейнеры. Встроенные кнопки создаются один раз при сборке UI,
  поэтому если YouTube удалил их из DOM вместе с контейнером, узлы остаются в памяти отсоединёнными и вставляются обратно
  при появлении подходящего контейнера; дубликаты не создаются. `#ytu-root` при этом не затрагивается.
- Карточки: при перерисовке ленты `scanThumbCards()` переиспользует контейнер на хосте (`host.__ytuThumbActions`), при
  подмене `videoId`/заголовка/канала обновляет `__ytuData`, `data-video-id` и перезапускает наблюдение флагов; контейнеры
  исчезнувших карточек (или ставших плейлистом) удаляются, `IntersectionObserver` снимает наблюдение, `position:relative`
  на хосте восстанавливается. `cleanupThumbCards()` вызывается из `cleanupEmbedded()` при пересборке UI и снимает все
  контейнеры (`[data-ytu-thumb-actions="1"]`) и наблюдатель.
- Нативная кнопка back: перед `webView.goBack()` можно вызвать `window.YtuClosePanel()`.
  Вернёт `true`, если шторка была открыта и закрыта; тогда назад по истории идти не нужно.

## 7. Проверка

```powershell
node --check android\YtUnblock\app\src\main\assets\web\inject.js
```

### Fake-DOM smoke (`%TEMP%\opencode\ytu-smoke-embed.js`)

Для новой встроенной версии сделан отдельный smoke на расширенном fake DOM (мини-движок селекторов: теги, `#id`, `.class`,
атрибуты, потомки, `>`; `insertBefore`/`closest`/`textContent`/`getComputedStyle`; управляемые часы). Старый
`ytu-smoke-panel.js` относится к прежней капсуле и этой версией не используется. Команда:

```powershell
node "$env:TEMP\opencode\ytu-smoke-embed.js" android\YtUnblock\app\src\main\assets\web\inject.js
```

Результат текущего прогона: **`passed: 37, failed: 0`** (`node --check` — OK). Проверяется:

- guard без моста и на чужом хосте: нет `__ytuInjected`, `__ytuOnHidden`, `__ytuResumeFromBackground`, `#ytu-root`,
  `#ytu-focus-style`, `#ytu-gear` и вообще `[data-ytu-embed="1"]`; родные пункты Shorts/«+» не скрыты;
- watch-страница с моками шапки (`ytm-mobile-topbar-renderer` + `.mobile-topbar-logo` + `.mobile-topbar-title`),
  `ytm-pivot-bar-renderer` (Главная, Shorts, Создать, Подписки, Вы) и `ytm-player > .html5-video-player > .ytp-right-controls`:
  `#ytu-root` содержит только `#ytu-toast` и `#ytu-panel`, `#ytu-capsule`/`.capsule` отсутствуют, подложенные
  `.ytu-card-actions`/`.ytu-card-btn` удалены и новые не появляются;
  `#ytu-gear` — `<button type="button">` сразу после названия YouTube в шапке;
  Shorts и «+» скрыты (`display:none`, `data-ytu-hidden="1"`), «Главная»/«Подписки»/«Вы» не тронуты, видимый порядок в `.pivot-bar`:
  Главная → `#ytu-nav-deferred` → `#ytu-nav-downloads` → Подписки → Вы; у пунктов 56px, 10px, `#AAAAAA`, SVG 22px, `type="button"`,
  `data-ytu-ui="1"`;
  `#ytu-bg` — `<button type="button">` внутри `.ytp-right-controls`, иконка + текст «Фон»; всего ровно 4 встроенных узла;
- идемпотентность: 5 тиков по 700 мс — те же узлы, по одному id, 4 встроенных узла, Shorts/«+» по-прежнему скрыты, порядок в панели прежний;
- `#ytu-focus-style` один: focus-ring `2px solid #ff3d3d`, `offset 2px`, `:active/:focus` для пунктов навигации `#F1F1F1`,
  `@media (min-width:600px)` с `min-width/min-height:44px`, без упоминаний `#ytu-capsule`;
- ручная кнопка «Фон» (`#ytu-bg.click()`): `background` с `{videoId,title,channel}` без `auto`/`positionMs`, `aria-busy="true"` до `ready`,
  после `ready` ожидание снимается; повторный вызов не шлёт второй `background`;
- авто-фон: `visibilitychange hidden` шлёт `background` с `auto:true` и `positionMs`; повторные `__ytuOnHidden()` и `pagehide`
  в том же скрытии — no-op; `ready` завершает ожидание; возврат в foreground сбрасывает латч; `player.playing`/`resolving`
  с тем же `videoId` блокирует повтор; пауза, `currentTime === 0` и лента авто-фон не запускают;
- `__ytuOnHidden()` шлёт `auto:true` один раз, второй вызов `false`; `__ytuResumeFromBackground(3456, true)` возвращает `true`,
  снимает mute, ставит `currentTime`, вызывает `play()`; `play=false` не вызывает `play`, отрицательная/NaN позиция игнорируется,
  без `<video>` — `false`; `stop` из JS не вызывается;
- шторка по клику `#ytu-gear`: `display:flex`, фон листа `#1F1F1F`, радиус `22px 22px 0 0`, padding `9px 16px 18px`, max-width 520px,
  скрим `rgba(0,0,0,0.62)`, handle 38×4, заголовок «YtUnblock», пилюля «Обход активен» (`#7EE2A8`), сетка 2×2 `display:grid` из 4 плиток
  `#272727` min-height 58px, порт `1080`, бейджи `3` и `1/2` (при счётчиках в `hello()`), тексты «Отложенные», «Загрузки»,
  «Проверить обновления», «Закрыть»; фокус после открытия — на `#ytu-panel-x`;
- контекстный блок: `#ytu-ctx` `display:flex` на watch, тексты «Отложить»/«Скачать», при открытии вызываются `isDeferred` и `isDownloaded`;
- все кнопки шторки — `<button type="button">`, фокусируемы; D-pad-порядок на видео:
  `ytu-panel-x → ytu-ctx-defer → ytu-ctx-download → ytu-open-deferred → ytu-open-downloads → ytu-check-update → ytu-panel-close`;
  стрелки по кругу, `Home`/`End`, `Enter`/`Space` не перехватываются; `Escape` закрывает и возвращает фокус на `#ytu-gear`;
  вне шторки `ArrowDown`/`Enter` не перехватываются;
- контекстные действия: «Отложить» шлёт `defer` один раз с `{videoId,title,channel}`, текст становится «В отложенных» (`#7EE2A8`),
  тост «Добавлено в отложенные», шторка остаётся открытой, повторный клик — тост «Уже в отложенных» без нового вызова;
  «Скачать» шлёт `download` и показывает «Скачивается…» (`#3ea6ff`), событие `download` c `progress:0.42` → «Скачивается 42%»,
  `state:'done'` → «Скачано»; повторное скачивание + `isDownloaded=true` + сдвиг часов на 2 с + тик → «Скачано» (опрос);
  после переоткрытия шторки тексты «Скачано»/«В отложенных» подтверждаются флагами;
- бейджи скрываются (`display:none`), если `hello()` без счётчиков; возвращаются при их наличии;
- `openDeferred`/`openDownloads` из шторки шлют `{}` и закрывают шторку; кнопки навигации `#ytu-nav-deferred`/`#ytu-nav-downloads`
  шлют те же действия; `#ytu-check-update` шлёт `checkUpdate` с `{}` и закрывает шторку, в том числе при ошибке моста
  (`ok:false`, пишется `warn` в лог);
- плитка «Фон»: `Выключен` → `Играет` → `Ошибка` → `Выключен` по событиям плеера;
- лента (`/`): `#ytu-bg` нет в DOM, шестерёнка и пункты навигации на месте, `#ytu-ctx` `display:none` и его кнопки пропускаются D-pad
  (порядок `× → Отложенные → Загрузки → Проверить обновления → Закрыть`), карточные кнопки не создаются; возврат на watch возвращает «Фон» и контекст;
- SPA-перерисовки: замена шапки (шестерёнка переезжает в новую, ровно одна), замена `ytm-pivot-bar-renderer` (новые Shorts/«+» скрыты,
  порядок верный, дубликатов нет), замена `.ytp-right-controls` (`#ytu-bg` переезжает в новые контролы, всего 4 встроенных узла);
- широкий экран (960px): `#ytu-gear` 44×44, `#ytu-bg` высота/min-height/min-width 44, `×` 44, `#ytu-check-update` min-height 44,
  контекстные кнопки и кнопки разделов ≥44, «Закрыть» 44, пункты навигации 56px/10px; узкий (360px): 40/38/36/44/40/52/36;
- fallback без родных контролов: `#ytu-bg` внутри `ytm-player`, `position:absolute; right:8px; bottom:46px`, у корня выставлен
  `position:relative`, фон `rgba(0,0,0,0.55)`; класс `ytp-autohide` на корне скрывает кнопку, снятие — показывает; при появлении
  `.ytp-right-controls` кнопка переезжает туда, `position` корня восстанавливается, дубликатов нет, ручной «Фон» шлёт payload без `auto`;
- только шапка (нет навигации и плеера): шестерёнка встроена, `#ytu-nav-*` и `#ytu-bg` отсутствуют, ровно 1 встроенный узел,
  шторка открывается из шестерёнки, контекст виден на watch, `warn`-логов нет;
- fullscreen-класс: шторка закрывается, тост скрывается, `#ytu-bg` остаётся в контролах, `#ytu-gear` на месте; после выхода всё работает;
- смена якоря логотипа (ссылка-логотип с текстом `YouTube` без отдельного заголовка): шестерёнка сразу после ссылки, дубля нет;
- мобильный плеер `m.youtube.com` (`#player-container-id > #player > #movie_player > .html5-video-container` нулевой высоты
  + `#player-control-container … #player-control-overlay.new-controls > .player-controls-content > .player-controls-bottom-right`):
  `#ytu-bg` внутри `#player-container-id` (не в `.html5-video-container`), `position:absolute; right:80px; bottom:33px;
  z-index:25; display:inline-flex` (видима при `ytp-hide-controls`/`ytp-autohide`), фон `rgba(0,0,0,0.62)`, радиус `18px`, текст
  «Фон»; при fullscreen-растяжении контейнера (412×915, fullscreen-кнопка уезжает вниз) координаты пересчитываются
  (`right:80px; bottom:97px`); ручной клик шлёт `background` без `auto`/`positionMs`, после `ready` фон `rgba(220,0,0,0.82)`;
  `warn`-логов нет;
- карточка-`yt-lockup-view-model` (как на главной): контейнер `[data-ytu-thumb-actions="1"]` в `.ytLockupViewModelHost`
  (`position:absolute; top:8px; right:8px; z-index:4`, хосту при `static` ставится `relative`), две кнопки
  `<button type="button">` 36×36 `border-radius:50%`, `data-ytu-ui="1"`, aria-label «Отложить в Отложенные»/«Скачать видео»,
  заголовок/канал из `h3[title]`/`yt-content-metadata-view-model`; флаги `isDeferred`/`isDownloaded` запрошены по одному разу;
  клик «Отложить»: `defaultPrevented`, `stopPropagation`, `defer` с `{videoId,title,channel,url}`, зелёная закладка
  (`rgba(31,122,74,0.94)`, `aria-pressed="true"`, «Уже в отложенных»), тост «Добавлено в отложенные», повторный клик без
  нового вызова моста («Уже в отложенных»); клик «Скачать»: `download` с теми же полями, `.is-dl-active`, синий фон
  `rgba(24,98,170,0.94)`, «Скачивается…», тост «Скачивание начато», повторный клик «Скачивание уже идёт» без второго
  `download`; через 1.5 с опрос `isDownloaded=true` → «Скачано» (зелёный, класс снят), повторный клик «Уже скачано»;
- карточки поиска/шортсов/канала: `ytm-video-with-context-renderer > ytm-media-item` (один контейнер на карточку внутри
  `ytm-thumbnail-cover`, заголовок/канал из `h3.media-item-headline`/byline, уже отложенное видео сразу зелёное);
  `ytm-shorts-lockup-view-model` (`placement="tl"`, `left:8px; right:auto; top:32px`, заголовок без « - play Short»);
  `ytm-compact-video-renderer` (`data-size="compact"`, кнопки 32×32, иконка 18px, `h4.YtmCompactMediaItemHeadline`);
  плейлист-подборка (`yt-collection-thumbnail-view-model`) и карточка внутри `#player-container-id` кнопок не получают;
  идемпотентные тики не пересоздают узлы; переиспользование карточки под новый `videoId` обновляет данные и сбрасывает
  состояние; удалённая карточка → контейнер удалён; на ширине 960px кнопки 44×44;
- навигация при изначально пустом `ytm-pivot-bar-renderer`: пара `#ytu-nav-*` вставляется в пустой бар, повторные тики не
  ломаются, после появления `.pivot-bar` с вкладками Home/Shorts/You кнопки переезжают в него, Shorts скрыт, порядок
  Home → `#ytu-nav-deferred` → `#ytu-nav-downloads` → You, `warn`-логов нет.

Fake DOM не проверяет реальную вёрстку WebView, поведение `visibilitychange` на устройстве и нативную сторону
(`__ytuOnHidden` из `onStop()`, остановку ExoPlayer по `true` от `__ytuResumeFromBackground`).

### Живая проверка на эмуляторе (реальный m.youtube.com)

Эмулятор `YtuPhone` (Android 15 x86_64, 1080×2400, WebView 124, userdebug), release-сборка flavor `web`, туннель через
стратегию `oob` (автоподбор после сброса нерабочей `split`). DOM снимался через CDP (`webview_devtools_remote_<pid>`,
`Runtime.evaluate`); для этого в `WebShellActivity.kt` временно включался `WebView.setWebContentsDebuggingEnabled(true)`,
после проверки строка возвращена к `if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)`.
Отмечу: на userdebug-эмуляторе (`ro.debuggable=1`) WebView отдаёт devtools-сокет даже без явного включения; в финальном
release-APK вызова `setWebContentsDebuggingEnabled` нет (R8/компилятор вырезает ветку `BuildConfig.DEBUG=false`).

Наблюдения (скриншоты `%TEMP%\opencode\ytu21-*.png`):
- **watch** (`/watch?v=aqz-KE-bpKQ`): `#ytu-bg` → `#player-container-id`, rect `[264,209 68×38]`, `position:absolute`, фон
  `rgba(0,0,0,0.62)`, радиус `18px`, z-index `25`, `elementFromPoint` в центре кнопки — сама кнопка. С родными контролами
  (тап по видео) «Фон» стоит справа от таймера «0:38 / 10:34» и слева вплотную к кнопке полноэкранного режима, не перекрывая
  таймлайн; при скрытых контролах остаётся видимой в правом нижнем углу видео.
- **тап «Фон»** (обычный режим): лог `web: фон: aqz-KE-bpKQ с позиции 27715 мс`, тост «Играет в фоне», `MediaSession`
  `PLAYING`, фон кнопки `rgba(220,0,0,0.82)`, фокус на `#ytu-bg` (focus-ring виден). Payload без `auto`.
- **fullscreen**: после тапа по кнопке полноэкранного режима `document.fullscreenElement === #player-container-id`
  (rect `[0,0 412×915]`), `#ytu-bg` внутри него, rect `[264,780 68×38]` (`right:80px; bottom:97px`); тап по кнопке в
  полноэкранном режиме → лог `web: фон: aqz-KE-bpKQ с позиции 63867 мс`, «Играет в фоне».
- **авто-фон**: `window.__ytuOnHidden()` при играющем видео вернул `true`, второй вызов — `false` (латч); в логе
  `web: фон(авто): запрос устарел (снова в приложении)` — нативная сторона штатно отклонила авто-команду, т.к. activity
  была на переднем плане.
- **главная** (`https://m.youtube.com/`): 8 контейнеров на карточках (`yt-lockup-view-model`, `rect [326,106 78×36]`,
  `data-size="normal"`, 36px); плейлист-подборка «Общая психология…» без кнопок; у карточек корректные `title`/`channel`
  («Big Buck Bunny» / «Blender», «Me at the zoo - 20 Years Later» / «Cody Hales»). После перезапуска уже отложенное
  видео (`YE7VzlLtp-4`) сразу показано зелёной закладкой (флаг из нативного хранилища).
- **тап «Отложить» на карточке**: `preventDefault`/`stopPropagation`, URL остался `https://m.youtube.com/` (watch не
  открылся), тост «Добавлено в отложенные», кнопка зелёная «Уже в отложенных»; нативный экран «Отложенные» (нижняя
  навигация) показывает «Big Buck Bunny» первым (добавлено 21 дек.).
- **тап «Скачать» на карточке**: тост «Скачивание начато», `DownloadService` получил `ACTION_ENQUEUE`, кнопка синяя
  пульсирующая «Скачивается…», через 1.5 с — зелёная галочка «Скачано»; в нативном экране «Загрузки» появилась запись с
  корректным заголовком («Me at the zoo - 20 Years Later» — «Готово, 11.4 МБ»; другая карточка «GPT 6.3 ASTRA…» —
  «Ошибка загрузки» из-за резолвера/туннеля, не из-за UI).
- **поиск** (`/results?search_query=music`): 32 контейнера — 2 крупных результата (`ytm-media-item`, 36px, top-right) и
  полка Shorts (compact 32px, top-left, `top:28px` ниже бейджа «New»); тап «Отложить» на первом результате — тост
  «Добавлено в отложенные», кнопка зелёная, URL не изменился; «Отложенные» пополнились.
- **канал** (`/@BlenderOfficial/videos`): 30 компактных карточек (`ytm-compact-video-renderer`, `data-size="compact"`,
  32px, `rect [99,473 68×32]`, заголовок из `h4.YtmCompactMediaItemHeadline`).
- **логи**: `YtuWeb` без `warn` после фикса навигации (до него на главной дважды падал `placeNavPair`: `appendChild …
  The new child element contains the parent`).

Не проверено вживую: подписки (аккаунт не авторизован в эмуляторе), планшет/ТВ-ширина ≥600px на реальном устройстве
(только fake DOM), страницы `/shorts/<id>` и `/live/<id>` (кнопка «Фон» там уйдёт в `fallback`/`overlay` по общим
правилам), нативные события `type:"download"`, длительная работа после многих SPA-переходов.

### Headless Chromium на синтетической странице

Дополнительно `inject.js` прогнан в headless Chrome (`--headless=new`, реальный DOM/CSS/`getComputedStyle`,
`history.pushState`, `KeyboardEvent`, `element.click()`) на локальной HTTPS-странице с хостом `m.youtube.com`
и синтетической разметкой YouTube (шапка, `ytm-player` с `.ytp-right-controls`, нижняя панель, `<video>`, карточка с `<img>`).
Проверки: **56/56 PASS**, `warn`-логов нет. Подтверждено в реальном браузере: позиция шестерёнки после названия YouTube и размер 40×40
(innerWidth 500 < 600), скрытие Shorts/«+» и видимый порядок 5 пунктов, высота пункта 56px, цвет `rgb(170,170,170)`, подпись 10px,
иконка 22×22, `#ytu-bg` внутри `.ytp-right-controls` (высота 38px, белый текст, «Фон»), ручной `background` без `auto`/`positionMs`,
открытие шторки с фоном `rgb(31,31,31)`, радиусами 22px, прижатием к низу вьюпорта, фокус на `×`, порядок D-pad и `ArrowDown`/`End`/`Home`,
`defer`/`download` и события скачивания (чужой `videoId` игнорируется, свой показывает 42%), `checkUpdate` и закрытие, отсутствие перехвата
стрелок вне шторки, `openDeferred`/`openDownloads` из навигации, `Esc` с возвратом фокуса, переезд `#ytu-bg` и пунктов навигации после
замены контролов/панели, отсутствие `#ytu-bg` и скрытие контекста на `/`, ровно 4 встроенных узла. Скриншот шторки на 500×950 визуально
совпал с мокапом (handle, бренд, заголовок, зелёная пилюля, сетка 2×2, кнопки разделов с бейджами `3`/`1/2`, «Проверить обновления», «Закрыть»).

Ограничения этой проверки: разметка синтетическая (не настоящий `m.youtube.com`), headless Chrome не даёт ширину окна меньше 500 CSS px
(поэтому узкие 360–400 px и ширина ≥600 px проверены только fake-DOM smoke и расчётом inline-стилей), полноэкранный режим и
авто-фон/возврат из фона проверены только в fake DOM. Прогон относится к версии до добавления overlay-режима «Фон»
(`#player-container-id`) и кнопок на превью карточек — они покрыты fake-DOM smoke (37 проверок) и живой проверкой на эмуляторе
(раздел «Живая проверка на эмуляторе»), в headless Chrome на синтетической странице не перепрогонялись.

### Ручной чек-лист на устройстве

1. Шапка: шестерёнка сразу после логотипа/названия YouTube, выглядит родной (40px, без плашки), на ТВ/широком экране — 44px; нажатие открывает шторку.
2. Нижняя навигация: пунктов Shorts и «+» нет, пустых дыр нет; порядок Главная → Отложенные → Загрузки → Подписки → Вы; нажатие
   «Отложенные»/«Загрузки» открывает нативные экраны библиотеки; нажатый пункт подсвечивается `#F1F1F1`; на ТВ пункты фокусируемы пультом.
3. Видео: «Фон» (наушники + подпись, тёмная пилюля) в правом нижнем углу плеера — при видимых контролах вплотную слева от
   кнопки полноэкранного режима в одном ряду с таймером, при скрытых контролах остаётся видимой; не перекрывает play/паузу,
   таймлайн и таймер; в полноэкранном режиме остаётся доступной (пересчитывает позицию).
4. «Фон» вручную: «Готовим поток…» → «Играет в фоне» (кнопка с красноватым фоном); ошибка → `Фон: ...` и обычный вид кнопки.
5. Авто-фон: при играющем видео выключить экран / Home / переключить приложение — звук продолжается без нажатия «Фон»; на паузе, при
   `currentTime === 0` и на ленте не запускается; повторное скрытие после возврата снова срабатывает; на устройстве проверить, что `onStop()`
   вызывает `window.__ytuOnHidden()` и что `background` уходит с `auto:true` и `positionMs`.
6. Возврат из фона: `window.__ytuResumeFromBackground(positionMs, play)` снимает mute, ставит позицию, запускает видео (если `play !== false`)
   и сбрасывает подсветку «Фон»; `stop` из JS не вызывается.
7. Шторка на видео: фон `#1F1F1F`, радиусы 22px сверху, handle, «YtUnblock» + зелёная пилюля «Обход активен», сетка 2×2 (Обход/Порт/Аккаунт/Фон),
   контекстный блок «Отложить»/«Скачать», две большие кнопки разделов с бейджами (если нативный слой присылает счётчики; иначе без бейджей),
   «Проверить обновления» текстом, «Закрыть»; лист не вылезает за экран, прокручивается при необходимости.
8. Контекстные кнопки на видео: «Отложить» → «В отложенных» (зелёным), тост «Добавлено в отложенные», повторно — «Уже в отложенных»;
   «Скачать» → «Скачивается…» (после готовности/переоткрытия шторки — «Скачано»); на ленте блока нет; при переходе на другое видео состояние обновляется.
9. «Проверить обновления»: вызывает `checkUpdate` (после добавления нативного обработчика — запускает проверку), шторка закрывается; пока обработчика
   нет — шторка тоже закрывается, в логе `warn inject:checkUpdate`.
10. Шторка: закрытие по фону, `×`, «Закрыть», `Esc`; с пульта стрелки/`Home`/`End`/`Enter` работают, focus-ring виден; порядок обхода как в разделе 4;
    вне шторки пульт/стрелки работают в YouTube как обычно.
11. Лента, поиск, канал, рекомендации: «Фон» отсутствует, шестерёнка в шапке и «Отложенные»/«Загрузки» в нижней панели на месте;
    на каждой карточке-видео поверх миниатюры две компактные кнопки (закладка и стрелка) в правом верхнем углу (Shorts — слева под бейджем «New»),
    плейлисты-подборки без кнопок; кнопки не перекрывают длительность/бейджи.
12. Переходы SPA (видео → лента → другое видео, Shorts, live): кнопки не дублируются, не пропадают, «Фон» появляется/исчезает по контексту; после
    перерисовки плеера/шапки/панели/ленты кнопки возвращаются на место.
13. Полноэкранный режим: шторка закрыта, тост скрыт, «Фон» доступна (рядом с кнопкой выхода из полноэкранного режима при видимых контролах).
14. ТВ/широкий экран (≥600px): кнопки не меньше 44px по высоте/ширине (в т.ч. на превью карточек), шапка/навигация/шторка не вылезают за экран.
15. Страница входа Google: UI отсутствует.
16. Карточки: тап по закладке → тост «Добавлено в отложенные», кнопка зелёная с залитой закладкой, видео не открывается; повторный тап —
    «Уже в отложенных»; тап по стрелке → «Скачивание начато», кнопка синяя пульсирует, затем зелёная галочка «Скачано», видео не открывается;
    уже отложенные/скачанные видео при загрузке страницы сразу подсвечены; нативный экран «Отложенные»/«Загрузки» пополняется с корректным заголовком.

## 8. Риски и непроверенное

- Разметка реального `m.youtube.com` проверена на эмуляторе Android 15 (WebView 124, 412×842 CSS px): мобильный плеер,
  главная, поиск, канал и рекомендации (см. раздел 7 «Живая проверка на эмуляторе»). Разметка YouTube меняется: селекторы
  карточек (`yt-lockup-view-model`, `ytm-video-with-context-renderer`, `ytm-compact-video-renderer`,
  `ytm-shorts-lockup-view-model`) и плеера (`#player-container-id`, `.player-controls-bottom-right`) покрыты запасными
  вариантами, но при смене имён кнопки на превью могут перестать появляться, а «Фон» уйдёт в `fallback`-режим.
  Если якорь логотипа не найден, `#ytu-gear` не вставляется и шторка остаётся недоступной (плавающего запасного UI по требованию нет).
- В верхней панели: если логотип и название YouTube свёрстаны иначе (например, название внутри ссылки без классов), кнопка встанет после ссылки-логотипа;
  возможное смещение на 1–2 соседних элемента в нестандартной вёрстке. Если `a[href="/"]` в шапке — не логотип, а служебная ссылка без логотипа/слова
  YouTube, она не выбирается; при наличии `#logo`/`.mobile-topbar-logo` приоритет у них.
- Нижняя панель: эвристика Shorts/«+» опирается на текст/`aria-label`/`icon`-атрибуты; в локали с другими подписями (не ru/en) «+» может не
  определяться по тексту и определится только по `icon`-атрибуту `add/plus/create/upload`; если и его нет — пункт «+» останется видимым
  (шесть пунктов вместо пяти). Обёртка с несколькими вкладками защищена от скрытия. Если YouTube не сохраняет наш `<button>` внутри `.pivot-bar`
  при перерисовке (например, полностью пересобирает контейнер), кнопки вернутся при следующем тике (≤700 мс) — возможен короткий «прыжок».
  При пустом на старте `ytm-pivot-bar-renderer` наши кнопки временно вставляются прямо в него и переезжают в `.pivot-bar`, когда YouTube
  дорисует вкладки; до этого момента навигация может выглядеть как только «Отложенные»/«Загрузки».
- «Фон» в плеере (мобильный overlay-режим): кнопка закреплена в `#player-container-id` с `right:80px; bottom:33px` и рассчитана на
  стандартную геометрию `.player-controls-bottom-right` (48×44, `right:24px; bottom:30px`, 412px ширины). Координаты пересчитываются
  от фактических прямоугольников контейнера и кнопки fullscreen, поэтому при другой ширине/полноэкранном режиме кнопка остаётся слева
  от fullscreen; если YouTube поменяет размеры так, что правая группа контролов станет шире 80px или переедет, кнопка может наложиться
  на соседние иконки — тогда нужно скорректировать зазор/привязку в `positionOverlayButton`. На очень узком плеере (<220×120) кнопка
  уходит в угол 8/8px. Подпись «Фон» видна всегда (на 412px ширина кнопки ~68px). В `native`-режиме (десктопная хромка `.ytp-*`)
  кнопка по-прежнему добавляется последним ребёнком в `.ytp-right-controls`/`.ytp-chrome-controls`/`.ytp-chrome-bottom` — на реальном
  мобильном `m.youtube.com` этот режим не наблюдался (`.ytp-chrome-bottom` отсутствует в DOM), поведение проверено только fake DOM/headless.
- `fallback`-режим (нет ни `.ytp-*`, ни `#player-container-id`): кнопка внутри контейнера плеера (`right:8px; bottom:46px`),
  `.html5-video-container` исключён из корней; на `/shorts/` и `/live/` реальная разметка не проверялась — возможное наложение на
  правый рейл действий Shorts. Скрытие при автозатухании контролов в `fallback` эвристическое (классы `ytp-autohide`/`ytp-hide-controls`/
  `ytp-autohide-active` на корне или `opacity:0` у панели контролов); если YouTube скрывает контролы иначе, кнопка останется видимой
  (в overlay-режиме кнопка намеренно видна всегда).
- `position:relative` на fallback-корне и на static-хосте карточки выставляется inline с `!important` и восстанавливается при переходе
  в другой режим/очистке; если YouTube сам поменяет inline-`position` узла, сохранённое значение может оказаться устаревшим (косметический риск).
- Кнопки на превью карточек: `IntersectionObserver`-запрос флагов даёт `isDeferred`/`isDownloaded` только для попавших в зону видимости
  карточек (по одному разу на `videoId`); нативный слой не пушит события об изменениях, поэтому при возврате в приложение
  (`visibilitychange` visible) кэш флагов сбрасывается и видимые карточки перепроверяются (`revalidateCardFlags`) — после удаления
  загрузки/отложенного подсветка сбрасывается. `isDownloaded` в `WebBridge` теперь `true` только для `DownloadStatus.DONE`
  (а не для любого статуса): после `download` карточка переходит в «Скачано» после завершения загрузки (опрос с backoff 1.5→15 с,
  до 5 минут); ошибка/отмена не подсвечиваются как «Скачано». Для карточек без названия канала в DOM (компактные карточки канала) `channel` передаётся
  пустым — мост использует только `videoId`, `url`, `title`. Клик по кнопке на превью останавливает всплытие, но если YouTube навесит
  навигацию на `pointerup`/`touchend` родительской ссылки в обход `click`, он всё же может открыть видео — в проверенных карточках
  (lockup, media-item, shorts, compact) навигация не срабатывала.
- Широкие экраны (≥600px) для кнопок на превью и overlay-режима «Фон» проверены только fake DOM (на эмуляторе ширина 412px);
  подписки не проверялись (аккаунт не авторизован в эмуляторе).
- Прокрутка/высота: `#ytu-sheet` ограничен `max-height:min(88vh,760px)` и `overflow-y:auto`; на очень низких экранах (ландшафт/ТВ с малым окном)
  шторка прокручивается, но D-pad-фокус не прокручивает её к кнопке автоматически (браузерный `focus()` обычно делает это сам).
- Бейджи «Отложенные»/«Загрузки» скрыты, пока нативный `hello()`/`status` не начнёт присылать счётчики (текущий `WebBridge.hello()` их не содержит).
  Без счётчиков кнопки разделов выглядят как в мокапе, но без цифр.
- Прогресс скачивания в контекстной кнопке: текущий `WebBridge` не пушит события скачивания, поэтому после `download` показывается «Скачивается…»
  без процентов; «Скачано» появляется после опроса `isDownloaded` (раз в 1.5 с, пока шторка открыта, до 5 минут) или при переоткрытии шторки/возврате
  в приложение. Если скачивание завершится после закрытия шторки, при следующем открытии/возврате флаг обновится. Если скачивание упало и нативный слой
  не шлёт событие ошибки, кнопка может оставаться «Скачивается…» до переоткрытия шторки (или пока не придёт `isDownloaded:true`/событие ошибки).
- `checkUpdate` на нативной стороне добавляется отдельным агентом; до этого каждый клик даёт `warn` в лог (шторка закрывается, тоста нет).
- `hello()` схема не зафиксирована; при новых ключах статус покажет `неизвестно`/`нет данных`, пока не добавлен alias. Текущие ключи `WebBridge`
  (`tunnel`, `httpPort`, `signedIn`, `mode`) поддержаны, счётчики — опциональны.
- Android back может уйти назад по WebView вместо закрытия шторки; закрывают `×`, фон, «Закрыть» и `Esc`. Нативная Activity может сама вызывать
  `window.YtuClosePanel()`.
- `pageAction` синхронный: открытие шторки делает до двух запросов флагов (+`hello`, `playerState`), смена видео — два запроса флагов, клик действия — один
  вызов; каждый вызов блокирует JS-поток на время работы нативного слоя. Опрос `isDownloaded` в `tick` выполняется только при открытой шторке и активном
  локальном ожидании скачивания, не чаще раза в 1.5 с (и не дольше 5 минут).
- Шторка не является полноценным focus trap: стрелки/`Home`/`End` ходят по кнопкам шторки, `Escape` закрывает и возвращает фокус, но `Tab` может
  уйти на элементы страницы за шторкой. Вне шторки обработчик клавиш ничего не перехватывает; встроенные кнопки навигации/шестерёнка/«Фон» —
  обычные `<button>`, их фокус и активацию с пульта/клавиатуры обеспечивает браузер/WebView.
- «Фон» (ручной и авто) после `ok` ждёт событие плеера: если WebView скрыт и события не пушатся, через 20 с сработает таймаут (тост не виден, в лог
  уйдёт `inject:background: таймаут`). При возврате в foreground `playerState` синхронизирует состояние, а таймаут продлевается.
- Авто-фон вызывается и из `pagehide`, который в Chromium приходит не только при уходе в фон, но и при перезагрузке/уходе со страницы с играющим видео.
  Если нативная сторона не должна запускать фон в таком случае, различать `onStop()` и `pagehide` нужно на нативном слое (или убрать `pagehide` из триггеров).
- `visibilitychange` при выключении экрана в WebView не гарантирован — поэтому нативный `onStop()` обязан вызывать `window.__ytuOnHidden()`; без этого
  авто-фон может не сработать. Обратный сценарий: если `onStop()` вызывается при каждом сворачивании, латч `hiddenBgSent` защищает от повторной команды
  в одном скрытии.
- При ошибке моста в авто-фоне (`ok:false`) команда не повторяется до возврата в foreground (латч скрытия), в UI ничего не показывается — только
  `log("warn", "inject:auto-bg: ...")`.
- `__ytuResumeFromBackground` сбрасывает `state.player = null`, поэтому плитка `Фон` в шторке показывает «Выключен» до следующего события
  `playerState`/`YtuNativeEvent`.
- Fullscreen без Fullscreen API и без классов `ytp/ytm-fullscreen` не детектируется; тогда нативная оболочка должна скрывать WebView. В детектируемом
  fullscreen встроенные кнопки остаются в DOM (в шапке/плеере) — если YouTube в полноэкранном режиме прячет шапку/панель, они скрыты вместе с ней.
- `defer` считается идемпотентным: шторка не шлёт повторный `defer` для уже отложенного текущего видео (тост «Уже в отложенных»), но после перезагрузки
  страницы/сброса состояния нативная сторона всё равно должна дедуплицировать по `videoId`.
- Нет действия удаления из отложенных: контракт его не содержит.
- Инлайновые стили кнопок заданы с `!important`, поэтому CSS-правило `@media (min-width:600px)` само по себе их не увеличивает — реальные размеры на
  широких экранах задаёт `applyWideControls()`; при добавлении новых кнопок в шторку/встройку нужно учесть это в обеих ветках (широкая/узкая).
- Если YouTube пересоздаст `#ytu-root` (крайне маловероятно, элемент с нашим id вне его шаблонов), `tick` пересоберёт UI и переставит встроенные кнопки;
  `#ytu-focus-style` при этом не дублируется.
