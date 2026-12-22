# YtUnblock

Windows-приложение с YouTube внутри: окно на WPF и WebView2, локальный обход DPI
для личного использования. Сторонний VPN не нужен, трафик других программ не
перенаправляется.

## Что это

Приложение открывает youtube.com в собственном окне и управляет `winws.exe` из
бандла zapret через службу `YtUnblockSvc`. Браузер по умолчанию ходит через
локальный CONNECT-прокси приложения; имена резолвит прокси, а не системный DNS.
IP-адреса YouTube проверяются TCP + TLS и закрепляются как резервный режим
(`proxyMode=pin`). Настройки живут внутри самого youtube.com — отдельным пунктом
в меню настроек.

Приложение (через службу) владеет только своим процессом `winws`. Чужие `winws` и
`goodbyedpi` не останавливаются: в этом случае показывается конфликт и предложение
закрыть процесс вручную.

## Что нового в Android 1.2.4

Windows-версия остаётся **1.2.2**; обновление 1.2.4 (versionCode 8) выпущено для
**Android / Android TV** (подробности — [docs/RELEASE_1.2.4.md](docs/RELEASE_1.2.4.md)):

- надёжный автоматический фоновый звук при уходе в фон и выключении экрана:
  преждевременная пауза WebView (`webView.onPause`) откладывается, JS-вызов
  выполняется до паузы; сохраняется последнее состояние играющего видео (если
  YouTube сам ставит паузу при сворачивании); audio focus возвращается после
  гонки с WebView; обрабатывается запрет запуска FGS на Android 12+. Проверено
  на эмуляторе Android 15 (Home и выключение экрана: MediaSession `PLAYING`,
  позиция растёт; возврат в приложение продолжает видео с той же позиции,
  нативный плеер останавливается). На реальном телефоне Android 17 не проверено
  (ADB unauthorized);
- поддержка `armeabi-v7a` для 32-битных Android TV: собраны `libciadpi.so` и
  `libhev-socks5-tunnel.so`, TProxy/JNI-экспорты проверены; остальные нативные
  библиотеки youtubedl-android уже были. Манифест (`leanback`/`touchscreen` not
  required) и подпись v1+v2+v3 корректны, поэтому APK должен устанавливаться на
  32-битный Android TV. Реальный ТВ ещё не проверен. Из-за третьей ABI APK вырос
  с ~72 до ~97 МБ;
- подпись APK схемами v1+v2+v3 (CERT.SF/CERT.RSA) для V-Appstore и Android 12
  (уже в 1.2.3/1.2.4).

Предыдущий релиз Android 1.2.3 (versionCode 7) — устойчивость длительного
воспроизведения и прокси, автозагрузка «Отложенных», автоматический фон без
кнопки — описан в [docs/RELEASE_1.2.3.md](docs/RELEASE_1.2.3.md).

## Что уже работает

- окно с WebView2, статусная полоса, экран ошибки, экран подбора;
- служба `YtUnblockSvc` (SYSTEM) с watchdog и IPC через именованный канал: приложение
  управляет обходом без прав администратора;
- локальный прокси с failover по CDN-узлам: таймаут первого байта, кэш здоровья IP,
  повторная попытка на другом адресе (BUG-45/70);
- DoH-резолв и проверка IP (`IpPinService`); при выключенном обходе IP помечается
  как «TLS не проверен» и перепроверяется после запуска обхода (BUG-13);
- выбор стратегии из каталога `assets/strategies.json`, проверка аргументов
  `--dry-run`, запуск/остановка `winws`, логи;
- автоподбор: 3 замера превью на стратегию с медианой, проверка домашней страницы,
  попытка замера видеопотока через yt-dlp; профиль на сеть с checksum каталога и
  итоговой строкой аргументов (BUG-15/16/17);
- «Отложенные»: список внутри YouTube, прогресс просмотра, автоудаление после 90%
  и автоматическое скачивание новых записей;
- «Загрузки»: 360p/720p/1080p через yt-dlp, прогресс по фазам
  («видео → аудио → склейка»), лимит размера, пауза/продолжение, удаление,
  локальный офлайн-плеер;
- кнопки «Отложить»/«Скачать» на карточках YouTube (главная, поиск, рекомендации,
  плейлисты) и пункты в меню «⋮»;
- панель настроек, встроенная в меню youtube.com;
- сохранение настроек в `%LOCALAPPDATA%\YtUnblock\settings.json`;
- самодостаточный MSI 1.2.2: приложение и служба self-contained (нужный .NET 10
  внутри пакета), `ffmpeg.exe`, `yt-dlp.exe`, бандл zapret и WebView2 Evergreen
  Standalone Installer x64 входят в установщик; WebView2 Runtime ставится
  автоматически, если его нет в системе.

## Как устроено

Четыре слоя, сверху вниз:

```
окно (WPF + WebView2)  →  ядро (C#)  →  служба (SYSTEM)  →  winws (zapret)
   UI, меню YouTube       настройки,     держит процесс,     обход DPI
                          прокси, IP,    перезапуск
                          стратегии
```

- **Окно** — WPF-оболочка, WebView2 с профилем в `%LOCALAPPDATA%\YtUnblock\wv2`,
  инъекция панели настроек и кнопок в страницу.
- **Ядро** — настройки, каталог стратегий, DoH-резолв, проверка IP, локальный
  прокси (единственный на приложение), сборка аргументов, загрузки, логи.
- **Служба** — `YtUnblockSvc` работает от SYSTEM, держит `winws`, перезапускает
  его watchdog-ом и принимает команды `ping/status/start/stop` по каналу
  `\\.\pipe\YtUnblock.Svc.v1`. Приложение не запускает `winws` само.
- **winws** — процесс zapret на драйвере WinDivert, единственный, которым
  управляет приложение.

### Сеть и прокси

По умолчанию (`proxyMode=proxy`) WebView2 запускается с `--proxy-server` на
127.0.0.1 и порт приложения. Прокси сам резолвит имена, ходит по выбранным IP и
делает failover, если CDN-узел принял TCP, но молчит. `winws` в этом режиме
фильтрует только исходящие пакеты прокси (`bypassFilter=ports`, порты
40000–40099), поэтому чужие программы не затрагиваются.

Режим `proxyMode=pin` — резервный: Chromium получает `--host-resolver-rules`, а
локальный прокси остаётся для загрузок и автоподбора. DoH в этом режиме влияет
только на выбор IP при проверке; мёртвая запись `dns_over_https` в профиль
Chromium удалена — в прокси-режиме имена резолвит приложение, а в `pin` работают
правила `host-resolver-rules` (BUG-11).

### Автоподбор

1. Для каждой стратегии каталога запускается `winws` через службу.
2. Делаются 3 запроса превью и 1 запрос домашней страницы YouTube; для скорости
   берётся медиана трёх замеров (BUG-15).
3. Пробуется замерить видеопоток: сначала прямой range-запрос googlevideo, затем
   `yt-dlp -f b[height<=720] --max-filesize 3M` через тот же прокси с лимитом 3 с
   (BUG-16). Если оба способа не дали результат, `videoSpeed` в профиле
   записывается как `null`, а порядок задают число успехов и каталог.
4. Победитель оставляется запущенным. В 1.2.2 локальный прокси сбрасывает
   cooldown эндпоинтов между стратегиями, чтобы остывшие после прошлой стратегии
   узлы проверялись заново. Профиль
   `%LOCALAPPDATA%\YtUnblock\profiles\<fingerprint>.json` хранит итоговую строку
   аргументов после фильтра, шаблон, checksum каталога и результаты замеров.
   Профиль с другим checksum каталога игнорируется (BUG-17).

### Загрузки и ffmpeg

- `yt-dlp.exe` входит в установщик (`tools\yt-dlp.exe` рядом с приложением).
  Клиенты YouTube задаются явно: `--extractor-args youtube:player_client=web,tv`
  (BUG-71); если рядом или в `PATH` есть `deno`/`node`, он подключается через
  `--js-runtimes`, поэтому предупреждение о JS-рантайме не появляется. Если
  текущий rollout YouTube отвергает `web,tv`, приложение один раз повторяет
  запуск со стандартным списком клиентов, чтобы загрузка не падала.
- `ffmpeg.exe` **входит** в установщик (`tools\ffmpeg.exe` рядом с приложением и
  службой), поэтому 1080p и склейка video+audio работают сразу после установки.
  Если `ffmpeg.exe` всё же отсутствует рядом, приложение ищет его в `PATH`; статус
  виден в настройках: «ffmpeg: найден / не найден».
- С ffmpeg приложение скачивает видео и звук отдельно и склеивает в MP4, включая
  1080p. Без ffmpeg используется progressive-поток (`b[height<=H]`); если для
  выбранного качества его нет, показывается понятная ошибка «Для 1080p нужен
  ffmpeg», а не код yt-dlp (BUG-94).
- Прогресс показывается по фазам: видео, аудио, «Склеиваю…». Неизвестный ETA
  скрывается (BUG-72).
- `--max-filesize` проверяет каждый поток; после склейки размер проверяется ещё
  раз, и слишком большой автоматический файл удаляется со статусом
  `skipped_too_large` (BUG-93).
- При 502 от прокси приложение сбрасывает кулдаун мёртвых узлов и повторяет
  загрузку до двух раз (BUG-45/70/91).
- Удаление затрагивает только файлы приложения внутри
  `%LOCALAPPDATA%\YtUnblock\downloads\<videoId>`; папка удаляется, только если
  опустела (BUG-92).

### Отложенные

Кнопка «Отложить» доступна под плеером, на карточках и в меню «⋮». Записи хранятся
в `%LOCALAPPDATA%\YtUnblock\deferred.json`. При просмотре до 90% запись исчезает,
а скачанные файлы удаляются, если включена настройка «Удалять просмотренные
видео». Новые отложенные сразу ставятся в очередь автоматического скачивания
(качество и лимит размера настраиваются). Прогресс загрузки виден прямо в карточке
«Отложенных» (BUG-60/90).

## Требования

- Windows 10 или 11, x64;
- Microsoft .NET 10 **на ПК не нужен**: приложение и служба собраны self-contained,
  .NET 10 Desktop Runtime входит в MSI. Проверок и условий про .NET в установщике
  нет;
- Microsoft Edge WebView2 Runtime (проверено на 157.0.4341.60) — отдельно
  скачивать не нужно: если Runtime отсутствует, установщик ставит его сам из
  встроенного `MicrosoftEdgeWebView2RuntimeInstallerX64.exe` (WebView2 Evergreen
  Standalone Installer x64, лежит в `installer\prereq\` и кладётся в
  `%ProgramFiles%\YtUnblock\prereq\`). Если установка Runtime не удалась,
  установка MSI завершается ошибкой, а не «успехом» без WebView2;
- бандл zapret (`winws.exe`, `bin`, `lists`) — **уже входит в установщик**;
- `yt-dlp.exe` — **уже входит в установщик** (`tools\yt-dlp.exe` рядом с приложением);
- `ffmpeg.exe` — **уже входит в установщик** (`tools\ffmpeg.exe` рядом с
  приложением), 1080p и склейка video+audio работают сразу;
- права администратора — только для установки/удаления, не для работы приложения;
- .NET 10 SDK, WiX v5 и Node.js (для `node --check`) — только для сборки.

## Установка

Один файл: `installer\dist\YtUnblock-Setup.msi` (per-machine, x64, версия 1.2.2,
около 456 МБ — внутри self-contained .NET 10, `ffmpeg.exe`, `yt-dlp.exe`,
WebView2 Standalone Installer и бандл zapret).

Что делает установка:

1. Просит повышение прав один раз (UAC).
2. Копирует самодостаточные приложение и службу в `%ProgramFiles%\YtUnblock`
   (`YtUnblock.exe`, `service\YtUnblock.Service.exe`, рантайм .NET 10,
   `tools\yt-dlp.exe`, `tools\ffmpeg.exe`, `prereq\MicrosoftEdgeWebView2RuntimeInstallerX64.exe`,
   `setup\service-ca.ps1`, `setup\webview2-prereq.ps1`).
3. Если WebView2 Runtime отсутствует (проверяются ключи реестра
   `EdgeUpdate\Clients\{F3017226-...}` в обеих разрядностях и каталоги
   `EdgeWebView\Application`), тихо запускает встроенный
   `prereq\MicrosoftEdgeWebView2RuntimeInstallerX64.exe /silent /install` под
   SYSTEM, ждёт появления Runtime (до 120 с) и проверяет результат; коды 0 и 3010
   считаются успехом. Иначе установка завершается ошибкой.
4. Копирует бандл zapret в `%ProgramData%\YtUnblock\bundle` (`bin`, `lists`) и
   закрывает запись всем, кроме SYSTEM и Administrators (owner — Administrators).
5. Пишет `%ProgramData%\YtUnblock\service-settings.json`; пути `winwsPath`, `binDir`
   и `hostList` указывают в ProgramData, а exe службы — в ProgramFiles.
   Пользовательские пути из `%LOCALAPPDATA%\YtUnblock\settings.json` не используются.
6. Останавливает старую службу (если была), перенастраивает `YtUnblockSvc`
   (LocalSystem, auto), запускает её и ждёт состояние Running.
7. Создаёт ярлыки: меню «Пуск» — всегда, рабочий стол — по выбору,
   автозапуск при входе — по выбору (ярлык в папке «Автозагрузка» пользователя
   и `launchWithWindows=true` в его настройках).
8. Закрывает запущенный `YtUnblock.exe` перед заменой файлов.
9. `%LOCALAPPDATA%\YtUnblock` (настройки, профиль WebView2, логи, загрузки,
   отложенные) при установке и обновлении не трогает.

Установка без мастера (тихий режим, например для проверки):

```cmd
msiexec /i "installer\dist\YtUnblock-Setup.msi" /qn /l*v "%TEMP%\ytunblock-install.log"
```

В мастере на шаге выбора компонентов можно снять «Ярлык на рабочем столе» и
поставить «Запускать при входе в Windows». После установки автозапуск
управляется настройкой приложения.

## Удаление

Через «Параметры → Приложения → YtUnblock → Удалить» или:

```cmd
msiexec /x "installer\dist\YtUnblock-Setup.msi"
```

Удаление останавливает и удаляет службу, затем удаляет `%ProgramFiles%\YtUnblock`
(включая `tools\ffmpeg.exe` и `prereq\`) и `%ProgramData%\YtUnblock` (бандл,
`service-settings.json`, логи, остатки старой установки). Microsoft Edge WebView2
Runtime, установленный установщиком, не удаляется: это общий системный компонент.
Диалог удаления предлагает флажок «Удалить настройки пользователя»;
по умолчанию `%LOCALAPPDATA%\YtUnblock` сохраняется. Удалить настройки без мастера:

```cmd
msiexec /x "installer\dist\YtUnblock-Setup.msi" /qn REMOVEUSERDATA=1
```

Драйвер WinDivert отдельно не удаляется: он остаётся в системе и переиспользуется,
если им пользуется другой процесс. Если служба помечена на удаление, Windows может
потребовать перезагрузку.

Если удаление запущено из «Параметров» с basic UI, флажок настроек не показывается —
это известное ограничение (BUG-40), настройки в этом случае сохраняются.

## Обновление

Повторная установка MSI поверх старой версии — это major upgrade:

1. останавливается служба и закрывается приложение;
2. файлы заменяются (ProgramFiles + бандл в ProgramData);
3. служба перенастраивается на тот же путь и запускается;
4. `service-settings.json` сохраняет выбранную стратегию (обновляются только пути);
5. `%LOCALAPPDATA%\YtUnblock` не затрагивается, ярлыки пересоздаются по выбранным
   компонентам.

**Проверка обновлений в Windows-приложении.** В настройках **«О программе»** есть
поле «Источник обновлений» и кнопка **«Проверить обновления»**; тот же пункт есть в
меню иконки в трее. Приложение запрашивает `update-windows.json` (поля
`versionName`, `msiUrl`, `sha256`, `size`, `notes`), сравнивает версию, скачивает
MSI, проверяет SHA-256 и запускает `msiexec` с повышением прав. Адрес источника
можно задать в настройках или вшить при сборке:
`.\installer\build.ps1 -Version 1.2.2 -UpdateFeedUrl https://.../update-windows.json`
(пустое значение — адрес не задан; локальный сервер отдаёт фид по
`/update-windows.json`). Для локального теста на этом ПК в сборку вшит
`http://127.0.0.1:8080/update-windows.json`.

**Вход в аккаунт YouTube на Windows.** В настройках раздела «Аккаунт» выберите
браузер (Авто, Chrome, Edge, Firefox, Brave, Opera, Яндекс, Vivaldi, Chromium)
и нажмите **«Войти из браузера»** — приложение локально прочитает cookies
YouTube/Google из профиля браузера и подставит их в WebView2. При запуске, если
вход ещё не выполнен, приложение один раз предлагает войти из браузера
(отключается переключателем «Предлагать вход»). В Chrome/Edge 127+ cookies
защищены App-Bound Encryption и могут не расшифроваться — тогда используйте
Firefox или другой браузер. Данные браузера никуда не отправляются.

Версия 1.2.2 обновляет установленные 1.0.0–1.2.0 (таблица `Upgrade`:
`VersionMax=1.2.2` для старых версий) и блокирует даунгрейд
(`DowngradeErrorMessage`). Основное изменение 1.2.2 — глобальный багфикс Windows и Android (стабильность, энергопотребление, безопасность, прокси/служба, загрузки); в 1.2.1 было исправление автоподбора:
локальный прокси сбрасывает cooldown эндпоинтов между стратегиями.
`ProductCode` для 1.2.2 — `{675AC4B2-D033-508C-8C69-0FDEFE1E58FE}`; он фиксируется в `YtUnblock.wxs` и должен
быть **новым для каждой версии** (1.2.2 — `{675AC4B2-D033-508C-8C69-0FDEFE1E58FE}`,
1.2.0 — `{30840201-2F40-4D70-AA92-F38C48E9CC5D}`,
1.1.2 — `{CE104D94-3A62-4982-87F5-8ECF9E2ECA9C}`, 1.1.1 —
`{031A9E52-EACB-4FF1-AF49-305CB5A1CCDD}`); `UpgradeCode`
`{9BEAD1B7-090D-445C-B3CC-375064D2A46F}` остаётся неизменным. При сборке новой
версии поменяйте `ProductCode` в `YtUnblock.wxs` и `-Version` в `build.ps1`.

## Сборка и запуск (для разработки)

```powershell
dotnet build YtUnblock.sln -c Release
node --check src\YtUnblock.App\Web\ytunblock-inject.js

# один раз, из PowerShell с правами администратора
.\scripts\install-service.ps1

# обычный запуск (без администратора)
src\YtUnblock.App\bin\Release\net10.0-windows\YtUnblock.exe
```

Служба читает `%ProgramData%\YtUnblock\service-settings.json`. Если её нет,
приложение честно показывает, что служба недоступна, и предлагает локальный
запуск с повышением прав — старый режим сохранён как fallback.

Удаление: `.\scripts\uninstall-service.ps1` (логи остаются, `-RemoveLogs` удаляет и их).

### Сборка установщика

Нужны .NET 10 SDK и WiX v5 (v7 требует принятия OSMF EULA, поэтому проект
зафиксирован на v5):

```powershell
dotnet tool install --global wix --version 5.0.2
wix extension add -g WixToolset.UI.wixext/5.0.2
wix extension add -g WixToolset.Util.wixext/5.0.2

.\installer\build.ps1
```

Скрипт (по умолчанию `-Version 1.2.2`, ProductCode — в `YtUnblock.wxs`)
собирает самодостаточный пакет:

- `dotnet publish -c Release -r win-x64 --self-contained true -p:PublishSingleFile=false`
  для приложения и службы в `installer\payload` (в `src\...\bin` не пишет; `*.pdb`
  в payload не попадают); служба дополнительно получает дерево `runtimes\win\lib`
  под свой `deps.json`;
- копирует `ca\service-ca.ps1`, `ca\webview2-prereq.ps1` в `payload\app\setup`,
  `tools\yt-dlp.exe`, `tools\ffmpeg.exe`, `installer\prereq\MicrosoftEdgeWebView2RuntimeInstallerX64.exe`
  в `payload\app\prereq` и бандл zapret (по умолчанию из `%ProgramData%\YtUnblock\bundle`,
  `Downloads\zapret-...` или уже подготовленного `installer\payload\bundle`; можно
  передать `-BundleSource`);
- компилирует `installer\dist\YtUnblock-Setup.msi` (около 456 МБ), проверяет
  custom actions/последовательности/ProductCode/Upgrade/payload и прогоняет
  ICE-валидацию (ICE43/ICE57 подавлены: это ложные срабатывания для per-machine
  установки с ярлыками в пользовательских папках оболочки).

Проверка готового MSI без установки в систему и без UAC:

```powershell
.\installer\verify.ps1
```

Скрипт сверяет идентификатор пакета (ProductCode 1.2.2, UpgradeCode, диапазон
Upgrade), отличие ProductCode от 1.2.0/1.1.2/1.1.1, отсутствие .NET/WebView2
launch conditions и `DetectDotNetDesktop10`,
наличие `EnsureWebView2` (deferred, elevated, после `InstallFiles`) и файлов в
File table, затем делает административную установку `msiexec /a` во временную
папку и проверяет версии 1.2.2, `ffmpeg.exe`, WebView2 installer, self-contained
рантайм и хеши.

## Данные приложения

```
%LOCALAPPDATA%\YtUnblock\
  settings.json             настройки
  deferred.json             очередь «Отложенных»
  downloads.json            индекс загрузок
  downloads\<videoId>\      mp4, .part и .log по качествам
  profiles\<fingerprint>.json  профили автоподбора
  wv2\                      профиль WebView2
  logs\                     журналы приложения
```

## Зависимости и лицензии

В установщик 1.2.2 входят сторонние компоненты (тексты лицензий — `LICENSE` и `THIRD_PARTY_NOTICES.txt` в корне и в `[INSTALLDIR]\licenses`); бинарники для сборки лежат в
`tools\` (`yt-dlp.exe`, `ffmpeg.exe`), `installer\prereq\`
(`MicrosoftEdgeWebView2RuntimeInstallerX64.exe`) и `installer\payload\bundle`
(бандл zapret). В git-репозиторий эти бинарники не входят (см. «Публикация и
релизы (GitHub)»); готовый MSI уже содержит их внутри.

| Компонент | Назначение | Лицензия |
|---|---|---|
| [zapret](https://github.com/bol-van/zapret) | `winws.exe`, движок обхода | MIT |
| [WinDivert](https://github.com/basil00/WinDivert) | драйвер перехвата пакетов | LGPLv3 |
| Flowseal bundle | готовая сборка zapret с `bin` и `lists` | MIT |
| [yt-dlp](https://github.com/yt-dlp/yt-dlp) | скачивание видео для офлайна (входит в MSI) | Unlicense |
| [ffmpeg](https://ffmpeg.org/) | склейка видео и звука, 1080p (входит в MSI) | LGPL/GPL |
| Microsoft .NET 10 Runtime | self-contained рантайм приложения и службы (внутри MSI) | MIT |
| Microsoft Edge WebView2 Runtime | встроенный браузер; Evergreen Standalone Installer x64 в MSI | проприетарная, распространяется Microsoft |
| Microsoft.Web.WebView2 | SDK для WPF-окна | проприетарная, распространяется Microsoft |

Бинарники принадлежат их авторам и распространяются на условиях их лицензий.
Служба только запускает `winws` с аргументами выбранной стратегии.

Полные тексты лицензий проекта и сторонних компонентов: `LICENSE` (MIT) и `THIRD_PARTY_NOTICES.txt` (в репозитории, в MSI и в APK).

## Дисклеймер

Инструмент предназначен для личного доступа к контенту на своём устройстве.
Он не является средством обхода блокировок для распространения, не обещает
анонимности и не заменяет VPN. Используя приложение, соблюдайте условия
сервисов, к которым обращаетесь, и законодательство своей страны.

## Структура репозитория

```
YtUnblock.sln                    решение
assets/strategies.json           каталог стратегий (12 записей)
src/YtUnblock.App/               приложение
  MainWindow.xaml(.cs)           окно, статус, экраны, автоподбор
  Models/                        настройки, стратегия, загрузка, шаг подбора
  Services/                      прокси, DoH/IP, IPC, winws, загрузки, логи
    DownloadService.cs           yt-dlp, фазы, лимиты, удаление
    AutotuneService.cs           замеры, медиана, профиль
  Web/ytunblock-inject.js        панель, карточки и «Отложенные» внутри youtube.com
src/YtUnblock.Service/           служба SYSTEM: winws, watchdog, IPC
scripts/install-service.ps1      установка службы
scripts/uninstall-service.ps1    удаление службы
installer/                       исходники установщика
  YtUnblock.wxs                  MSI: файлы, ярлыки, кастомные действия, UI
  build.ps1                      self-contained publish + ffmpeg/WebView2/бандл + сборка и ICE-валидация
  verify.ps1                     проверка MSI и административная установка msiexec /a
  ca/service-ca.ps1              служба, ACL, service-settings, удаление
  ca/webview2-prereq.ps1         установка WebView2 Runtime из бандла, если его нет
  ca/close-app.ps1               мягкое закрытие приложения
  prereq/                        WebView2 Evergreen Standalone Installer x64 (в git не входит)
  payload/                       staging-папка сборки (создаётся build.ps1; в git не входит)
  dist/YtUnblock-Setup.msi       готовый установщик 1.2.2 (в git не входит; лежит в GitHub Releases)
docs/                            планы, идеи, исследования, скриншоты
scripts/publish-github.ps1       публикация репозитория и релиза на GitHub (gh CLI)
tools/screenshot.ps1             снимок окна для проверки интерфейса
tools/yt-dlp.exe                 загрузчик видео (в git не входит; входит в MSI, для сборки положите сюда)
tools/ffmpeg.exe                 склейка видео и звука (в git не входит; входит в MSI, для сборки положите сюда)
android/                         Android-версия 1.2.4 (web-оболочка), см. android/README.md
```

## Логи

- `%LOCALAPPDATA%\YtUnblock\logs\app-<дата>.log`
- `%LOCALAPPDATA%\YtUnblock\logs\winws-<дата>.log` — stdout и stderr `winws` в локальном режиме
- `%ProgramData%\YtUnblock\logs\service-<дата>.log` — служба, watchdog, IPC
- `%ProgramData%\YtUnblock\logs\winws-<дата>.log` — stdout и stderr `winws` под службой
- `%LOCALAPPDATA%\YtUnblock\downloads\<videoId>\<quality>.log` — лог каждой попытки yt-dlp

## Документы

- [docs/BUGS.md](docs/BUGS.md) — найденные дефекты и статусы.
- [docs/PLAN.md](docs/PLAN.md) — план Windows- и Android-версий, приёмка, риски.
- [docs/ROADMAP.md](docs/ROADMAP.md) — порядок работ по блокам и проверки.
- [docs/IDEAS.md](docs/IDEAS.md) — бэклог.
- [docs/research/android-m1.md](docs/research/android-m1.md) — исследование Android-версии.
- [docs/RELEASE_1.2.4.md](docs/RELEASE_1.2.4.md) — описание релиза Android 1.2.4 и контрольные суммы ассетов.
- [docs/RELEASE_1.2.3.md](docs/RELEASE_1.2.3.md) — описание релиза Android 1.2.3 и контрольные суммы ассетов (история).
- [docs/RELEASE_1.2.2.md](docs/RELEASE_1.2.2.md) — описание релиза 1.2.2 и контрольные суммы ассетов.
- [android/README.md](android/README.md) — Android-версия 1.2.4 (web-оболочка), сборка и установка.

## Публикация и релизы (GitHub)

Публичный репозиторий `ytunblock` содержит только исходники и документацию.
Готовые сборки и бинарные зависимости распространяются через GitHub Releases и
в git не входят:

| Ассет релиза | Размер | SHA-256 | Откуда берётся |
|---|---:|---|---|
| `YtUnblock-Setup.msi` (Windows 1.2.2) | 456,1 МБ (478 203 637 байт) | `1D2F4B0737C010E47811F28CCA701D8307764E56CCC68BF11434CE95B64C7E19` | `installer\build.ps1` → `installer\dist\YtUnblock-Setup.msi` |
| `YtUnblock-android-1.2.4-web.apk` (Android 1.2.4, versionCode 8) | `97 307 860 байт (92,8 МиБ; 97,3 МБ)` | `788B5736F84FDB9B5373E9A3A7AAFAE80AC0FA715A1ACC4A84371D8AD33E8BAF` | `android\YtUnblock\gradlew.bat :app:assembleWebRelease` → `android\dist\` |
| `SHA256SUMS.txt` | — | — | генерируется `scripts\publish-github.ps1` |

Публикация (после входа в GitHub CLI командой `gh auth login`):

```powershell
gh auth login
powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\publish-github.ps1
```

Скрипт создаёт репозиторий (если remote `origin` ещё не настроен), отправляет
ветку `main`, создаёт GitHub Release с тегом `v1.2.4` и заголовком
«YtUnblock Android 1.2.4 + Windows 1.2.2» (`scripts\publish-github.ps1
-CheckOnly -Tag v1.2.4 -WindowsVersion 1.2.2`), загружает MSI, APK и
`SHA256SUMS.txt` и печатает ссылку на релиз. Описание релиза Android 1.2.4 —
`docs/RELEASE_1.2.4.md` (Windows 1.2.2 — `docs/RELEASE_1.2.2.md`; прошлые
релизы — `docs/RELEASE_1.2.3.md` и др.). Готовый релиз:
https://github.com/DartAlMx-afk/ytunblock/releases/tag/v1.2.4. Параметры:
`-RepoName`, `-Visibility`, `-Tag`, `-WindowsVersion`.

Для сборки установщика вне репозитория (в git не входят): `tools\yt-dlp.exe`,
`tools\ffmpeg.exe`, `installer\prereq\MicrosoftEdgeWebView2RuntimeInstallerX64.exe`
(WebView2 Evergreen Standalone Installer x64) и бандл zapret
(`-BundleSource` или `%ProgramData%\YtUnblock\bundle`). Готовый MSI уже содержит
их внутри.
