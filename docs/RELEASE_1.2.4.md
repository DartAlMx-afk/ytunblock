# YtUnblock Android 1.2.4

Android-релиз 1.2.4 (versionCode 8): исправление автоматического фонового звука
при уходе в фон и выключении экрана и поддержка 32-битных Android TV
(`armeabi-v7a`). Windows-версия в этом релизе остаётся **1.2.2** — MSI-установщик
1.2.2 приложен к релизу без изменений.

Релиз на GitHub: https://github.com/DartAlMx-afk/ytunblock/releases/tag/v1.2.4
(тег `v1.2.4`, заголовок «YtUnblock Android 1.2.4 + Windows 1.2.2»,
репозиторий https://github.com/DartAlMx-afk/ytunblock).

## Что нового в Android 1.2.4

- **Надёжный автоматический фоновый звук.** При уходе в фон или выключении
  экрана преждевременная пауза WebView откладывается (`webView.onPause`
  вызывается позже, а JS-вызов выполняется до паузы); сохраняется последнее
  состояние играющего видео (если YouTube сам ставит паузу при сворачивании);
  audio focus возвращается после гонки с WebView; обрабатывается запрет запуска
  foreground-сервиса (FGS) на Android 12+.
  Проверено на эмуляторе Android 15: при Home и выключении экрана
  MediaSession находится в состоянии `PLAYING`, позиция растёт; возврат в
  приложение продолжает видео с той же позиции, нативный плеер
  останавливается. **На реальном телефоне Android 17 не проверялось** (ADB
  unauthorized) — честно считается неподтверждённым на реальном устройстве.
- **Поддержка 32-битных Android TV (`armeabi-v7a`).** Для `armeabi-v7a` собраны
  `libciadpi.so` и `libhev-socks5-tunnel.so`, TProxy/JNI-экспорты проверены;
  остальные нативные библиотеки youtubedl-android уже были. Манифест
  (`leanback`/`touchscreen` not required) и подпись v1+v2+v3 корректны, поэтому
  APK должен устанавливаться на 32-битный Android TV. **Реальный ТВ ещё не
  проверен.** Из-за добавления третьей ABI APK вырос с ~72 до ~97 МБ.
- **Подпись APK v1+v2+v3** (CERT.SF/CERT.RSA) для совместимости с V-Appstore и
  Android 12 — уже в 1.2.3/1.2.4.
- **Технические параметры:** пакет `ru.ytunblock.app`, versionName 1.2.4,
  versionCode 8, minSdk 26 (Android 8.0), targetSdk 35, ABI `arm64-v8a`,
  `armeabi-v7a`, `x86_64`.

## Ассеты релиза

| Файл | Платформа | Размер | SHA-256 |
|---|---|---:|---|
| `YtUnblock-Setup.msi` | Windows 10/11 x64 (версия 1.2.2) | 478 203 637 байт (456,1 МБ) | `1D2F4B0737C010E47811F28CCA701D8307764E56CCC68BF11434CE95B64C7E19` |
| `YtUnblock-android-1.2.4-web.apk` | Android 8.0+ / Android TV (arm64-v8a, armeabi-v7a, x86_64), версия 1.2.4, versionCode 8 | `97 307 860 байт (92,8 МиБ; 97,3 МБ)` | `788B5736F84FDB9B5373E9A3A7AAFAE80AC0FA715A1ACC4A84371D8AD33E8BAF` |
| `SHA256SUMS.txt` | контрольные суммы ассетов | — | генерируется при публикации |

Windows MSI 1.2.2: `ProductCode` `{675AC4B2-D033-508C-8C69-0FDEFE1E58FE}`,
размер 478 203 637 байт (456,1 МБ).

## Установка и обновление

- **Android:** установить `YtUnblock-android-1.2.4-web.apk` поверх установленной
  версии (1.0.0–1.2.3). Пакет `ru.ytunblock.app` и подпись те же, поэтому это
  обычное обновление: данные, настройки и скачанные файлы сохраняются.
  - Через ADB: `adb install -r android\dist\YtUnblock-android-1.2.4-web.apk`.
  - Без компьютера: скопировать APK на устройство и открыть файловым менеджером,
    разрешив установку из неизвестных источников.
  - С телефона по Wi-Fi: запустить `android\serve.ps1` и открыть показанный
    локальный адрес (`http://<IP-ПК>:8080/`); сервер также отдаёт `/update.json`
    для обновления из приложения (⚙ → «Проверить обновления»). В публичной
    сборке адрес сервера обновлений по умолчанию пустой — для локального
    обновления пересоберите APK с `WEB_UPDATE_URL`.
  - На 32-битном Android TV (`armeabi-v7a`) установка выполняется тем же APK:
    через ADB (`adb connect <ip-тв>`), с флешки или файловым менеджером. На
    реальном ТВ установка и работа ещё не проверялись.
  - Локальный сервер на ПК раздаёт 1.2.4 (`http://192.168.1.140/`):
    `/update.json` указывает на 1.2.4 (versionCode 8), `/update-windows.json` —
    на 1.2.2.
- **Windows:** если Windows-версия ещё не установлена или нужно переустановить
  1.2.2, запустить `YtUnblock-Setup.msi` (Windows 10/11 x64). Установка поверх
  старых версий 1.0.0–1.2.0 обновляет их до 1.2.2 с сохранением
  `%LOCALAPPDATA%\YtUnblock`.

## Проверка

- Версия APK: `versionName` 1.2.4, `versionCode` 8; пакет `ru.ytunblock.app`.
- Размер APK: 97 307 860 байт (92,8 МиБ; 97,3 МБ); SHA-256
  `788B5736F84FDB9B5373E9A3A7AAFAE80AC0FA715A1ACC4A84371D8AD33E8BAF`.
- ABI в APK: `arm64-v8a`, `armeabi-v7a`, `x86_64`; для `armeabi-v7a` собраны
  `libciadpi.so` и `libhev-socks5-tunnel.so`.
- Подпись: v1+v2+v3 (`META-INF/CERT.SF` и `CERT.RSA` присутствуют; проверено
  `apksigner verify`).
- minSdk 26 (Android 8.0), targetSdk 35.
- Манифест: `android.software.leanback` и `android.hardware.touchscreen` не
  обязательны (`required=false`).
- Windows MSI 1.2.2: 478 203 637 байт (456,1 МБ); SHA-256
  `1D2F4B0737C010E47811F28CCA701D8307764E56CCC68BF11434CE95B64C7E19`.
- Локальная проверка перед публикацией:
  `powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\publish-github.ps1 -CheckOnly -Tag v1.2.4 -WindowsVersion 1.2.2`
  (сверяет версии, подпись, SHA-256 APK/MSI с этим файлом и фиды).
- Проверено на эмуляторе Android 15 (x86_64): автоматический фон при Home и
  выключении экрана (MediaSession `PLAYING`, позиция растёт; возврат в
  приложение продолжает видео с той же позиции, нативный плеер
  останавливается).
- **Не проверено на реальных устройствах:** телефон Android 17 (ADB
  unauthorized) и реальный 32-битный Android TV 12 пользователя (установка и
  работа) — требуют отдельной проверки.

## Примечание про Windows 1.2.2 и фиды обновлений

- Windows-приложение остаётся на версии **1.2.2**; изменений в Windows-коде и
  установщике в этом релизе нет, MSI 1.2.2 приложен для полноты релиза.
- Обновление Windows-приложения проверяет фид `update-windows.json` (поля
  `versionName`, `msiUrl`, `sha256`, `size`, `notes`); локальный сервер отдаёт
  его по `/update-windows.json`. Для 1.2.4 Windows-версия не выпускается,
  поэтому фид `update-windows.json` продолжает указывать на 1.2.2.
- Android-приложение проверяет `update.json` (версию/`versionCode` и SHA-256
  APK); локальный сервер (`android\server\server.mjs`) формирует его
  автоматически по самому свежему APK в `android\dist` и `notes.json`.
  Публичный APK 1.2.4 можно также скачать вручную из GitHub Releases и
  установить поверх.
