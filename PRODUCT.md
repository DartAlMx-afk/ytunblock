# Product

<!-- impeccable:product-schema 1 -->

## Platform

web

> Native Windows shell: WPF (`net10.0-windows`) hosting a WebView2 surface. The
> platform value is `web` because every designed surface is either web-rendered
> or follows web/desktop conventions; there is no iOS/Android target.

## Users

One owner: a person in Russia who wants to watch YouTube on a Windows desktop
without turning on a VPN. They are in the middle of watching, not administering
a proxy. Later the repository is published on GitHub, but there is still one
operator per installation.

## Product Purpose

Open YouTube and keep it open without DPI interference. YtUnblock pairs a
WebView2 browser with a `winws` (zapret) bypass, resolves and pins working IPs
through DoH, and makes the bypass controllable from the place the user already
knows: YouTube's own settings menu. Success is 1080p playback that holds for
30+ minutes and a "stop" that leaves the network the way it was.

## Positioning

The bypass lives inside the site it unblocks. Instead of a separate dashboard,
YtUnblock adds a native-looking section to YouTube settings, so the user never
leaves the video to change a strategy, refresh an IP, or turn the tunnel off.
IP pinning through `--host-resolver-rules` is what makes this work where
WebView2's own DoH flags do not.

## Operating Context

- Windows desktop, typically a single large display, dark room or evening use.
  The video is the focus; the shell must recede.
- `winws.exe` (zapret bundle) may already be running as a separate process.
  YtUnblock never touches foreign instances; a conflict is a state, not a crash.
- Administrator rights are required for a real `winws` start. The app may be
  launched unelevated; it must explain the need without a system-error voice.
- Network failure modes are real and frequent: SNI reset, router DNS
  substitution, dead IPs in DNS rotation, TLS blackholes that pass a TCP
  handshake.
- Settings are read/written at `%LOCALAPPDATA%\YtUnblock\settings.json`.

## Capabilities and Constraints

Confirmed:

- WPF shell (48 px top bar) + WebView2 with `youtube.com`.
- DoH (Cloudflare) A-record resolution, TCP reachability check, blocked-IP list,
  `MAP host ip` host-resolver rules passed to Chromium.
- `winws` lifecycle: argument build, `--dry-run`, start, 2 s liveness check,
  owned-PID stop, stdout/stderr logs, conflict detection for foreign
  `winws`/`goodbyedpi`.
- Settings injection into YouTube: an item in the settings sidebar and a
  fallback gear in the page, both opening an in-page settings sheet.
- JS ↔ C# over `chrome.webview.postMessage` / `WebMessageReceived`; the same
  `SettingsStore` remains the single writer of `settings.json`.
- Strategies are a static catalog (`assets/strategies.json`, 12 entries).
  Auto-pick ("подобрать заново") is a guided probe, not a background service.
- No changes to system DNS, hosts file, registry, services, or network adapters.
  No new NuGet packages beyond WebView2.
- DoH inside WebView2 cannot be enabled through CLI flags; IP pinning is the
  working mechanism. A DoH toggle therefore applies to IP refresh, not to
  Chromium's resolver.

Acceptance for v1 (from the brief):

- 1080p stable for 30+ minutes.
- Auto-pick completes within 8 minutes.
- "Stop" restores the network as it was.
- Settings are reachable from YouTube's settings menu.

Open / assumptions (not confirmed by the owner):

- The exact Windows build and display scaling of the owner's machine are
  unknown; the shell is designed at 100–150 % scaling.
- "Launch with Windows" is implemented with a Startup-folder shortcut because
  registry writes are out of scope.
- The tray behaviour is a setting; when off, closing the window exits.
- Version strings shown in "About" are read at runtime, not authored.

## Brand Commitments

- Voice: calm, precise, Russian, short. Name the problem and the recovery; never
  surface `Error 0x…`, stack traces, or Chromium/Edge branding.
- No alarm-red full screens. Errors are muted red and always offer a next step.
- The product is called **YtUnblock**. It does not present itself as a VPN.
- Open source: MIT for the app, LGPL notice for WinDivert.

## Evidence on Hand

- `docs/screenshot.png` — legacy state: default ComboBox, red "On" button,
  "Run as admin", and Chromium's own error page. Treated as anti-reference.
- `assets/strategies.json` — 12 real strategies (9 `OK`, 3 `NO_TRAFFIC`).
- Running `winws` bundle from `zapret-discord-youtube-1.10.4` (not stored in
  the repository: it ships inside the MSI and can be passed to
  `installer\build.ps1` with `-BundleSource`).
- No testimonials, benchmarks, or marketing claims exist and none may be
  invented.

## Product Principles

1. **The video is the product.** Chrome, status, and settings exist only to keep
   playback alive; anything that competes with the frame is removed.
2. **One place for control.** Settings live inside YouTube, styled like
   YouTube; the WPF shell is a status strip, not a dashboard.
3. **State, not alerts.** Everything is a readable state with a recovery
   action: ready, picking, no connection, needs rights.
4. **Never touch what you do not own.** Foreign bypass processes, system DNS,
   and network adapters are read-only. Stop means restore.
5. **Honest engineering surfaced calmly.** Dead IPs and conflicts are expected;
   the UI says what happened in human terms and what to do next.

## Accessibility & Inclusion

- Full keyboard reach for the shell and the in-page sheet; Esc closes the sheet.
- Contrast targets: body text ≥ 4.5:1 on `#0F0F0F` / `#212121`, large text ≥ 3:1.
- Motion respects `prefers-reduced-motion`; no autoplay of decorative motion.
- All copy is Russian; no icon-only control without an accessible name.
