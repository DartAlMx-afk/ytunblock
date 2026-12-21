# M1. Исследование Android-версии «YouTube без VPN»

Дата: 2026-11-20. Автор: технический исследователь (субагент).
Статус: черновик для тимлида. Все факты — со ссылками. Где данных нет — написано «не найдено».
Оценки сроков помечены как оценки.

---

## 0. Короткий ответ (TL;DR)

**Главный вывод исследования: VpnService для нашей задачи не обязателен, и, вероятно, вреден.**

Chromium (а значит и Android WebView) умеет отдавать весь свой трафик в SOCKS5-прокси
через штатный API `androidx.webkit.ProxyController`, причём **DNS резолвится на стороне
прокси, а UDP не проксируется вообще**. Это ровно то, что нужно: одно приложение,
никакого VPN, никакой иконки ключа, никакого диалога согласия, нулевое влияние на другие
приложения — по построению, а не по настройке.

Итоговая рекомендация:

1. **Основной путь (делать первым):** WebView → локальный SOCKS5-фронт (Kotlin: DoH-резолв,
   проверка IP, каталог стратегий) → `ciadpi` (ByeDPI) → интернет. Без VpnService.
2. **Запасной путь (только если п.1 не даст 1080p на реальных устройствах/операторах):**
   VpnService с `addAllowedApplication(<наш пакет>)` + `hev-socks5-tunnel` + `ciadpi`.
   У этого пути есть скрытая стоимость: `hev` не умеет `VpnService.protect()`, а без него
   трафик самого движка заворачивается в собственный tun (петля). Нужен патч `hev`
   (MIT позволяет) или другой tun2socks.

Движок: **ByeDPI / `ciadpi`** — MIT, C, активен, встраивается как JNI-вызов `main()`
в отдельном потоке. Не брать `ByeDPIAndroid`/`ByeByeDPI` как код — они GPL-3.0 (вирусная
лицензия), но их можно читать как эталонную реализацию.

Каталог стратегий с Windows **не переносится 1:1**: в `ciadpi` нет `multisplit`,
`split-seqovl`, `fooling=ts/badseq`, а `md5sig` на Android недоступен. Победившая
стратегия `fake-ts-multisplit-568` на Android не воспроизводится. Нужен новый набор
из `split / disorder / oob / tlsrec / fake+ttl / udp-fake`.

Публикация: **RuStore — запрещено правилами** (п. 2.12, «средства обхода ограничений
доступа»). Google Play — практически недоступен (нужен объявленный VPN-core с шифрованием
до туннельного эндпоинта, которого у нас нет). Остаётся GitHub Releases / прямой APK.

---

## 1. Движок десинка для Android без root

### 1.1 ByeDPI (`hufrea/byedpi`, бинарь `ciadpi`)

| Параметр | Значение | Источник |
|---|---|---|
| Репозиторий | `hufrea/byedpi` (не «hufhendev» — такой репозиторий не существует) | <https://github.com/hufrea/byedpi> |
| Лицензия | **MIT** | <https://github.com/hufrea/byedpi/blob/main/LICENSE> |
| Язык | C | <https://api.github.com/repos/hufrea/byedpi> |
| Активность | последний push 2026-11-04, 3.5k★ | там же |
| Форма поставки | локальный **SOCKS5-прокси**, порт по умолчанию 1080; есть `--transparent` (только Linux, root) | README, раздел аргументов: <https://github.com/hufrea/byedpi/blob/main/README.md> |
| Сборка | `make` + gcc/clang; под Android — NDK (CMake/ndk-build) | README, раздел «Сборка» |

Поддерживаемые методы (из README):

| Метод | Аргумент | Комментарий для нас |
|---|---|---|
| split | `-s/--split pos[:repeats:skip][+s+h+n]` | есть, в т.ч. несколько раз → частичная замена multisplit |
| disorder | `-d/--disorder` | есть |
| oob / disoob | `-o` / `-q` | есть (URG-байт, хорошо работает в SNI: `3+s`) |
| fake | `-f/--fake` | есть, «подделка» перед первым куском |
| TTL подделки | `-t/--ttl` (по умолчанию 8) | есть |
| fake SNI | `-n/--fake-sni` (маски `? # *`) | есть |
| fake TLS-модификации | `-Q/--fake-tls-mod rand|orig|msize=n` | есть |
| произвольный fake-пакет | `-l/--fake-data <file|:str>` | **можно переиспользовать .bin из zapret** |
| разбиение ClientHello на записи | `-r/--tlsrec` | есть |
| UDP-фейк | `-a/--udp-fake <count>` | есть (актуально для QUIC) |
| автопереключение | `-A/--auto=torst|redirect|ssl_err|none`, `-L/--auto-mode`, кэш `-u` | встроенный автоподбор — можно не писать свой |
| фильтр по домену | `-H/--hosts <file|:str>` | аналог hostlist zapret |
| протоколы | `-K/--proto t,h,u,i` | можно ограничить только TLS |

Ограничения, важные для Android:

| Ограничение | Цитата/факт | Источник |
|---|---|---|
| `--md5sig` на Android недоступен | «Поддерживается только в Linux, может быть выключен в некоторых сборках ядра (< 3.9, **Android**)» | README, `-S, --md5sig` |
| `--drop-sack` только Linux | «Поддерживается только в Linux» | README, `-Y` |
| `--tfo` только Linux 4.11+ | «Поддерживается только в Linux (4.11+)» | README, `-F` |
| `--transparent` только root | «Запуск в режиме прозрачного прокси» + zapret-docs про rootless | README + см. 1.3 |
| DNS — системный | `getaddrinfo(host,...)` в `proxy.c:167` → netd → подмена DNS провайдером | <https://github.com/hufrea/byedpi/blob/main/src/proxy.c> |

**Вывод по DNS:** `ciadpi` резолвит имя системным резолвером. Значит подмена DNS
напрямую влияет на движок. Решается на нашем слое (см. §2.5 и §3.1): либо SOCKS5-фронт
резолвит через DoH и отдаёт движку IP, либо патчим `ciadpi` (MIT) на DoH.

### 1.2 Как встраивается (проверено по коду рабочей реализации)

`romanvht/ByeByeDPI` (GPL-3.0, Kotlin, 7.3k★, push 2026-11-18) — эталон интеграции:

* `ciadpi` подключён сабмодулем в `app/src/main/cpp/byedpi`;
* JNI-обёртка `byedpi-jni.c` вызывает `main(argc, argv)` в отдельном потоке,
  остановка — `shutdown(server_fd, SHUT_RDWR)`; никакого `exec` бинаря нет;
* tun2socks — `hev-socks5-tunnel`, вызывается как библиотека:
  `hev_socks5_tunnel_main_from_str(yaml, len, tun_fd)`, стоп — `hev_socks5_tunnel_quit()`;
* JVM-класс `NativeSession` держит tun fd и поток туннеля, `Configuration(args, host, port, dns, ipv6, appListType, apps)`.

Ссылки:
<https://github.com/romanvht/ByeByeDPI/blob/master/app/src/main/cpp/byedpi-jni.c>,
<https://github.com/romanvht/ByeByeDPI/blob/master/app/src/main/cpp/hev-jni.c>,
<https://github.com/romanvht/ByeByeDPI/blob/master/app/src/main/java/io/github/romanvht/byedpi/services/ByeDpiVpnService.kt>.

Это снимает главный риск интеграции: **путь «JNI + main() в потоке» уже пройден и
работает в проде у приложения с 7k звёзд.** Нам не нужно изобретать упаковку бинаря
в APK и обход SELinux (проблема `exec` из `/data/local/tmp`, см. §1.3).

### 1.3 Альтернативы

| Движок | Лицензия | Язык | Android без root | Состояние | Вывод |
|---|---|---|---|---|---|
| **ByeDPI (`ciadpi`)** | MIT | C | да (SOCKS5 + JNI) | активен, 3.5k★ | **брать** |
| zapret `tpws` | MIT | C/C++ | **да, но только `--socks`** | активен | жизнеспособен, но нет JNI-обвязки и нет готового Android-опыта; API хуже |
| zapret `nfqws` | MIT | C | нет (нужен root/NFQUEUE) | активен | не наш путь |
| GoodbyeDPI | Apache-2.0 | C | **нет**: только Windows/WinDivert | 28.9k★, push 2026-01 | не подходит |
| PowerTunnel | GPL-3.0 | Java | да (есть Android-обвязка; детально не проверял) | последний push 2023-09 | заброшен, GPL — не брать |
| tun2socks (hev / xjasonlyu) | MIT | C/Go | да | hev активен, 2.1k★ | это не движок десинка, это транспорт |

Ключевая цитата про `tpws` (опровергает «tpws на Android невозможен»):

> «Its not possible to use **nfqws** and **tpws** in transparent proxy mode without root
> privileges. Without root **tpws** can run in `--socks` mode.»
> — <https://github.com/bol-van/zapret/blob/master/docs/readme.en.md> (раздел Android)

Там же: «Selinux prevents running executables in `/data/local/tmp` from apps» — то есть
запуск внешнего бинаря из APK-пути нетривиален; именно поэтому JNI-путь ByeDPI выигрывает.

PowerTunnel: <https://github.com/krlvm/PowerTunnel> (GPL-3.0, Java, push 2023-09-06).
GoodbyeDPI: <https://github.com/ValdikSS/GoodbyeDPI> (Apache-2.0, «for Windows»).

### 1.4 Итог по движку

**База — `hufrea/byedpi` (MIT) + `heiher/hev-socks5-tunnel` (MIT).**
Оба MIT → можно публиковать закрытый исходник, можно менять код, можно шиппить в APK.
GPL-приложения (`ByeDPIAndroid`, `ByeByeDPI`, `PowerTunnel`) используем **только как
справочник архитектуры**, код не копируем.

---

## 2. VpnService и изоляция

### 2.1 Per-app VPN: как работает

`VpnService.Builder.addAllowedApplication(pkg)` (API 21):

> «If this method is called at least once, only applications added through this method
> (and no others) are allowed access. Else … all applications are allowed by default.
> If some applications are added, other, un-added applications **will use networking as
> if the VPN wasn't running**.»
> — <https://developer.android.com/reference/android/net/VpnService.Builder#addAllowedApplication(java.lang.String)>

Это **документальное подтверждение требования заказчика**: при allowlist из одного нашего
пакета остальные приложения ходят в сеть мимо tun.

Ограничения механизма:

| Ограничение | Факт | Источник |
|---|---|---|
| Нельзя смешивать allow и deny | `UnsupportedOperationException` | там же |
| Списки задаются **до** `establish()`, менять — только пересоздавать VPN | «must set the lists before the connection is established» | <https://developer.android.com/develop/connectivity/vpn#per-app> |
| Только один активный VPN на пользователя | «There's only one active service per user or profile» | там же |
| Пакет должен быть установлен | `NameNotFoundException` | Builder API |
| `prepare()` спрашивать всегда | «Always call VpnService.prepare() because a person might have set a different app» | там же |

### 2.2 Always-on VPN и «Block connections without VPN» — ловушка для UX

> «When non-VPN traffic is blocked, apps that aren't in an allowed list or in a disallowed
> list **lose their network connection**.»
> — <https://developer.android.com/develop/connectivity/vpn#always-on-vpn>

То есть если пользователь включит always-on + «блокировать соединения без VPN», а мы
сидим в allowlist из одного себя — **у пользователя умрёт интернет во всех остальных
приложениях**. Это ровно то, чего заказчик не хочет.

Митигация: в манифесте отключить участие в always-on:

```xml
<meta-data android:name="android.net.VpnService.SUPPORTS_ALWAYS_ON" android:value="false"/>
```
(<https://developer.android.com/develop/connectivity/vpn#opt-out-of-always-on>)

Плюс: система всё равно может стартовать сервис в фоне при always-on — код должен
уметь жить без UI (`onStartCommand` без наших extras). Там же описано, как детектить
такой старт (флаг в Intent).

### 2.3 Иконка ключа в статусбаре

> «The status bar includes a VPN (key) icon to indicate an active connection.»
> — <https://developer.android.com/develop/connectivity/vpn#user-experience>

Официального API «скрыть иконку» **нет — не найдено**. Скрытие требует root/Xposed:
например, приложение `WINGS-N/WINGSV` в описании прямо указывает «Xposed модуль для
скрытия VPN» (<https://github.com/WINGS-N/WINGSV>). Для non-root продукта иконка
остаётся. Это ещё один аргумент против VpnService, если нам не нужен именно VPN.

### 2.4 Петля «свой трафик в свой tun» — главная скрытая стоимость

Android-гайд прямо требует:

> «Call `VpnService.protect()` to keep your app's tunnel socket outside of the system VPN
> and avoid a circular connection.»
> — <https://developer.android.com/develop/connectivity/vpn#connect-a-service>

Наш случай особый: браузер (WebView) живёт **в том же пакете**, что и VPN, и мы обязаны
включить себя в allowlist. Значит **все** сокеты пакета, включая исходящие сокеты
`hev-socks5-tunnel` и `ciadpi`, попадут в tun → петля.

Проверено по исходникам `hev-socks5-tunnel` (zip main, grep по `*.c/*.h`):
**хука `protect`/`bindSocket` нет вообще.** У него есть только `socks5.mark` (SO_MARK,
на Android без root не выставить).

Как это обходят существующие приложения: `ByeByeDPI` в режиме whitelist добавляет
**только выбранные пользователем пакеты** и не добавляет себя, а в blacklist — явно
`addDisallowedApplication(свой пакет)`. Своё приложение никогда не оказывается внутри
своего же tun, поэтому `protect` и не нужен. Наш сценарий (браузер внутри VPN-пакета)
так обойти нельзя.

Следствия для архитектуры B (VpnService):
1. патчить `hev` (MIT) — добавить колбэк `protect(fd)` и вызывать `VpnService.protect(fd)`
   после каждого `socket()`; ~20–30 строк в 2–3 файлах + JNI;
2. либо взять tun2socks с готовым protect-хуком (проверять отдельно; в `hev` его нет);
3. либо принять, что придётся держать браузер во втором пакете (два APK) — плохой UX.

### 2.5 DoH внутри VpnService

Схема, которая работает и не требует патчей:

1. `builder.addDnsServer("10.10.10.1")` — адрес «из тумана» внутри tun;
2. в приложении поднять UDP/TCP-резолвер на этот адрес, который отвечает по RFC 8484 (DoH)
   через сокет, привязанный к нижележащей сети (`protect()`/`Network.bindSocket`);
3. в `hev` включить `mapdns` — он переписывает назначение DNS-пакетов на наш локальный
   резолвер (`mapdns.address`, `mapdns.port` в YAML:
   <https://github.com/heiher/hev-socks5-tunnel/blob/main/README.md>).

Минусы: лишний слой, лишние задержки, и всё равно нужен `protect` для сокета DoH.

**Проще (и это рекомендация):** не делать DoH внутри VpnService, а сделать его в
SOCKS5-фронте (см. §3.1). Резолв тогда происходит до tun и вообще не зависит от VpnService.

### 2.6 Прочие ограничения VpnService

| Тема | Факт | Источник |
|---|---|---|
| MTU | `setMtu()`; если не задать — дефолт ОС. В `hev` дефолт в конфиге **8500**, для мобильного tun надо ставить явно (1500 / 1400 при проблемах) | Builder API + `src/hev-config.c` |
| IPv6 | «если не добавлен ни адрес, ни маршрут, ни DNS семейства — весь исходящий трафик этого семейства **блокируется**»; `allowFamily(AF_INET6)` разблокирует | Builder API, `allowFamily` |
| IPv6 в проде | `ByeByeDPI` по умолчанию **не** добавляет IPv6 и включает его опцией (`fd00::1/128` + `::/0`) | `ByeDpiVpnService.kt` |
| Metered | для targetSdk ≥ Q VPN по умолчанию считается metered; надо `setMetered(false)` | Builder API, `setMetered` |
| FGS с Android 14 | нужен тип; для VPN подходит `systemExempted`, но он разрешён только если приложение — «VPN apps (configured using Settings > Network & Internet > VPN)». Иначе `ForegroundServiceTypeNotAllowedException` | <https://developer.android.com/develop/background-work/services/fgs/service-types#system-exempted> |
| FGS в проде | `ByeByeDPI` вызывает `startForeground(..., FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)` на API 34+ | `ByeDpiVpnService.kt` |
| Батарея | tun2socks = копирование каждого пакета в userspace + wake-ups. Точных цифр для нашего профиля **не найдено**; замер обязателен (30 мин 1080p) | — |
| Фон | Android 8+ режет фоновые сервисы; без FGS сервис умрёт | <https://developer.android.com/develop/connectivity/vpn#lifecycle> |

### 2.7 Альтернатива VpnService, которая снимает всё вышеперечисленное: `ProxyController`

`androidx.webkit.ProxyController` (с 1.1.0):

> «Manages setting and clearing a **process-specific** override for the Android
> system-wide proxy settings that govern network requests made by WebView.»
> — <https://developer.android.com/reference/androidx/webkit/ProxyController>

`ProxyConfig.Builder.addProxyRule()` поддерживает SOCKS:

> «Scheme … must be `HTTP`, `HTTPS` or SOCKS … Port … defaults to … `1080` for SOCKS.»
> — <https://developer.android.com/reference/androidx/webkit/ProxyConfig.Builder>

Проверять поддержку обязательно:
`WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)`,
иначе `UnsupportedOperationException`.

Почему это идеально ложится на нашу задачу — официальная документация Chromium:

> «In Chrome when a proxy's scheme is set to SOCKSv5, **name resolution is always done
> proxy side** …»
> «In Chrome SOCKSv5 is only used to proxy **TCP**-based URL requests. It cannot be used
> to relay UDP traffic.»
> — <https://chromium.googlesource.com/chromium/src/+/main/net/docs/proxy.md>

То есть:
* DNS-подмена провайдера обходится автоматически (имя уходит в наш прокси, мы резолвим по DoH);
* QUIC/UDP отключается сам → не нужен `udp-fake`, не нужны пляски с QUIC;
* прокси-оверрайд действует **только на WebView нашего процесса** — другие приложения
  не затрагиваются вообще, без allowlist, без ключа в статусбаре, без согласия.

---

## 3. Воспроизведение YouTube на Android

### 3.1 Путь A: WebView + `m.youtube.com` (+ SOCKS5-фронт)

Что подтверждено:

| Факт | Источник |
|---|---|
| WebView можно направить в SOCKS5 с remote DNS | ProxyController + Chromium proxy docs (см. §2.7) |
| UDP/QUIC через SOCKS5 не пойдёт → всё на TCP/443, где наш desync и работает | там же |
| Вход в аккаунт Google во встроенном браузере блокируется Google | «Google might stop sign-ins from browsers that … **Are embedded in a different application**» — <https://support.google.com/accounts/answer/7675428> (там же совет разработчикам CEF «migrate to a more secure alternative») |
| UA WebView содержит токен `wv` → сайт может детектить встроенный браузер | тривиально проверяется на устройстве (`navigator.userAgent`), документального «официального» источника не найдено |

Что **не подтверждено** (нужен замер, см. §9):
* играет ли `m.youtube.com` в Android WebView вообще и на каком максимуме (360/720/1080);
* какой Widevine уровень доступен WebView (ожидаемо L3, L1 WebView не даёт — **официального
  подтверждения не нашёл**);
* не деградирует ли YouTube качество/плеер при `wv`-UA; лечится подменой UA
  (`WebSettings.setUserAgentString`) — это стандартный API, но эффект надо мерить.

Почему 1080p в принципе возможен: обычные видео YouTube не DRM-защищены (есть незашифрованные
адаптивные потоки), а на Windows-версии мы уже получили 1920×1080 в WebView2 с
`SW_SECURE_DECODE` (факт из `docs/PLAN.md`, не перепроверяю). Android WebView — тот же
Chromium, но с другим медиастеком (MediaCodec), поэтому перенос не гарантирован.

**Архитектура A (рекомендуемая):**

```
WebView (m.youtube.com, UA подменён)
   │  ProxyController → SOCKS5 127.0.0.1:1080
   ▼
[наш Kotlin-фронт]  SOCKS5-сервер:
   • принимает CONNECT host:443 (имя, не IP)
   • резолвит через DoH (несколько провайдеров, bootstrap по IP)
   • отбрасывает «мёртвые»/подменённые IP (TCP 443 probe — логика IpPinService с Windows)
   • решает: этот домен гнать через движок или напрямую
   ▼
ciadpi (JNI, MIT)  — desync по TLS ClientHello
   ▼
Internet
```

Плюсы: нет VPN-разрешений, нет FGS, нет батарейного оверхеда tun2socks, нет вендорских
убийц фона, нет риска «умер движок → умер весь интернет приложения», мгновенный
автоподбор (перезапуск ciadpi с другими аргументами — секунды, без пересоздания VPN).

Минусы: работает только для WebView (для нас это ок); зависит от поддержки
`PROXY_OVERRIDE` провайдером WebView; надо проверить, что медиа-запросы `<video>`
действительно идут через прокси.

### 3.2 Путь B: Media3/ExoPlayer + InnerTube (нативный плеер)

Состояние YouTube в 2026 (yt-dlp, обновлено 2026-07-12):

> «YouTube is at present rolling out changes to **enforce PO Tokens for video playback**.»
> «web … **Only SABR formats available**»
> «tv … All formats **DRM'd** if cookies … aren't passed. Only SABR formats available in some cases»
> — <https://github.com/yt-dlp/yt-dlp/wiki/PO-Token-Guide>

Дополнительно из того же документа: PO-токен привязан к **video ID** (новый на каждое
видео), живёт ~12 часов, генерируется через BotGuard/DroidGuard, и для продакшена нужен
отдельный провайдер токенов (bgutil и т.п.). Это не «написали один раз» — это постоянная
гонка с YouTube.

Лицензии:

| Компонент | Лицензия | Последствия |
|---|---|---|
| NewPipeExtractor | **GPL-3.0** (<https://github.com/TeamNewPipe/NewPipeExtractor>) | линковка → наш APK обязан быть GPL-3.0 и с исходниками; для закрытого продукта неприемлемо |
| LibreTube | GPL-3.0 (форк NewPipe-стека) | то же |
| yt-dlp | Unlicense (public domain), но Python | на Android — только как внешний бинарь/Chaquo, тяжело и хрупко; текст лицензии: <https://github.com/yt-dlp/yt-dlp/blob/master/LICENSE> |
| Media3/ExoPlayer | Apache-2.0 | ок |

Плюс юридический риск: использование InnerTube вне официального клиента нарушает ToS
YouTube (точную формулировку ToS я **не проверял** — нужна юридическая проверка).

**Вывод:** путь B даёт лучший UX плеера, но требует GPL-кода либо постоянного
реверс-инжиниринга SABR/PO-токенов. Для MVP — нет.

### 3.3 Путь C: открывать во внешнем YouTube-приложении/браузере

Идея: наше приложение только «включает обход», видео открывается в `com.google.android.youtube`.

Проблема: per-app VPN покрывает **пакет**, а не «приложение-инициатор». Если мы добавим
`com.google.android.youtube` в allowlist своего VpnService — обход затронет чужое
приложение (нарушение требования заказчика по духу, хотя формально трафик чужого
приложения идёт через наш tun по нашему выбору). Если не добавим — YouTube пойдёт
напрямую и не заработает. Внешний браузер (Chrome) — то же самое.

Плюс: мы не контролируем плеер, качество, рекламу; ломается «настройки в меню YouTube».

**Вывод:** путь C несовместим с требованием изоляции. Годится только как кнопка
«открыть в браузере» для входа в аккаунт.

### 3.4 Сравнение путей

| Критерий | A: WebView + SOCKS5 | B: Media3 + InnerTube | C: внешнее приложение |
|---|---|---|---|
| 1080p | вероятно, требует замера | да, но зависит от SABR | зависит от чужого плеера |
| Вход в Google | **нет** (Google блокирует) | да (свой OAuth — тоже сложно) | да (в браузере) |
| Изоляция от других приложений | идеальная (0 влияния) | идеальная | **нарушена** |
| Лицензии | MIT/MIT | GPL-3.0 или реверс | — |
| Сопровождение | низкое (сайт сам обновляется) | высокое (PO-токены, SABR) | низкое |
| Срок MVP | минимальный | максимальный | минимальный, но продукт не наш |

**Итог: путь A.**

---

## 4. Публикация и политика

### 4.1 Google Play

Правила (официальная страница):
<https://support.google.com/googleplay/android-developer/answer/12564964>

Ключевые цитаты:

> «Only apps that use the VpnService and have VPN as their core functionality can create a
> secure device-level tunnel to a remote server.»

> «Apps that use the VpnService must: … **must encrypt the data from the device to the VPN
> tunnel endpoint** …»

> Декларация в Play Console обязательна; «Apps using VpnService outside of the permitted
> functionalities will be rejected»; нужен видеоролик ≤90 c и prominent disclosure.

Для нас это три стоп-сигнала:
1. у локального desync **нет туннельного эндпоинта** и нет шифрования — формально не
   выполняем пункт про шифрование;
2. категория «Browsers»/«Network-related tools» формально есть, но обход блокировок —
   не то, что ревьюеры любят;
3. демо-видео с «обходом блокировок» — прямой конфликт с политикой магазина, работающего
   в РФ.

Отдельно: путь A (без VpnService) под эти правила **вообще не попадает** — ещё один плюс.

Практика: `ByeDPIAndroid` и `ByeByeDPI` распространяются через GitHub и IzzyOnDroid,
а не через Play (<https://github.com/dovecoteescapee/ByeDPIAndroid> — бейджи GitHub/IzzyOnDroid).
Это косвенное подтверждение, что в Play таким приложениям не место.

### 4.2 RuStore — прямой запрет

Правила модерации RuStore, п. 2.12 «Средства обхода ограничений доступа»:

> «Запрещено публиковать приложения, обеспечивающие обход ограничений доступа к
> информации, установленных в Российской Федерации, **независимо от наименования и
> упаковки приложения**. К таким приложениям относятся … VPN-сервисы, прокси-сервисы,
> анонимайзеры, средства туннелирования трафика, средства маскировки DNS или IP …»
> Основание: ФЗ-149 ст. 15.8.
> — <https://www.rustore.ru/help/developers/publishing-and-verifying-apps/requirement-apps>

Это закрывает RuStore и для VPN-варианта, и для «умного браузера с прокси»: правило
применяется «по функциональности», а не по названию. Публикация = отказ + риск блокировки
аккаунта разработчика.

Дополнительный контекст: RuStore сам делает «легальный VPN» без доступа к заблокированным
ресурсам (<https://www.novayagazeta.ru/articles/2026/04/07/rustore-vypustit-sobstvennyi-vpn-bez-dostupa-k-zablokirovannym-v-rf-platformam-chtoby-ne-sozdavat-polzovateliam-iuridicheskikh-problem-news>),
и депутаты требовали от РКН разобраться с VPN в RuStore
(<https://habr.com/ru/news/764960/>).

### 4.3 Прямой APK / GitHub

Единственный реально доступный канал. Что нужно:
* подпись release-ключом, `minifyEnabled`, отключить `debuggable`;
* SHA-256 сертификата в README (как делает ByeByeDPI);
* дисклеймер «не VPN, трафик не шифруется и не уходит на сервер» (формулировка
  ByeDPIAndroid: «It does not encrypt traffic and does not hide your IP address»);
* лицензии третьих сторон: MIT-текст `ciadpi`, MIT `hev`, MIT `zapret` (если переиспользуем
  `.bin` fake-пакеты — они под MIT).

### 4.4 Лицензионные последствия для GitHub

| Что берём | Лицензия | Что обязаны |
|---|---|---|
| `ciadpi` (код + бинарь) | MIT | сохранить copyright + текст лицензии |
| `hev-socks5-tunnel` | MIT | то же |
| fake-TLS `.bin` из zapret | MIT | то же |
| форк `ByeDPIAndroid`/`ByeByeDPI` | GPL-3.0 | **весь наш APK → GPL-3.0 + исходники** |

Вывод: не форкаем GPL-приложения; пишем своё, линкуем MIT-библиотеки.

### 4.5 Регуляторные риски в РФ (кратко, требует юрпроверки)

* Реклама средств обхода блокировок запрещена (ч. 10.8 ст. 5 ФЗ «О рекламе»); запрет
  вступил в силу 01.09.2025 — <https://ria.ru/20250901/shtraf-2038724982.html>.
  Значит: никакой рекламы, никаких «мы обходим блокировки» в сторах/соцсетях.
* RuStore ссылается на ФЗ-149 ст. 15.8 (реестр средств обхода) — см. §4.2.
* Практика: РКН блокирует VPN-протоколы (WireGuard/OpenVPN и т.п.) — это влияет на
  «запасной путь M5» из PLAN.md (личный сервер VLESS/Shadowsocks). Точную хронологию
  блокировок я **не проверял**; для M5 нужен отдельный ресёрч.

---

## 5. Оценка работ

### 5.1 Что переиспользуем с Windows

| Артефакт | Переиспользование | Комментарий |
|---|---|---|
| `assets/strategies.json` | **структура** каталога (id/name/args/verdict/priority) | аргументы другие (см. §6) |
| Логика `IpPinService` (DoH + TCP-проба) | **прямой перенос в Kotlin** в SOCKS5-фронт | тот же алгоритм: DoH → список A → TCP 443 probe → первый живой |
| Идея автоподбора (прогон каталога, замер, запоминание) | да, целиком | на Android дешевле: перезапуск процесса вместо службы |
| Hostlist доменов | да | `--hosts` в ciadpi |
| Дизайн-система (цвета, типографика, состояния) | да | на Android — Material 3 |
| Экран ошибки/подбора | да, по мотивам | — |
| `winws`-специфичное (`--wf-raw`, WinDivert) | **нет** | — |

### 5.2 Сроки MVP (оценка, один опытный Android-разработчик)

Путь A (WebView + ProxyController + SOCKS5-фронт + ciadpi + 3–5 стратегий + автоподбор):

| Блок | Дней |
|---|---|
| Каркас: WebView, ProxyController, проверка `PROXY_OVERRIDE` | 1–2 |
| SOCKS5-сервер на Kotlin (TCP relay, remote-DNS) | 2–3 |
| DoH-резолвер + проба IP + кэш | 1–2 |
| JNI: сборка `ciadpi` под 4 ABI, запуск/стоп, парсинг логов | 2–3 |
| Каталог стратегий + автоподбор + прогресс | 2–3 |
| UX: статус, ошибки, настройки в меню YouTube, инъекция | 2–3 |
| Сборка/подпись/README/лицензии | 1 |
| **Итого** | **11–17 дней** |

Путь B (VpnService): те же блоки + патч `protect` в `hev` (2–4 дня) + per-app UX и
always-on-ловушки (1–2) + отладка вендорских прошивок (2–5) → **17–28 дней** и заметно
больше непредсказуемости.

Для сравнения, PLAN.md закладывал M2 3–5 дней на «прототип с WebView и VpnService» —
это оптимистично: только `protect`-патч и ABI-сборка съедят больше.

### 5.3 Минимальная версия Android

Рекомендация: **minSdk 26 (Android 8.0), targetSdk 36** (на ноябрь 2026 Play требует
свежий target; для прямого APK это не критично, но вендоры смотрят).

Обоснование:
* ниже 26 — старые WebView, больше вендорских багов, доля устройств мала (**точных данных
  по РФ не нашёл**, оценка);
* `ByeByeDPI` собирается с `minSdk 21` — технический пол ниже (проверено в
  `app/build.gradle.kts`), но это не значит, что стоит поддерживать;
* `androidx.webkit` и ProxyController требуют проверки фичи в рантайме, а не версии ОС.

### 5.4 Вендорские проблемы

| Вендор | Проблема | Где болит |
|---|---|---|
| Xiaomi (MIUI/HyperOS) | агрессивное убийство фоновых процессов, «автозапуск» по умолчанию выключен | только путь B (VPN/FGS). В пути A фонового сервиса нет |
| Samsung | «Спящие приложения», глубокая оптимизация батареи | путь B |
| Huawei без GMS | нет Play → WebView обновляется через AppGallery и может отставать; нет Google-аккаунта на устройстве | путь A: проверить `PROXY_OVERRIDE`; вход в Google и так недоступен |
| Android TV/BOX | нет тач-интерфейса, фокус | вне MVP |

Сводка по вендорам: <https://dontkillmyapp.com> (проверять под конкретную модель).

---

## 6. «Что не подтвердилось / противоречия»

1. **«winws на Android невозможен» — верно, но вывод «значит только VpnService» — нет.**
   `tpws` из zapret умеет `--socks` без root:
   <https://github.com/bol-van/zapret/blob/master/docs/readme.en.md> (раздел Android).
   То есть десинк без root на Android возможен и без VpnService — через SOCKS5.

2. **Каталог стратегий с Windows не переносится 1:1.** В `ciadpi` нет:
   `multisplit`, `split-seqovl`, `fooling=ts`, `fooling=badseq`, `md5sig` (на Android).
   Победившая `fake-ts-multisplit-568` **не воспроизводится**. Нужен новый прогон.

| zapret (Windows) | ciadpi (Android) | Совпадение |
|---|---|---|
| `--dpi-desync=fake` | `--fake N` | частично (только TTL-фулинг) |
| `--dpi-desync=split2` | `--split N` | частично |
| `--dpi-desync=multisplit` | несколько `--split` | частично, без seqovl |
| `--dpi-desync=multidisorder` | `--disorder` + `--split` | частично |
| `--dpi-desync-split-seqovl=N` | — | **нет** |
| `--dpi-desync-fooling=ts/badseq` | — | **нет** |
| `--dpi-desync-fake-tls=*.bin` | `--fake-data`, `--fake-sni`, `--fake-tls-mod` | есть аналог |
| `--dpi-desync-ttl` | `--ttl` | есть |
| `--dpi-desync=oob` | `--oob` / `--disoob` | есть |
| QUIC/UDP | `--udp-fake` | есть (но при SOCKS5-прокси не нужно) |
| `--hostlist` | `--hosts` | есть |
| автоподбор | `--auto=torst/ssl_err` | есть внутри движка |

3. **«Обход только внутри приложения через per-app VPN» — да, но есть ловушка:**
   при always-on + «блокировать без VPN» остальные приложения теряют сеть
   (<https://developer.android.com/develop/connectivity/vpn#always-on-vpn>).
   Нужен opt-out из always-on.

4. **Иконку ключа скрыть нельзя** без root/Xposed — официального API нет
   (<https://developer.android.com/develop/connectivity/vpn#user-experience>).

5. **Вход в аккаунт Google в WebView не заработает** — Google прямо перечисляет
   «embedded in a different application» как причину отказа
   (<https://support.google.com/accounts/answer/7675428>). Это надо принять в дизайне:
   кнопка «открыть в браузере», а не «войти».

6. **1080p в Android WebView не доказан.** На Windows — да (WebView2). На Android —
   не найдено ни официального подтверждения, ни официального опровержения. Это
   единственный по-настоящему блокирующий неизвестный факт, и он проверяется за час
   на устройстве.

7. **RuStore** в PLAN.md числился как «отдельным решением» — решение уже есть: **нельзя**
   (п. 2.12 правил).

8. **`hev-socks5-tunnel` не умеет `protect`** — в README об этом не написано, выяснилось
   грепом по исходникам. Для пути B это скрытая работа.

---

## 7. Вердикт: рекомендуемая архитектура (одной схемой)

```
┌──────────────────────────────────────────────────────────────┐
│  APK (minSdk 26, targetSdk 36, Kotlin)                       │
│                                                              │
│  ┌─────────────────────────────────────────────┐             │
│  │ WebView (m.youtube.com)                     │             │
│  │ • UA без "wv" (setUserAgentString)          │             │
│  │ • ProxyController → socks5://127.0.0.1:1080 │             │
│  └───────────────┬─────────────────────────────┘             │
│                  │ SOCKS5 (hostname, remote DNS)             │
│  ┌───────────────▼─────────────────────────────┐             │
│  │ SocksFront (Kotlin, наш код)                │             │
│  │ • DoH-резолв (2–3 провайдера, bootstrap IP) │             │
│  │ • TCP:443 probe, отбрасывание мёртвых IP    │             │
│  │ • решение: через движок / напрямую          │             │
│  │ • счётчики байт для честного замера         │             │
│  └───────────────┬─────────────────────────────┘             │
│                  │ SOCKS5 (уже с IP)                         │
│  ┌───────────────▼─────────────────────────────┐             │
│  │ ciadpi 0.1x (MIT, C, JNI, 4 ABI)            │             │
│  │ • args из каталога (split/disorder/oob/     │             │
│  │   tlsrec/fake+ttl/--auto=torst)             │             │
│  └───────────────┬─────────────────────────────┘             │
│  ┌───────────────▼─────────────────────────────┐             │
│  │ Autotune (Kotlin)                           │             │
│  │ • прогон стратегий, замер, кэш по (сеть,    │             │
│  │   оператор), watchdog, деградация           │             │
│  └─────────────────────────────────────────────┘             │
└──────────────────────────────────────────────────────────────┘
```

Ключевые решения:
* **Никакого VpnService в v1.** Требование «не затрагивать другие приложения»
  выполняется тривиально (proxy override живёт внутри процесса WebView).
* **DoH — в нашем SOCKS5-фронте**, а не в движке: `ciadpi` всё равно резолвит через
  `getaddrinfo`, а так мы контролируем резолв и можем переиспользовать логику
  `IpPinService`.
* **Каталог стратегий — новый**, под аргументы `ciadpi`; формат JSON сохраняем.
* **VpnService — только как fallback** (если `PROXY_OVERRIDE` не поддержан или YouTube
  в WebView не даст качества). Тогда — allowlist `{наш пакет}`, `hev` с патчем `protect`,
  opt-out из always-on, `setMtu(1500)`, `setMetered(false)`.

---

## 8. Риски и как их снимать

| Риск | Вероятность | Влияние | Как снимать |
|---|---|---|---|
| В WebView нет 1080p / плеер деградирует | средняя | блокер | замер в первый день (§9.1); если нет — fallback на VpnService не поможет (это тот же WebView), значит менять путь (Media3/внешний браузер) или принять 720p |
| `PROXY_OVERRIDE` не поддержан на части устройств | низкая/средняя | блокер для пути A | `WebViewFeature.isFeatureSupported` + fallback на VpnService; телеметрия «какой путь» |
| Медиа-запросы `<video>` идут мимо прокси | низкая | блокер | проверить счётчиками фронта при проигрывании (§9.2) |
| DoH-эндпоинты заблокированы/медленные в РФ | средняя | деградация старта | список провайдеров + bootstrap по IP + кэш IP + fallback на системный DNS с проверкой живости |
| Подмена DNS у оператора | средняя | ложные IP | DoH + TCP-проба (готовый алгоритм) |
| YouTube меняет плеер/DOM | высокая | ломается инъекция | страховочная шестерёнка (уже в PLAN.md), изоляция инъекции |
| Деградация стратегий у оператора | высокая | «перестало работать» | автоподбор + периодическая перепроверка + обновляемый каталог |
| `ciadpi` падает | средняя | нет видео | watchdog: процесс в JNI, рестарт, статус в UI (на Windows winws уже умирал — PLAN.md) |
| Вход в Google невозможен | **факт** | UX | не обещать вход; кнопка «открыть в браузере» |
| Юридические претензии (реклама/реестр) | средняя | блокировка канала | без рекламы, нейтральный README, GitHub-only, дисклеймер |
| RuStore/Play откажут | **факт** | канал | прямой APK + GitHub Releases |
| GPL-заражение | средняя | нельзя закрыть код | не копировать код GPL-приложений |

---

## 9. Что проверить на реальном устройстве ДО написания кода

Порядок — по убыванию «убойности».

### 9.1 (блокер) WebView + YouTube: играет ли и на каком качестве

1. Собрать пустое приложение: `WebView`, `setJavaScriptEnabled(true)`, `setMediaPlaybackRequiresUserGesture(false)`,
   `WebSettings.setUserAgentString(<Chrome mobile UA без "wv">)`, загрузить `https://m.youtube.com/watch?v=<тест>`.
2. В `WebChromeClient.onConsoleMessage` / через `evaluateJavascript` снять:
   ```js
   (() => { const v = document.querySelector('video');
     return JSON.stringify({h: v && v.videoHeight, w: v && v.videoWidth,
       q: v && v.getVideoPlaybackQuality && v.getVideoPlaybackQuality(),
       src: v && v.currentSrc}); })()
   ```
3. Widevine:
   ```js
   navigator.requestMediaKeySystemAccess('com.widevine.alpha',
     [{initDataTypes:['cenc'], videoCapabilities:[{contentType:'video/mp4;codecs="avc1.42E01E"',
       robustness:'SW_SECURE_DECODE'}]}])
     .then(a => console.log('WV OK', a.keySystem)).catch(e => console.log('WV FAIL', e.message))
   ```
4. Зафиксировать: макс. `videoHeight` в меню качества, 30 минут без дропов, поведение при блокировке SNI.

**Критерий приёмки M1:** 1080p (или 720p как минимум) стабильно 30 минут на Wi-Fi и на LTE.

### 9.2 (блокер) Работает ли SOCKS5-прокси для WebView целиком

1. Поднять на ноутбуке `ssh -D` или `ciadpi` с `--port 1080`.
2. В приложении: `ProxyController.setProxyOverride(socks5://<ip>:1080)` + `isFeatureSupported`.
3. Проверить: грузится ли `m.youtube.com`, идут ли **сегменты видео** через прокси
   (смотреть счётчик соединений/байт на прокси), нет ли обращений в обход.

Если медиа идёт мимо — путь A мёртв, сразу путь B.

### 9.3 (блокер) Десинк на мобильных операторах

Прогнать 3–5 стратегий `ciadpi` из новой (не windows) линейки на SIM МТС/Мегафон/Билайн/Теле2
и на Wi-Fi:

```
--split 1+s --disorder 3+s
--oob 1+s
--tlsrec 3+s
--fake -1 --ttl 8
--split 1+s --disorder 3+s --auto=torst
```

Замер: время до первого байта, стабильность 30 мин, 1080p.

### 9.4 DoH в РФ

Проверить доступность и скорость: `https://1.1.1.1/dns-query`, `https://dns.google/dns-query`,
`https://dns.quad9.net/dns-query`, а также DoH-эндпоинт Яндекс DNS (точный URL не проверял —
уточнить в документации Яндекса).
Зафиксировать, какие отвечают с мобильных операторов без обхода. Для недоступных — вариант
«DoH через сам движок» (соединение на IP + SNI).

### 9.5 Батарея и нагрев

30 минут 1080p: расход батареи, температура, дропы. Сравнить путь A и (если делаем) путь B.
Цифр в источниках нет — только замер.

### 9.6 Вендоры

Минимум: Xiaomi (HyperOS), Samsung (One UI), Huawei без GMS, «чистый» Android.
Проверить: `isFeatureSupported(PROXY_OVERRIDE)`, версию WebView, играет ли видео,
не убивается ли приложение в фоне (для пути A — почти неактуально).

### 9.7 IPv6

Включить IPv6 у оператора: не ломается ли резолв/плеер, не уходит ли трафик мимо прокси
(в пути B — заблокирован ли IPv6 для нашего UID).

---

## 10. Источники (сводка)

**Движки**
* ByeDPI: <https://github.com/hufrea/byedpi> · README: <https://github.com/hufrea/byedpi/blob/main/README.md> · лицензия MIT: <https://github.com/hufrea/byedpi/blob/main/LICENSE>
* ByeDPIAndroid (GPL-3.0): <https://github.com/dovecoteescapee/ByeDPIAndroid>
* ByeByeDPI (GPL-3.0, эталон интеграции): <https://github.com/romanvht/ByeByeDPI>
* hev-socks5-tunnel (MIT): <https://github.com/heiher/hev-socks5-tunnel>
* zapret (MIT) + Android/tpws: <https://github.com/bol-van/zapret/blob/master/docs/readme.en.md>
* PowerTunnel (GPL-3.0, 2023): <https://github.com/krlvm/PowerTunnel>
* GoodbyeDPI (Apache-2.0, Windows): <https://github.com/ValdikSS/GoodbyeDPI>

**Android**
* VpnService.Builder: <https://developer.android.com/reference/android/net/VpnService.Builder>
* Гайд по VPN (per-app, always-on): <https://developer.android.com/develop/connectivity/vpn>
* FGS types (systemExempted/VPN): <https://developer.android.com/develop/background-work/services/fgs/service-types>
* ProxyController: <https://developer.android.com/reference/androidx/webkit/ProxyController>
* ProxyConfig.Builder (SOCKS): <https://developer.android.com/reference/androidx/webkit/ProxyConfig.Builder>
* Chromium: SOCKS5 remote DNS, только TCP: <https://chromium.googlesource.com/chromium/src/+/main/net/docs/proxy.md>

**YouTube / лицензии**
* Google: вход во встроенных браузерах: <https://support.google.com/accounts/answer/7675428>
* yt-dlp PO Token / SABR: <https://github.com/yt-dlp/yt-dlp/wiki/PO-Token-Guide>
* NewPipeExtractor (GPL-3.0): <https://github.com/TeamNewPipe/NewPipeExtractor>

**Публикация / право**
* Google Play VpnService policy: <https://support.google.com/googleplay/android-developer/answer/12564964>
* RuStore, правила модерации п. 2.12: <https://www.rustore.ru/help/developers/publishing-and-verifying-apps/requirement-apps>
* Запрет рекламы обхода блокировок (01.09.2025): <https://ria.ru/20250901/shtraf-2038724982.html>
* RuStore и VPN: <https://habr.com/ru/news/764960/>

---

## 11. Открытые вопросы к тимлиду

1. Приемлемо ли, что **вход в Google-аккаунт не будет работать** (только «открыть в браузере»)?
   Это меняет объём UX и обещания в PRODUCT.md.
2. Если WebView даст только 720p — это провал или приемлемый минимум? (В PLAN.md приёмка
   Android — «720p/1080p».)
3. Готовы ли мы патчить MIT-библиотеку `hev` (путь B), или путь B закрыт, пока не доказан?
4. Юридическое: кто-то должен проверить ФЗ-149 ст. 15.8 и ч. 10.8 ст. 5 ФЗ «О рекламе»
   применительно к **распространению APK на GitHub** (не только к стору). Я этот вопрос
   не исследовал — это не моя компетенция.
