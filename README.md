# LeanMirror 3.0.4 — one universal APK for TV and phone

**LeanMirror mirrors your Android phone's screen and audio to an Android TV box over your local
Wi-Fi — low-latency 1080p60, no Miracast, no dongle and no internet connection required for
streaming.** One APK runs on both ends: on the TV box it keeps an always-on receiver in the
background, and on the phone it captures the screen and audio and lets the TV remote, air mouse or
keyboard control the phone.

Everything works with a normal install: **no ADB, no root, no developer options, no shell helper
or special grants.** The app only uses standard Android runtime prompts (screen capture consent,
microphone/audio capture, notifications) and, optionally, the normal Accessibility toggle for
remote control.

## Download & quick start

**Requirements:** Android 9 (API 28) or newer on the TV box and on the phone, both on the same
Wi-Fi/LAN. Tested on an H96 Max X3 TV box (Android 9) and Android phones (POCO / Galaxy S24
Ultra).

1. Download **`LeanMirror-3.0.4-universal.apk`** from the
   [latest release](https://github.com/Proveyron/LeanMirror/releases/latest) or the
   [Android Hub](https://proveyron.vercel.app/) (also in `dist\`).
2. Install the **same APK on the TV box** (allow "install unknown apps" for your file manager or
   browser if asked) and open LeanMirror once. The receiver service then stays running in the
   background and also starts on boot and after updates.
3. Install the APK on the **phone** and connect both devices to the same Wi-Fi.
4. Open **LeanMirror** on the phone → **Transmitir** tab → pick the TV (or type its IP) → tap
   **Iniciar espelhamento** and accept Android's screen-capture + audio prompt.
5. The TV opens the **Receber** screen automatically. Rotate the phone freely: portrait is always
   shown whole, landscape fills the TV (Fill 16:9) or fits with bars.

### Optional: TV remote / air mouse / keyboard control

Remote control uses Android's standard Accessibility service. On the phone:

1. Open LeanMirror → **Transmitir** → **Controle pela TV (opcional)** → **Abrir Acessibilidade**.
2. Enable **LeanMirror** in Android Settings → Accessibility.

That's all — no ADB. Mirroring and audio work even if you skip this; only remote control needs it.
While casting: D-pad or pointer moves the cursor, OK/left click taps or confirms, hold OK/left
click while moving drags, Back/Home/volume/media keys work, and printable keys type into the
focused field.

### Audio on the TV (phone silent)

Audio is captured with Android's standard `MediaProjection` **AudioPlaybackCapture** (the system
prompts for screen capture + audio; no helper daemon). While casting, the app mutes the phone's
media stream with `ADJUST_MUTE` — only the mute flag, never a volume write. The phone's volume
steps stay exactly where the user left them, both capture paths are pre-volume so TV loudness stays
full, and a volume-change listener re-mutes if the phone is unmuted mid-cast. On stop/disconnect
the original mute state is restored; stale mutes from killed sessions are cleared on next app
open, service start, boot or update.

## What's in the app

- **Receber / Receive tab** (TV): shows the mirrored stream, decoded through GLES (GPU
  crop/fit/stretch because the Amlogic video plane ignores SurfaceView crop) with 48 kHz stereo
  PCM audio. While idle it is a minimal waiting screen.
- **Transmitir / Cast tab**: all options live here. On the phone: status banner, TV picker +
  refresh + manual IP, remote-control accessibility card, cast mode (whole phone or one app),
  bitrate slider (8 / 12 / 16 / 20 / 24 / 30 / 40 / 50 Mbps), Game mode switch (OFF = Movie mode,
  the default), screen scaling (Preencher / Ajustar / Esticar), Start button and Check for
  updates. On the TV: receiver screen scaling selector, Check for updates and how receiving works.

The TV receiver engine runs permanently in a foreground service (`ReceiverService`, started at
boot, after app updates and whenever the app is opened), so the TV app does not need to be open.
When a phone connects, the service starts receiving headless and brings the mirror Activity to
the front automatically. On the TV the tabs are floating chips at the top center (UP focuses
them, LEFT/RIGHT selects, OK opens, DOWN/BACK returns); they hide while casting.

- Low-latency **1080p60** H.264 mirroring over Wi-Fi, VBR bitrate 8–50 Mbps.
- **Movie mode** (default, audio-clock A/V sync) and **Game mode** (lowest glass-to-glass latency).
- **Rotation**: fixed VirtualDisplay crop avoids resize glitches; portrait is shown whole.
- **Remote control** via standard Accessibility (optional, user-enabled in Settings).
- **Always-on TV receiver**, **Quick Settings tile** on the phone to start casting without opening
  the app, and **in-app OTA updates**.
- English and Português (Brasil) UI, no ads, no telemetry/logging.

## In-app updates (OTA)

LeanMirror checks the public releases-only repository `Proveyron/universal-eq-releases` for
releases tagged `leanmirror-v<versionCode>` — the same contract used by the other apps in the hub.

- Silent check on launch (skipped while casting), plus **Check for updates** in the phone and TV
  **Transmitir** tabs.
- Each release carries `LeanMirror-<versionName>-universal.apk` and `update.json`
  (`package`, `versionCode`, `versionName`, `apk`, `sha256`, `notes`).
- Downloads anonymously (no token compiled in), verifies SHA-256, package name, `versionCode` and
  signing certificate, then opens Android's PackageInstaller confirmation.
- **Not now** remembers the dismissed version; a newer version prompts again. Normal users also
  need to allow "install unknown apps" for LeanMirror once, which the app guides to.
- OTA only works when the installed APK and update APK are signed by the same key.

## Technical notes

### Capture sizes and scaling

- Landscape capture: **2344x1080**; TV Fill 16:9 shows native 1920x1080 center 1:1. Fit shows the
  whole 2344x1080; Stretch fills 1920x1080.
- Portrait capture: **880x1920**; always shown whole (fit ~495x1080 centered).
- TV output: 1920x1080 @60 Hz.

### Rotation handling

- Fixed VirtualDisplay (API 32+): created once at 2352x1920 and never resized/re-surfaced. On
  rotation the encoder computes the active crop rect inside the fixed buffer (portrait
  1268x2756 → 883x1920; landscape 2756x1268 → 2352x1082) and rebinds the persistent GL pacer to
  the new encoder surface. Legacy API < 32 keeps the resize path.

### Quality / latency

- Movie mode: VBR with peak up to 1.75x average, 2 s GOP, 1 MB async writer queue, 512 KB TCP
  send buffer, audio-clock-synced video scheduler, early feed for large key-frames.
- Game mode: immediate pacer draws + `eglSwapInterval(0)`, 1 s GOP, 512 KB writer queue, 256 KB
  send buffer, direct release from decoder callback, 36-frame startup slack, GL frame coalescing
  and high-performance Wi-Fi locks on both ends; TV audio queue capped around 60 ms.
- Audio: 48 kHz stereo PCM, 45 ms low-latency AudioTrack buffer, prebuffer trimming, silence-aware
  queue shedding, proportional clock glide instead of jumps.

### Always-on TV receiver

- `ReceiverService` (TV only; no-op on phones) is a foreground service owning the discovery
  listener, TCP acceptors, decoder/audio players, GL renderer, HTTP server (APK download + scale)
  and remote-control channel.
- Rendering is headless until the Activity attaches a SurfaceView; when the phone handshake
  completes it opens the Receber tab automatically. Leaving the receiver screen ends the session
  and the service keeps listening.

### Remote control protocol

1 move, 2 tap(u,v), 3 back, 4 home, 5 recents, 6 media key, 7 volume, 8 text, 9 pointer(dx,dy),
10 drag start(u,v), 11 drag move(u,v), 12 drag end(u,v), 13 confirm(u,v). Drag uses chained
`dispatchGesture` continued strokes; taps wait for an active drag to finish.

## Source map

| File | Role |
| --- | --- |
| `MainActivity.java` | Universal activity: Receber/Transmitir tabs, TV view host + remote/air-mouse/key/scale UI, phone cast UI (TV picker, bitrate, game mode, scaling, accessibility card, discovery, projection) |
| `ReceiverService.java` + `BootReceiver.java` | Always-on TV receiver engine (foreground service: server + GL + scaling + OTA stale-mute cleanup) and boot/update starter |
| `MirrorService.java` | Phone FGS: MediaProjection, sockets, control loop, wake lock, screen-on wake lock |
| `VideoEncoder.java` + `GlPacer.java` | H.264 encoder, persistent 60 fps pacer, async writer queue, fixed-VD crop/rebind |
| `AudioCapture.java` | MediaProjection AudioPlaybackCapture + phone media mute guard (no helper/ADB) |
| `ControlAccessibilityService.java` | Optional TV remote -> phone touch injection, global actions, text |
| `OtaUpdater.java` + `UpdateInstallReceiver.java` | GitHub-release OTA: tag lookup, manifest parsing, SHA-256/package/version/signature checks, PackageInstaller session |
| `CastTileService.java` + `QuickCastActivity.java` | Quick Settings tile to start/stop casting without opening the app |
| `tv/MirrorGlRenderer.java` | EGL/GLES external-OES renderer (SurfaceTexture input, GPU crop/fit/stretch) |
| `tv/MirrorVideoRenderer.java` | Decoder, audio-clock scheduler, high/low-latency queuing, key-frame resync |
| `tv/MirrorAudioPlayer.java` | AudioTrack PCM player, HAL audio clock |
| `tv/MirrorServer.java` | Discovery, TCP accept, async control channel, session end |
| `tv/SenderHttpServer.java` | Serves this installed APK at `/LeanMirror.apk` and live scale changes at `/scale?m=N` on port 8080 |
| `tv/MirrorOverlayView.java`, `tv/Gfx.java`, `tv/CastGlyphs.java` | Minimal waiting screen UI |
| `res/values*/strings.xml` | English + pt-BR |

## Build

```bat
gradlew.bat assembleRelease   :: -> app\build\outputs\apk\release\app-release.apk
```

Copy it to `dist\LeanMirror-3.0.4-universal.apk`. No external daemon, keystore setup, or phone
grants are needed.

## Notes

- No ADB/root/developer options, overlay window, or special appops are required on the phone.
- DRM-protected apps still block MediaProjection capture.
