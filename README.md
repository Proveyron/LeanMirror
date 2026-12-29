# LeanMirror 3.0.2 — one universal APK for TV and phone

**LeanMirror mirrors your Android phone's screen and audio to an Android TV box over your local
Wi-Fi — low-latency 1080p60, no Miracast, no dongle and no internet connection required for
streaming.** One APK runs on both ends: on the TV box it keeps an always-on receiver in the
background, and on the phone it captures the screen and audio and lets the TV remote, air mouse or
keyboard control the phone.

## Download & quick start (new users)

**Requirements:** Android 9 (API 28) or newer on both the TV box and the phone, and both devices on
the same Wi-Fi/LAN (or on the phone's own 5G hotspot — see
[5G router mode](#phone-5g-router-mode-hotspot--lan-streaming)). Tested on an H96 Max X3 TV box
(Android 9) and a POCO phone (Android 17).

1. Download **`LeanMirror-3.0.2-universal.apk`** from the
   [latest release](https://github.com/Proveyron/LeanMirror/releases/latest) or the
   [Android Hub](https://proveyron.vercel.app/) (also in `dist\`).
2. Install the **same APK on the TV box** (allow "install unknown apps" for your file manager or
   browser if asked) and open LeanMirror once. The receiver service then stays running in the
   background and also starts on boot and after updates.
3. Install the APK on the **phone** and connect both devices to the same Wi-Fi.
4. Open **LeanMirror** on the phone → **Transmitir** tab → pick the TV (or type its IP) → tap
   **Iniciar espelhamento** and accept Android's screen-capture prompt.
5. The TV opens the **Receber** screen automatically. Rotate the phone freely: portrait is always
   shown whole, landscape fills the TV (Fill 16:9) or fits with bars.

While casting, the TV remote, air mouse or keyboard controls the phone: D-pad or pointer moves the
cursor, OK/left click taps or confirms, hold OK/left click while moving drags, Back/Home/volume/media
keys work, and printable keys type into the focused field. See
[Remote control details](#mousekeyboard-style-remote-while-casting-tv-tab-streaming).

**What you get**

- Low-latency **1080p60** H.264 mirroring over Wi-Fi, VBR bitrate 8–50 Mbps.
- **Movie mode** (default): audio-clock-synced playback for videos; **Game mode**: lowest
  glass-to-glass latency.
- **Audio on the TV** (48 kHz stereo). The phone speaker is muted while casting (both capture paths
  are pre-volume, so TV loudness stays full); the phone's media volume steps are never changed —
  change them freely while casting.
- **TV remote / air-mouse / keyboard control**: taps, click-and-drag and QWERTY text input.
- **Always-on TV receiver**: starts on boot/update and opens automatically when the phone connects.
- **5G router mode**: share the phone's 5G as a hotspot and stream over that same network.
- **Quick Settings tile** on the phone to start casting without opening the app.
- **In-app OTA updates** from GitHub Releases (automatic check on launch + manual
  "Check for updates" button, SHA-256 / package / version / signature verification).
- English and Português (Brasil) UI, no ads and no telemetry/logging.

**Optional phone extras (one-time ADB setup):** the TV-only audio (muted phone speaker), remote
control (accessibility service) and 5G router mode use a small helper/grants installed over ADB with
Wireless debugging. With the phone connected over ADB, run from the repository root:

```bat
scripts\setup-phone.bat <PHONE_SERIAL>        :: install APK + permissions + accessibility + helper daemon
scripts\phone-audio-helper.bat <PHONE_SERIAL> :: helper daemon only (re-run after phone reboot)
```

The release also attaches `LeanMirrorAudioHelper.jar` (also in `dist\`) and
`setup-phone.bat` pushes it automatically. Without the helper the app still mirrors audio through
Android's `AudioPlaybackCapture` fallback and mutes the phone speaker itself (app-level media mute
flag; volume steps untouched; apps that block capture stay silent). Remote control requires the
accessibility service. TV-side 5G router mode needs the two location permissions listed in
[Phone 5G router mode](#phone-5g-router-mode-hotspot--lan-streaming).

## What's in the app

The **same APK** (`dist\LeanMirror-3.0.2-universal.apk`, package `com.leanhome.mirror`) is installed on
the H96 Max X3 TV box and on the POCO phone. Inside the app, functions are split into two tabs:

- **Receber / Receive tab** (receiver, active by default on the TV box): shows the mirrored
  stream, decoded through GLES (GPU crop/fit/stretch because the Amlogic video plane ignores
  SurfaceView crop) with 48 kHz stereo PCM audio. While idle it is a minimal waiting screen.
- **Transmitir / Cast tab**: ALL options live here. On the phone (active by default): compact
  card UI - status banner, TV picker + refresh + manual IP, cast mode (whole phone or one app),
  bitrate slider (8 / 12 / 16 / 20 / 24 / 30 / 40 / 50 Mbps), Game mode switch (OFF = Movie mode,
  the default), screen scaling (Preencher / Ajustar / Esticar), Start button and the 5G router
  card (en + pt-BR). On the TV: the receiver screen scaling selector and how receiving works.

The TV receiver engine runs permanently in a foreground service (`ReceiverService`, started at
boot, after app updates and whenever the app is opened), so the TV app does not need to be open.
When a phone connects, the service starts receiving headless and brings the mirror Activity to
the front automatically. On the TV the tabs are floating chips at the top center (UP focuses
them, LEFT/RIGHT selects, OK opens, DOWN/BACK returns); they hide while casting.

The old TV-only app (`..\LeanCast`, `com.leanhome.cast`) is retired;
LeanHome 1.2 launches `com.leanhome.mirror` for its LeanMirror tile.

## In-app updates (OTA)

LeanMirror checks the public releases-only repository `Proveyron/universal-eq-releases` for
releases tagged `leanmirror-v<versionCode>` — the same contract used by RTA 31, Universal EQ,
Quieto and QR Studio.

- Silent check on launch (skipped while a cast is active), plus a **Check for updates** button in
  the phone **Transmitir** tab and in the TV **Transmitir** tab.
- Each release carries `LeanMirror-<versionName>-universal.apk` and `update.json`
  (`package`, `versionCode`, `versionName`, `apk`, `sha256`, `notes`).
- The app downloads anonymously (no token is compiled in), verifies SHA-256, package name,
  `versionCode` and signing certificate, then opens Android's PackageInstaller confirmation.
- **Not now** remembers the dismissed version; a newer version prompts again.
- OTA works only when the installed APK and the update APK are signed by the same key (this repo's
  release key). Builds up to 3.0 had no updater, so 3.0 users install 3.0.1 (or newer) once manually.

## Capture sizes and scaling

- Phone real display: 1268x2756 (portrait) / 2756x1268 (landscape), 520 dpi.
- Landscape capture: **2344x1080** (full 20:9 at 1080 px height, 443 dpi). TV "Fill 16:9" crops
  212 px per side and shows the native **1920x1080** center 1:1 (the old 1920x880 capture only had
  1564x880 for the crop and upscaled it 1.227x). "Fit" shows the whole 2344x1080 (~98 px bars);
  "Stretch" fills 1920x1080.
- Portrait capture: **880x1920**. Fill 16:9 and Stretch are landscape-only; portrait video is
  always shown whole (fit: 495x1080 centered, 712 px side bars).
- TV output: 1920x1080 @60 Hz, 320 dpi.

## Quality / latency (v3.0)

- **Bitrate slider**: fixed steps 8, 12, 16, 20, 24 (default), 30, 40, 50 Mbps. Always VBR.
- **Movie mode (default; Game mode switch OFF)** — smooth big updates, perfect A/V sync, low lag:
  - TV audio: **same low-latency audio path as Game mode** (45 ms HAL-minimum AudioTrack buffer,
    10 ms prebuffer, 45 ms burst queue, low-latency performance mode); movie smoothness comes from
    the video sync hold, VBR peaks and the phone writer queue, not from a deeper audio buffer.
    Video is locked to the audio playout clock (HAL timestamps) so A/V sync is preserved.
  - TV video: encoded frames wait in a 48-frame queue and are fed to the decoder 32 ms before
    their audio-clock due time (keeps the small decoder output pool free); on backlog the decoder
    resynchronizes at the next key-frame (never drops an isolated P-frame).
  - Phone encoder: VBR with peak allowed up to 1.75x the average (capped 64 Mbps) via
    `max-bitrate`, 2 s GOP, 1 MB async writer queue, 512 KB TCP send buffer; TV receive buffer
    128 KB. Big key-frames / scene changes no longer block the encoder callback.
- **Game mode (low latency)** — tuned for the lowest glass-to-glass lag:
  - Phone pacer: draws every captured frame immediately as it arrives (no 60 fps deadline
    wait; frames only skipped above ~83 fps, e.g. 120 Hz UI bursts), `eglSwapInterval(0)` on the
    encoder surface.
  - Phone encoder: 1 s GOP, **512 KB** writer queue and **256 KB** TCP send buffer so key-frame
    bursts never stall the encoder callback; Wi-Fi low-latency lock (`WIFI_MODE_FULL_LOW_LATENCY`)
    held while casting.
  - TV video: frames are released to the GL renderer straight from the decoder callback (no
    scheduler hop), no audio-sync hold; 36-frame startup slack keeps the opening key-frame while
    the decoder warms up (~0.4 s). GL frame messages are coalesced (one pending draw, always the
    newest frame), `eglSwapInterval(0)` (GL never blocks on vsync; SF composites at vsync), and a
    high-performance Wi-Fi lock is held while streaming.
  - TV audio: 45 ms HAL-minimum AudioTrack buffer, 10 ms prebuffer, **app-side queue capped at
    ~60 ms in game mode** (oldest 5 ms chunks shed immediately on backlog / drift so audio stays
    in step with the low-latency video while absorbing network jitter), low-latency performance
    mode.
- Fixed floor: the phone's internal capture path (r_submix loopback through the helper, or
  AudioPlaybackCapture) adds ~80 ms before a chunk reaches the app; that is intrinsic to Android's
  remote-submix HAL and is the same in both modes.

## Audio jitter buffer, anti-stutter and memory

- Both modes use the low-latency audio path: 45 ms HAL-minimum AudioTrack buffer, 10 ms prebuffer,
  45 ms hard minimum. Around it sits an app-side jitter queue up to 300 ms that absorbs Wi-Fi
  hiccups, encoder swaps and the phone helper's capture bursts without dropping audio.
- Stale pre-roll (the helper's ~80 ms capture backlog in the first burst) is trimmed at playback
  start so sessions start at low latency.
- Backlog above 40 ms is shed instantly whenever the oldest chunk is digital silence (inaudible);
  a leftover backlog above 120 ms is drained slowly (one 5 ms splice every 1.5 s) until it is back
  under 70 ms.
- Audio clock anchor corrections glide (proportional, capped ~125 ms/s) instead of jumping; a hard
  re-anchor only happens on real discontinuities (> 250 ms), so video pacing follows audio without
  visible stutter.
- Movie mode feeds big frames to the decoder earlier (~12 ms per 50 KB, up to +60 ms) so large
  key-frames / scene changes are always decoded before their scheduled due time.
- Memory: encoded video payloads are pooled on both the TV and the phone (a 60 fps stream no longer
  allocates ~3 MB/s of byte[] garbage), audio chunks are pooled with a fixed PTS-mapping ring (no
  per-chunk allocations), and codec dispatch uses pooled Messages.
- Session teardown: decoder released on every disconnect, control executor shut down, socket/thread
  joins with timeouts; the phone has no overlay window at all (nothing is drawn over the phone
  screen).

## Rotation handling (phone -> TV)

- Phone: MediaProjection scales the captured content uniformly to fit and centers it inside the
  VirtualDisplay/surface. Resizing and re-surfacing a mirrored VirtualDisplay on rotation proved
  unreliable on HyperOS/MIUI (SurfaceFlinger sometimes kept composing with the previous display
  size's letterbox projection: the picture shrank to ~46% and slid into a corner - bottom-left in
  landscape, top-right in portrait - until another rotation won the race; deferring the resize
  after the rotation animation did not help).
- Fixed VirtualDisplay (API 32+): the VirtualDisplay is created ONCE at 2352x1920 (big enough for
  both orientations at ~target resolution) and is never resized or re-surfaced. On rotation
  VideoEncoder.onCapturedContentResize only recomputes the active crop rectangle inside that
  fixed buffer (portrait 1268x2756 -> 883x1920 centered; landscape 2756x1268 -> 2352x1082
  centered, with a 3 px inset against rounding), recreates the H.264 encoder (880x1920 or
  2344x1080) and rebinds GlPacer to the new encoder input surface with the new crop. GlPacer
  keeps ONE SurfaceTexture/Surface attached to the VirtualDisplay for the whole session
  (bindEncoder swaps only the EGL window surface, destination size and the uCrop shader
  uniform); frames keep draining while the encoder swap happens. If a swap fails the previous
  binding is restored. Legacy API < 32 keeps the old resize path.
- TV: MirrorGlRenderer.recreateInputSurface(w, h) creates a fresh SurfaceTexture + Surface
  (sized to the new video config) on the GL thread; MirrorVideoRenderer.handleConfig releases
  the old decoder, asks the listener for that fresh Surface (onVideoConfig) and only then
  creates the new decoder (avoids stale crop/transform geometry on the Amlogic OMX decoder).

## Phone 5G router mode (hotspot + LAN streaming)

The phone can share its 5G internet as a Wi-Fi hotspot AND stream the screen to the box over
that same hotspot LAN, without any home router:

- **Helper hotspot control (`HotspotHelper.java`, control port 127.0.0.1:47991):** line protocol
  `PING`, `HOTSPOT STATUS`, `HOTSPOT ON [timeoutSec]`, `HOTSPOT KEEPALIVE [timeoutSec]`,
  `HOTSPOT OFF`. The helper runs as uid 2000 (`com.android.shell`) which holds
  `TETHER_PRIVILEGED`; it builds its own `TetheringManager(ctx, () -> ServiceManager.getService(
  "tethering"))` with the shell-attributed `ContextWrapper` (the cached system service reports
  package "android" and is rejected with `TETHER_ERROR_NO_CHANGE_TETHERING_PERMISSION`), calls
  `startTethering(0, ...)` / `stopTethering(0)` and reads SSID/passphrase from
  `WifiManager.getSoftApConfiguration()` (also available while the hotspot is OFF) and the AP
  interface/IP from `getTetheredIfaces()`. `timeoutSec > 0` arms an auto-off watchdog renewed by
  KEEPALIVE.
- **Phone Cast tab -> "Roteador 5G" card (`HotspotClient.java`):** turning the switch on reads the
  saved SSID/passphrase, sends `GET http://<tv>:8080/wifi?ssid=..&pass=..&timeout=90` to every
  known TV over the current network (TV retries until the hotspot appears), then calls
  `HOTSPOT ON 900` and renews with KEEPALIVE every 4 min while the switch is on. Turning it off
  sends `GET /wifi?home=1` to the TVs while the hotspot is still up, then `HOTSPOT OFF`. The card
  shows the hotspot SSID/password and helper state; without the helper it shows an amber notice.
- **TV Wi-Fi switcher (`TvWifi.java`, HTTP endpoints on port 8080):** `/wifi?ssid=..&pass=..`
  saves the current TV network as home (`wifi_home_ssid`/`wifi_home_netid`), adds/updates the
  hotspot `WifiConfiguration` (WPA2), calls `enableNetwork(netId, true)` + `reconnect()` and
  retries every 1.5 s until the hotspot SSID is connected or the timeout expires (then reverts).
  `/wifi?home=1`, or the hotspot disappearing for 3 x 10 s checks (receiver `wifiMonitor`),
  re-enables the saved home network. Android 9 still allows legacy `WifiManager` add/enable for
  apps with `CHANGE_WIFI_STATE`; `ACCESS_FINE_LOCATION`/`ACCESS_COARSE_LOCATION` are granted on
  the TV via ADB for SSID/configured-network reads.
- **Discovery over any LAN (`MainActivity.discoverOnce`):** one `DatagramSocket` bound to each
  local IPv4 interface (home Wi-Fi `wlan0`, hotspot `ap0`, ...) sends the DISCOVER broadcast to
  that interface's subnet broadcast, so replies arrive even when the default network is
  5G/cellular. TVs not seen for 9 s are pruned from the picker, and when the TV moves from home
  Wi-Fi to the hotspot the new IP is auto-selected.
- **Stream socket binding (`MirrorService.localAddressFor`):** the video/audio TCP sockets bind
  to the local IPv4 address of the interface whose subnet contains the TV, so the stream goes
  out `ap0` (or `wlan0`) instead of the default 5G route.
- Verified end to end on the devices: TV switched itself to the phone hotspot, bound discovery
  on `ap0` got the TV reply, HTTP/TCP to the TV over the hotspot worked, `/wifi?home=1`
  returned the TV to the home Wi-Fi and TV ADB came back.

## Always-on TV receiver (background service)

- `ReceiverService` (TV only; no-op on phones via `ensureStarted` / `isTvDevice`) is a foreground
  service (`FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK`, low-importance notification) that owns
  `MirrorServer`, `MirrorGlRenderer`, the decoder/audio players, discovery, TCP acceptors, the
  port-8080 HTTP server and a `TvWifi` switcher for the phone-hotspot mode. Started at `BOOT_COMPLETED`, on `MY_PACKAGE_REPLACED` (so `adb install
  -r` restarts it automatically) and from the Activity. `START_STICKY`.
- Rendering is headless until an Activity attaches a SurfaceView: GL drains frames into the
  SurfaceTexture on a 1 px pbuffer. When the phone handshake completes, the service starts
  `MainActivity` with `EXTRA_SHOW_RECEIVER` (auto-opening the Receber tab); the Activity only
  hosts the SurfaceView, waiting overlay, toast, remote/air-mouse/key input and the Transmitir
  scale selector. On `onStop` (HOME/background) it detaches the output surface and, if a cast is
  running, calls `disconnectClient()` so the phone session ends; the service keeps listening.
- Scaling state lives in `ReceiverService` (`mirror_scale_v3`, `scaleX/Y`): Fill/Fit/Stretch and
  portrait-always-Fit logic, recomputed on output/view size and video size changes. The phone
  sends its selected scale mode in the video handshake reserved short (`0x8000 | mode`,
  `VIDEO_FLAG_SET_SCALE`); while casting, changing the selector on the phone calls
  `GET http://<tv>:8080/scale?m=N`. The TV side scales from its own Transmitir tab.
- `MirrorOverlayView` is now a minimal waiting screen (brand + IP pill, pulsing dot, waiting
  title/hint, tiny footer); the steps/scaling/status cards were removed.

## Mouse/keyboard-style remote while casting (TV tab, streaming)

All remote keys are handled in `dispatchKeyEvent` before any view/focus logic, so every remote
works while casting. The app draws no cursor of its own: the TV box's system mouse pointer shows
the air-mouse position, and the phone keeps only an invisible normalized cursor (no overlay
window, no `SYSTEM_ALERT_WINDOW` permission). Air-mouse/mouse pointer hover maps the TV pointer
position through the video quad to the phone cursor; left click = tap (on release, if not moved),
**left click held + move = click-and-drag**, right click = phone Back. On this remote OK/Enter is a
key (DPAD_CENTER), so **holding OK/Enter while moving the pointer also drags** and a quick press is
the smart confirm (IME Enter whenever an editable text field is focused, otherwise a tap).
D-pad = cursor step (1/16 width, 1/12 height), BACK/ESC/BUTTON_B = phone Back, MENU = cycle scaling,
VOLUME = TV box volume (toast), media keys = play/pause/next/prev. **QWERTY keyboard:** printable
keys are forwarded as text (`getUnicodeChar` with Shift/meta; Ctrl/Meta shortcuts skipped), DEL =
backspace, ENTER/NUMPAD_ENTER = confirm, SPACE and punctuation are typed into the focused field via
`ACTION_SET_TEXT` with selection at the end (IME `ACTION_IME_ENTER` for Enter). Phone-side drag is a
chain of `dispatchGesture` strokes using `StrokeDescription.continueStroke` (24 ms segments, touch
stays down until the final `willContinue=false` stroke); taps wait for an active drag to finish.
Protocol: 1 move, 2 tap(u,v), 9 pointer(dx,dy), 10 drag start(u,v), 11 drag move(u,v), 12 drag
end(u,v), 13 confirm(u,v). HOME/POWER always pass through (HOME returns to LeanHome and ends the
cast). HOME/POWER always pass through (HOME returns to LeanHome and ends the cast).
Scaling (persisted `mirror_scale_v3`, default Fill 16:9): **Preencher 16:9 (cortar tarjas)** –
landscape sources cover the TV and crop side bars, portrait sources stay whole; **Ajustar** – whole
phone with bars; **Esticar altura** – full-screen stretch. OK cycles while idle, MENU while
casting.

## Audio only on the TV (phone speaker muted)

`audio-helper/` -> `dist\LeanMirrorAudioHelper.jar`: an `app_process` daemon started over ADB as the
shell user (uid 2000). While a LeanMirror client is connected (localhost 47990) it registers a
loopback-only AudioPolicy (`ROUTE_FLAG_LOOP_BACK`, usages MEDIA/GAME/UNKNOWN), so matched audio is
routed only to the capture and not to the phone speaker. The loopback mix taps the players'
PCM before stream volume is applied, so the captured level is always full.

**Phone speaker mute guard:** on every cast (helper or `AudioPlaybackCapture` fallback) the app
mutes the phone's `STREAM_MUSIC` using `ADJUST_MUTE` — a separate mute flag, never a volume write.
The volume steps the user set are preserved; changing phone volume while casting has no effect on
TV audio, and a `VOLUME_CHANGED` receiver re-mutes the phone if the user unmutes it mid-cast. On
stop/disconnect the original mute state is restored (stale mutes from killed sessions are cleared
on the next service start). This guarantees phone silence on OEMs where the loopback policy alone
doesn't silence the speaker (e.g. Galaxy S24 Ultra) and when the helper daemon is unavailable.
No client -> no policy -> normal phone audio. Without the helper the app falls back to
`AudioPlaybackCapture` (pre-volume, so TV audio stays full; the mute guard keeps the phone silent).

Scripts (run from the repository root):

```bat
scripts\setup-phone.bat PHONE_SERIAL      :: install APK, grants, accessibility, screen timeout, helper daemon
scripts\phone-audio-helper.bat PHONE_SERIAL  :: start/update the helper daemon (re-run after phone reboot)
scripts\build-audio-helper.bat            :: compile + d8 -> dist\LeanMirrorAudioHelper.jar
gradlew.bat assembleRelease               :: -> dist\LeanMirror-3.0.2-universal.apk
```

Phone ADB grants (persist across `install -r`): `WRITE_SECURE_SETTINGS`, `PROJECT_MEDIA`
appops, accessibility service
`com.leanhome.mirror/com.leanhome.mirror.ControlAccessibilityService`, `screen_off_timeout` 30000.
No overlay permission is needed. The helper daemon (`scripts\phone-audio-helper.bat`) also
provides the hotspot control port for the 5G router switch.

TV ADB grants: `adb shell pm grant com.leanhome.mirror android.permission.ACCESS_FINE_LOCATION`
and `ACCESS_COARSE_LOCATION` (needed by `TvWifi` to join/leave the phone hotspot).

## Source map

| File | Role |
| --- | --- |
| `MainActivity.java` | Universal activity: Receber/Transmitir tabs, TV view host + remote/air-mouse/key/scale UI, phone cast UI (TV picker, bitrate, game mode, scaling, discovery, projection) |
| `ReceiverService.java` + `BootReceiver.java` | Always-on TV receiver engine (foreground service: server + GL + scaling + Wi-Fi switcher) and boot/update starter |
| `HotspotClient.java` | Phone app client for the helper hotspot control port (127.0.0.1:47991) |
| `TvWifi.java` | TV-side Wi-Fi switcher: join phone hotspot on `/wifi`, return home on `/wifi?home=1` or hotspot loss |
| `MirrorService.java` | Phone FGS: MediaProjection, sockets, control loop, wake lock/timeout |
| `OtaUpdater.java` + `UpdateInstallReceiver.java` | GitHub-release OTA: tag lookup, manifest parsing, SHA-256 / package / version / signature checks, PackageInstaller session |
| `VideoEncoder.java` + `GlPacer.java` | MediaTek H.264 encoder, 60 fps pacer, async writer queue, bitrate/high-latency format |
| `AudioCapture.java` | Helper-mode PCM capture (phone muted, phone volume untouched) + AudioPlaybackCapture fallback |
| `ControlAccessibilityService.java` | TV remote -> phone touch injection, global actions, text |
| `tv/MirrorGlRenderer.java` | EGL/GLES external-OES renderer (SurfaceTexture input, GPU crop/fit/stretch) |
| `tv/MirrorVideoRenderer.java` | Decoder, audio-clock scheduler, high/low-latency queuing, key-frame resync |
| `tv/MirrorAudioPlayer.java` | AudioTrack PCM player (45 ms low-lat / 200 ms high-lat), HAL audio clock |
| `tv/MirrorServer.java` | Discovery, TCP accept, async control channel, session end (decoder released) |
| `tv/SenderHttpServer.java` | Serves this installed APK at `/LeanMirror.apk` and live scale changes at `/scale?m=N` on port 8080 |
| `tv/MirrorOverlayView.java`, `tv/Gfx.java`, `tv/CastGlyphs.java` | Minimal waiting screen UI |
| `res/values*/strings.xml` | English + pt-BR |

## Notes

- MVP build: no logging, diagnostics, statistics or test hooks ship in the app or the helper;
  the helper daemon only exposes the loopback audio capture port (47990) and hotspot control
  port (47991).
- TV box: `<TV_IP>:5555` (adbd root); phone: wireless debugging serial e.g.
  `<PHONE_IP>:<PORT>` (port changes). LeanHome 1.2 is the default HOME launcher.
- DRM-protected apps still block MediaProjection capture.
