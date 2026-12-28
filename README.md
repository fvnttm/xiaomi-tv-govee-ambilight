# Camera-free ambilight: Xiaomi Google TV + WLED

A Google TV app that drives an addressable LED strip behind the TV from the picture that is actually on screen:
no camera, no PC, no HDMI capture box. The strip is run by [WLED](https://kno.wled.ge) on an ESP32, and the app
sends it colours over the local network with DDP.

Instead of taking screenshots, the app reads pixels from the **MediaTek display pipeline** (the `IRender` HAL).
That is the finished picture going to the panel: apps, 4K video and **HDMI inputs** (a console, for example). It
costs no GPU time, so playback doesn't slow down.

## Hardware it was tested on

| | |
|---|---|
| TV | Xiaomi TV S Pro Mini LED 65 (2026, "ladybird"), MediaTek MT9689, Google TV / Android 14 |
| Controller | ESP32-C3 running WLED 16.0.1 |
| Strip | 72 addressable LEDs, mounted on all 4 sides |

Other TVs with MediaTek chips and the `vendor.mediatek.hardware.render.IRender` service may work, but haven't
been tried.

## How it works

1. **Starts on its own.** `BootReceiver` starts `AmbilightService` when the TV boots and after app updates. When
   the TV goes into standby (or Ambilight is switched off), the strip fades out over the *Wygaszanie* time and WLED
   is switched off; when the TV wakes, it carries on and the strip fades in over the *Rozjaśnianie* time.
2. **Permissions without a PC.** The service connects to the TV's own ADB on `127.0.0.1:5555` (with
   [dadb](https://github.com/mobile-dev-inc/dadb)) using its own key, "Ambilight@TV", and starts `PixelDaemon` as
   the `shell` user with `app_process`. Only a process like that may call the render HAL.
3. **Reading the picture.** `PixelDaemon` calls `IRender`:
   - `OpenController` (code 69);
   - `GetPixelInfo` (code 49) for points near the edges of 14 zones round the picture. With *Próbkowanie strefy*
     at 2 or 4 points, each zone has that many points, spread along the zone's edge at two depths; the zone's colour
     is the mean of their last readings, so a small object on one point doesn't recolour the whole zone. A reading
     far from that mean (luma 64 of 255) replaces the others at once, so cuts stay fast. *Szybkość odczytu* chooses
     how the calls are timed: one point per panel frame (*standardowa*, ~120 points/s), or several per frame in scan
     order (*szybka*, *maksymalna*, up to ~400/s; see [Reading faster](#reading-faster-several-points-per-frame));
   - `CloseController` (code 5).
4. **Colours.** Each zone reading goes through a little extra saturation and an optional subtitle filter (the
   two middle zones of the bottom edge), then into `ColourEngine` (see below).
5. **Sending.** A render thread makes a frame every 1/120 s: the zone colours at that moment, smooth (Hermite)
   interpolation in light between neighbouring zones for every LED, then brightness and the calibration gains
   per channel (see Calibration). `Ddp`
   sends it to UDP port 4048. A frame equal to the last one is sent twice more and then every 20 ms (about 50
   small packets a second): with fewer, the TV's Wi-Fi goes into power save and the first frames of a change
   arrive up to ~300 ms late. The service also holds a low-latency Wi-Fi lock while it runs. `Ddp` switches WLED on and off through its JSON API
   (`POST /json/state`).
6. **Keeping the radio on its channel.** A Wi-Fi scan takes the TV's radio off its channel for ~250 ms at a time
   over ~5 s; frames wait and then arrive together, so the strip stands still and jumps. On this TV the system
   settings app scans every 10 s with no Settings screen open, for hours: whenever its process starts (at boot, or
   when Android restarts it after freeing memory), Xiaomi's preload resumes the main Settings page without a
   screen, and that page's Wi-Fi tracker keeps scanning, because a foreground service of the app keeps it looking
   "visible". The strip then stutters 5 s out of every 10. It ends when any Settings screen is opened, or with the
   process.
   While the strip runs, the service pings WLED 4 times a second (a TCP knock on a closed port), and `WifiGuard`
   looks, as the shell user over its own short ADB connection, within 5 s after a slow ping (10 s when Settings
   had no Wi-Fi tracker at its last look) and once a minute: whether Settings runs a Wi-Fi tracker thread, and if
   so, the scan log (`dumpsys wifiscanner`). Settings is stopped with `am stop-app com.android.tv.settings` only
   when all of these hold: it asked for a second scan within 30 s, and again after it was first seen idle (so
   scans made while the user was in Settings don't count); a ping stalled within 30 s (the scans hurt the strip;
   not, say, on Ethernet); no activity of Settings exists in any task (menus, Wi-Fi password entry, remote
   pairing, a storage format...), no window of it has focus, the home screen isn't showing, it runs no service
   but its idle ones, and the TV's setup is complete; the last stop was over 5 minutes ago. After 3 stops in an
   hour it only says so. `force-stop` is used only if the process outlives `stop-app`: it would also cancel the
   app's alarms and keep its boot receiver off until Settings is opened. What stopping costs: until the next boot
   no "<device> connected" toasts for Bluetooth audio, and the accessories list may be stale. Opening any
   Settings screen once after the TV starts also ends the scanning, without stopping anything.
   Any other app that keeps scanning is named in the log and on the start screen. Android itself skips its own
   scans while the strip streams. Google Play services scans once for the Assistant's location about every 30
   minutes (~3 s of stutter each); turning off location on the TV (Settings → Privacy → Location) ends that.

### Transitions and delay

At one point per frame each of the 14 zones is read only every ~0.12 s; reading in scan order, 10 to 70 times a
second depending on the zone and on how busy the TV is, and unevenly. `ColourEngine` keeps the strip quick and smooth
either way, and everything in it is measured in time, not in readings, so it behaves the same at every speed:

- **Continuous motion, like a spring.** Each channel of each zone follows its newest reading like a critically
  damped spring: a new reading only moves the target, the channel keeps its speed, so there is no "jump, then wait
  for the next reading" staircase. The motion starts in the next frame (every 8 ms).
- **Faster up, softer down.** Getting brighter reaches 90 % in the *attack* time, getting darker in the longer
  *release* time, per channel. In a change of colour the new one comes in quickly while the old one fades out, so
  the light passes through a bright mix instead of dimming half way.
- **Gliding small changes.** A reading within 32 (of 255) of the target (slow fades, pans, grain) glides the
  target there over the longest of the zone's last four gaps between readings, so a gradual change stays gradual
  even when readings come in bursts (gliding over the last gap, a burst of three readings in 6 ms and then 120 ms
  of nothing gave a staircase; over their mean, the speed still varied 4x). Bigger changes move the target at once.
- **Cuts and fades.** Each reading is compared with the zone's reading ~110 ms earlier (its previous one at one
  point per frame). When two of the last three such changes, in different zones, go the same way by 48 of 255 or
  more, the zones that showed it and every zone's next reading move at the *cut* pace in both directions for
  150 ms, so a cut to a dark scene doesn't fade out slowly at the release pace. (Counted in readings, as before,
  read 40 times a second a quick fade to black changed too little from one reading to the next to count, and the
  cut pace ended with the zone's next reading 25 ms later: fades to black crawled at the release pace.) Each zone still goes only where its own reading says: zones not
  read yet are not guessed. An earlier version gave them the cut's brightness change (or, if they were dark, the
  new readings' mean colour) at once. A change over only part of the picture looks just like the start of a cut,
  so while scrolling a menu every row of posters passing the bottom edge lit the whole strip, dark zones
  included: a recorded scroll in Nuvio replayed through both versions had 199 flashes against 94 in the readings
  themselves; without the guess, 92. With every zone read within ~0.15 s, the guess won little anyway.
- **Soft black.** A zone's target is off at or below 10 (of 255) and lights again only from 18 (no flicker at the
  edge); it fades there at the release pace and ends at a true 0.
- **Picture values, LED curve at the end.** The motion is computed on the picture's own (gamma-encoded) values,
  so fades look even. The LED curve (gamma 2.0) comes at the end, then the mix between zones is done in light and
  the brightness setting is applied before rounding to 8 bits. WLED applies no gamma to realtime data by default,
  so leave that as it is.
- **Dark colours lifted.** On its own the LED curve gives dark colours very little light: a colour at 40 of 255
  on the edge gets 2.5 % of an LED (6 of 255), 30 of 255 only 1.4 %, so the strip stayed dark next to a plainly
  coloured picture until it got brighter. *Czułość na ciemne kolory* makes a zone's light follow its brightest
  channel to the power 1.7 (*średnia*, default) or 1.4 (*wysoka*) instead of 2 (*niska*, the curve alone), all
  channels scaled together so the hue stays: 40 of 255 gives 11 or 19 of 255 instead of 6. Full brightness and
  black don't change, and the black gate (on from 18) still switches the strip off in black.
- **Steady 8-bit levels.** Each LED moves to the next level at its own point between the two (offsets spread
  evenly along the strip), so in a zone of ~5 LEDs a slow fade in the dark steps one LED at a time, a fifth of a
  level, instead of all of them at once. An LED keeps its level until the value is clearly past that point, so
  picture noise never makes it toggle. This replaced temporal dithering (the rounding error carried to the next
  frame): at the low end one level is 15-50 % of an LED's light, a value near a level repeated its pattern only a
  few times a second, and WLED on the ESP32-C3 shows ~60 of the 120 frames a second, so looked at directly the
  LEDs flickered. On a recorded menu scroll each LED went back and forth between two levels ~80 times a second
  over its three channels; now ~1, all of it from the picture. A still picture gives identical frames, so only a
  keepalive is sent.

Profiles (**Płynność** in the app), times to 90 %:

| Profile | attack | release | cut |
|---|---|---|---|
| *dynamiczna* (dynamic) | 80 ms | 300 ms | 80 ms |
| *standardowa* (standard, default) | 130 ms | 450 ms | 90 ms |
| *spokojna* (calm) | 280 ms | 800 ms | 150 ms |

The profiles were made quicker once the zones were read ~8 times a second instead of ~3: the spring no longer has
to hide long gaps between readings (earlier: 150/500/100, 250/700/120 and 500/1200/200 ms). At one point per frame
the engine still gives the same strip as before it was made independent of the reading rate: replaying 89 s of a
film both ways, the light differs by at most ~2/255.

Simulated on the real `ColourEngine` with the TV's reading rhythm (`LatencySimulationTest`), from a full-screen
black/white change: the strip starts moving (10 %) after a median **~43 / 51 / 59 ms**, and reaches 90 % after
**155 / 163 / 215 ms** (dynamic / standard / calm), the zones changing one after another as they are read. With
the guessed cuts it was 96 / 111 / 167 ms to 90 %, and on the TV, with the panel and the HAL included, the
*Test opóźnienia* gave 64 ms to 10 % and 130 ms to 90 % (standard); expect about 50 ms more to 90 % now, the
price of never flashing zones the picture didn't change. A slow fade comes out in even steps, with no flat frames
in between. Add the way from the panel to the HAL (about a frame) and the network.

### The catch in `GetPixelInfo`

The hardware **captures the pixel at the asked position when the panel's scan-out passes that line**, and a call
returns the last capture, which is normally the pixel of the point asked in the *previous* call. The panel's frame
is what counts, not Android's: on this TV Android reports 60 Hz while the panel runs at 120 Hz.

The simple way, used when the HAL gives no vsync time, asks for every point twice, one panel frame plus 1.5 ms
apart, and keeps the second answer (~80 points per second at 120 Hz; ~46 when waiting Android's 60 Hz frame).

The daemon normally does better: `GetVsyncInfo` (code 60) gives the last vsync's time, on `System.nanoTime`'s
clock, and the frame period, so it knows when the scan is at each line (`Scan`). It asks **once per point**, timed
so that the scan has passed the previous point's line since it was asked, and does not pass the new point's line
while the call runs (~1.5 ms, a fifth of a frame). The answer then belongs to the previous point. The second rule
matters: a point on a line the scan reaches during the call answers with its *own* pixel (measured with
`HalProbe sched`: up to ~90 % wrong for such points, none otherwise). After each call the real start and end times
are checked against both rules, and an answer they can't vouch for is dropped, not guessed. Result: ~120 points
per second, 0 wrong answers in ~1500 checked on a test picture. The reply carries no position, so the timing is
what tells the points apart.

The period `GetVsyncInfo` reports is the nominal one. With a 59.94 Hz HDMI source the panel runs at 119.88 Hz
(8.3418 ms a frame) while the HAL still says 8.3333 ms, so timing extrapolated from it drifts by a tenth of a frame
a second. The daemon therefore measures the real period from the vsync times themselves and asks for a fresh
vsync time every 0.5 s. Measured on HDMI with `HalProbe scantest`: 33 % wrong answers with the reported period
and a 2 s resync (zones flickered or stayed dark), 0 in ~4800 with the measured one. More controllers don't help, because the HAL hands out the same handle.

### Reading faster: several points per frame

One point per frame leaves most of each frame unused: a call takes ~1.2 ms of the 8.34. *Szybka* and *maksymalna*
read **in scan order**: each call asks for a point whose line the scan passes soon *after* the call is over, and the
next call starts once it has. Then every call still returns the point asked before it, several times a frame.

**What one call does.** `GetPixelInfo` goes through the HAL (`MI_RENDER_GetPixelInfo` in `libmi3_hwc_hal.so`) to
one DRM ioctl (`MTK_TV_GET_VIDEO_PXM_REPORT_SIZE`, in `mediatek-drm-tv.ko`): it points the hardware pixel monitor
(PXM) at the position (capture point `TCON_BEFORE_MOD`, the picture as it goes to the panel), fires it, sleeps in
`usleep_range(0, 1000)`, and reads the monitor's report. (`/dev/dri/card0` is not open to the shell user, so the HAL
is the only way.) The sleep ends at the next timer interrupt on its CPU: on an idle CPU after the full 1 ms.

**Timing.** Line `y` is scanned `0.0126 + y / 2160 * 0.9636` of a frame after the HAL's vsync time (fitted per line).
The fire comes ~80-160 us after a call starts, the report is read as late as ~40 us before it returns. An answer is
kept only if the previous point's line passed at least 10 us before this call started, and this point's own line
did not pass between 10 us before the start and the report (`Scan.captured`, `Scan.risky`). Allowing the line up to
35 us after the start, as the fire would, gave bursts of wrong answers whenever the line times were off by a few
tens of microseconds (18 in ~12000 such calls); with 10 us before, **0 wrong in ~35000** checked on a picture whose
colour tells the line (`PatternActivity`, debug build), at both speeds, for ~2 % fewer answers.

**Which point next** (`PixelDaemon.choose`). Each call's duration at each part of the frame and of the 4 ms
scheduler tick is learnt as it goes (`Durations`). Of the points whose call is at least 80 % likely to be over
before the scan reaches their line, the daemon asks the one with the best score: how long ago its zone was read
(plus 0.3 of how long ago the point itself was), times answers per time (the chance of a clean call over the time
until the next one can start). The sides can be read at any line; the top only right after vsync and the bottom
right before, where one call fits per frame and calls stall most. Picking the most efficient point instead, as a
first version did, read the bottom zones ~6 times a second, fewer than one point per frame does, and with only
the zone's age counted, one point of a zone was read 50 times a second and its other point almost never, so half of
the zone's mean went stale (two-stage changes, wrong colours).

*Maksymalna* also wakes every CPU right after each call starts (`Ticks`), so the driver's sleep ends early (calls
~0.5 ms instead of ~1.2), and spins the last 60 us before a call to start it on time. (A thread per CPU ticking every
30 us all the time did the same for ~1.5 cores of CPU time.)

Measured on the TV (2 points per zone, readings a second; CPU: extra over *standardowa*, of 400 %):

| | test picture | home screen | 4K60 film (YouTube) | per zone, film: top / bottom / sides | CPU |
|---|---|---|---|---|---|
| *standardowa* | ~117 | ~117 | ~110-117 | 8 / 8 / 8 | |
| *szybka* | ~250-280 | ~240-270 | ~110-175 | 8-10 / 9-11 / 10-20 | +~20 % |
| *maksymalna* | ~290-420 | ~270-390 | ~150-180 | 8-10 / 10-13 / 16-24 | +~35 % |

The rates vary with the TV's state: the same test picture gave ~290 or ~420 at *maksymalna* an hour apart, with the
calls themselves taking longer (fewer under 0.3 ms). A 4K60 film keeps the TV ~70 % busy (YouTube, the decoder, the
compositor), and calls take ~3 times longer, so the gain there is smaller. Replayed through the real `ColourEngine` (`SpeedReplayTest`: 89 s of the film read at
*maksymalna*, against the same readings thinned to what one point per frame would have seen), the strip follows the
picture **~60-150 ms earlier** (top ~150, sides ~105, bottom ~90, corners ~60), with the same ripple (1.0-1.4 %
round its 100 ms mean) and a little more change of speed (jerk +5-10 %: it follows more of the picture's own motion).

### Black bars

Letterbox and pillarbox bars of any size are found all the time (`BlackBars`), with two probe reads per round of
the 14 zones (~15 a second). A sweep walks each edge from the panel border inwards in steps of 2 % of the height
(top, bottom) or width (left, right), two points per step, until one shows picture; the bar ends half way between
the last black step and the first picture step. Top and bottom are probed at 12 % and 88 % of the width, so
subtitles in the bottom bar don't count, and the smaller side wins, so a dark sky can't widen the bars. Black means
no channel above 10: real bars are 0, while dark pictures and dark app backgrounds rarely are. An edge that is
black all the way in (a dark scene) changes nothing. Bars that shrink are taken at once; bars that grow must be
seen in two sweeps in a row. A sweep takes 0.3 s for a full picture and up to ~2 s for 2.39:1 or 4:3. The status
line shows the detected picture format (e.g. *obraz 2.34:1*). To try it without a film:
`adb shell am start -n local.ambilight/.MainActivity --es open bars --es ratio 2.39`.

### Why not ordinary screen capture

Measured on this TV with SurfaceFlinger statistics, 8 s per method:

| Method | 1080p video | 4K video | HDMI |
|---|---|---|---|
| MediaProjection / scrcpy (screen mirroring) | every frame goes through the GPU, late frames | **screen drops to ~4 fps** | black picture |
| Small `ScreenCapture.captureDisplay` 64×36 | no impact, 25/s | ~270 ms per capture, screen ~9 fps | black picture |
| `PixelCopy` in your own player | no impact | no impact, ~3/s | — |
| **`IRender.GetPixelInfo` (this app)** | **no impact** | **no impact** | **works** |

## Setup

### WLED

1. Flash WLED to the ESP32 and set the LED count and data pin under *Config → LED Preferences*.
2. Under *Config → Sync Interfaces → Realtime*, leave **Receive UDP realtime** on (it is on by default). DDP
   arrives on port 4048.
3. Give the ESP32 a fixed address (a DHCP reservation on the router).

### The app

1. On the TV, turn on **Developer options** (Settings → System → About → press "Build" 7 times), then **USB
   debugging and network debugging** (ADB on port 5555).
2. Build and install the app:
   ```bash
   ./gradlew assembleRelease
   adb connect <tv-ip>:5555
   adb install app/build/outputs/apk/release/app-release.apk
   ```
   The release build is signed with your computer's debug key.
3. Open **Ambilight** from the app list. The TV asks whether to allow debugging for **Ambilight@TV**: tick
   **"Always allow"** and press OK. The app grants itself the notification permission through ADB. If the
   dialog is dismissed or times out, the app asks again after about half a minute.
4. Open **Sterownik WLED** (WLED controller). The app lists the WLED devices it finds on the network (mDNS);
   pick yours, or type its address. The LED count is read from WLED.

## The app

Four sections in a rail on the left (**Start**, **Obraz**, **Kalibracja**, **Taśma**); each list explains its
focused row in a panel on the right. Left and right change a row's value, OK steps it or runs it, Back returns to
the rail. The app's labels are in Polish.

**Demo while the app is open.** With the app on screen, the TV shows the app, so the strip would only light up
with its dark edges. Instead the app plays a short silent clip (`res/raw/demo.mp4`) with the strip's real colours
glowing round it, and the daemon reads only that clip: the app sends its rectangle in panel pixels to the daemon's
stdin (`R x y w h`; `R` alone for the whole picture). The clip shows the cases ambilight has to get right: slow
colour drift, a fade to black, a hard cut, colours rotating round the edges, small bright objects at the edges,
fast red/green/blue cuts and a fade up to white. Each change of a setting shows on the strip at once. When the app
goes to the background, the daemon reads the whole picture again. `tools/make_demo_video.py` makes the clip.

## Calibration

- **Kolor ściany** (wall colour: white, warm white, beige, grey, blue, green): the wall tints the strip's light,
  so its tint is divided out per channel. **Temperatura bieli** (white point: warm, neutral, cool) and
  **Czerwony / Zielony / Niebieski** (the strip's own balance, 50–100 %) come on top. The strongest channel always
  stays at 100 %: calibration only takes light away. **Pokaż biel na taśmie** lights the whole strip with the
  calibrated white for 2 minutes, to set the balance by eye, ideally in the evening with the room lights off.

- **Test segmentów** (segment test, 60 s; press again to end it) lights picture zone 1 red, zone 2 yellow (it shows the direction),
  zone 8 green and zone 14 purple; the rest of the strip glows dim blue. The pattern goes through the same
  direction and offset as the picture, so when the settings are right, the colours appear next to the numbers 1, 8
  and 14 on the preview. Zone 1 is the bottom of the left edge.
- **Obraz testowy** (test picture) has coloured edges: left red, top green, right blue, bottom yellow.
- **Kierunek** (strip direction), **Układ** (3 or 4 sides) and **Przesunięcie** (offset: left and right move
  it by one LED) match the mapping to how the strip is mounted. **Liczba diod** is the LED count.
- **Jasność** (brightness, 10–100 %) and **Płynność** (smoothness): the profiles above; left and right switch them.
- **Czułość na ciemne kolory** (sensitivity to dark colours): *niska*, *średnia* (default), *wysoka*; see *Dark
  colours lifted* above.
  Builds before this setting had *Reakcja*: *szybka* (fast) becomes *dynamiczna*, *płynna* (smooth) *standardowa*.
- **Filtr napisów** (subtitle filter) stops white and yellow subtitles from lighting the middle of the bottom edge.
  It works with 4 sides only.
- **Szybkość odczytu** (reading speed): *standardowa* (default) one point per panel frame, ~120 a second; *szybka*
  and *maksymalna* several per frame, up to ~280 and ~400 a second, for some more CPU time (see Reading faster).
- **Próbkowanie strefy** (zone sampling): *szybkie* 1 point per zone, *zrównoważone* 2 (default), *dokładne* 4.
  A cut is a point that changes a lot since its own last reading; points of one zone that simply differ (a bright
  window and a dark wall) are averaged, not taken for a cut.
- **Gaszenie do czerni** (fade to black: as the profile releases, 400 ms or 200 ms) for a zone whose picture went
  black, and **Drobne zmiany** (small changes: *płynnie* glides them over the time between readings, up to ~0.3 s
  later; *od razu* leaves only the spring).
- **Wygaszanie** (fade out: at once, 1, 2 or 4 s) and **Rozjaśnianie** (fade in: at once, 0.5, 1 or 2 s).
- **Test opóźnienia** (latency test, 30 s) flips the screen between black and white 20 times. It shows the median
  and worst time to the first reading that sees the change, to the colours sent to the strip starting to move
  (10 %) and to them reaching 90 %.
  Add the network to the second number; to see the whole chain, film the TV and the strip with a phone in slow
  motion during the test.

## Limitations

- **Speed.** At *standardowa*, about 105 zone readings per second at 120 Hz (one point per panel frame, ~12 % of them for the black bars), so each of the 14 zones is read
  about 7-8 times a second. A cut reaches every zone within one round of reads (~0.15 s), each then moving at the
  cut pace; a colour change in one spot of the screen shows when its zone is read, on average after ~0.07 s. A change of hue at the same
  brightness counts as a cut too, so it isn't averaged with the old colour. In scan order the sides are read 15-70
  times a second, the top and bottom ~10-20 (one call fits around vsync per frame), fewer while the TV is busy.
- **ADB.** Network debugging has to stay on. This TV turns it back on by itself after a restart.
  - Android withdraws the approval for a key after 7 days without use. If the TV hasn't been on for over a week,
    the approval dialog comes back.
  - You can turn that expiry off like this (weaker security):
    `adb shell settings put global adb_allowed_connection_time 0`.
- **Security.** Port 5555 is open on the local network; a new device always needs approval on the TV screen. The
  WLED JSON API is plain HTTP on the local network, so the app allows unencrypted traffic.
- **Wi-Fi.** The start screen shows the slowest ping to WLED of the last 5 s under *Taśma* (normally a few ms).
  Times of 50-300 ms in bursts mean the TV is scanning: see who asks with
  `adb shell "dumpsys wifiscanner | grep addSingleScanRequest | tail"`. The app stops the settings app when it
  scans in the background (see above); other apps it only names. Steady slow times from the TV and from other
  devices usually mean the ESP32 is saving power: in WLED, *Config → WiFi Setup*, tick **Disable WiFi sleep**.
  An open WLED page (its live preview sends the LEDs over a WebSocket every 40 ms) also loads the single-core
  ESP32-C3. An Ethernet cable to the TV takes its Wi-Fi out of the path altogether.
- **UDP.** A lost packet is simply replaced by the next one, about 8 ms later. If the stream stops, WLED goes
  back to its own state after its realtime timeout (2.5 s by default); the app switches WLED off in standby, when
  Ambilight is turned off and when the picture can't be read.
- **Strip length.** Frames longer than 480 LEDs are split into several DDP packets; only 72 LEDs have been tried.
- **Not tested:** apps with DRM (Netflix, Disney+), HDR and Dolby Vision content.
- **Undocumented interfaces.** The MediaTek interfaces aren't public. A TV software update may change them; the
  strip then stays off and the app shows the problem.

## Diagnostics

```bash
adb logcat -s Ambilight          # state: picture reading, strip, ADB, problems
```

The daemon's stats go to the same log every 30 s as `reader: …`: readings a second, then per zone (`zones=`, along
the strip path from the bottom left), calls a second, answers dropped by the timing rules (`drop`), the slowest call
and the latest start (ms). Settings can be changed from a computer without the remote (only the shell user may):

```bash
adb shell am broadcast -n local.ambilight/.SettingsReceiver --es read_speed MAX   # STANDARD, FAST, MAX
adb shell am broadcast -n local.ambilight/.SettingsReceiver --es sampling PRECISE # FAST, BALANCED, PRECISE
```

To check the scan-order timing, the debug build (installed as `local.ambilight.probe`, next to the app) has a
picture whose colour tells the line: show it, stop the app, record the daemon's calls, and compare each kept answer's
colour with the line of the point it was given to (the `C` lines: start, end, segment, point, x, y, answer, verdict,
vsync, period):

```bash
./gradlew assembleDebug && adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n local.ambilight.probe/local.ambilight.PatternActivity
adb shell am stop-app local.ambilight
adb shell "CLASSPATH=$APK timeout 60 app_process /system/bin local.ambilight.PixelDaemon 3840 2160 4 14 19 2 speed=max trace" > calls.txt
```

A trace of real content at `speed=max` also feeds `SpeedReplayTest`, which compares it with one point per frame:
`TRACE=$PWD/calls.txt ./gradlew testDebugUnitTest --tests local.ambilight.SpeedReplayTest --rerun -i`.

Stutter shows up in the same log. Every step from the picture to the strip is timed all the time; a second in
which one of them stalled is logged as `stall: …`, and once a minute comes a summary of the worst values
(`timing 60 s: …`):

| Value | What it is | Normal |
|---|---|---|
| read gap | longest time without a new reading, in the daemon | < 50 ms |
| in gap, lag | longest time without a reading line at the service, and how late lines got there | < 50 ms, < 20 ms |
| out gap, busy | longest time without a frame sent to WLED, and the slowest frame to compute and send | < 25 ms, < 15 ms |
| wifi, lost | slowest ping to WLED (a TCP knock on a closed port, 4 a second), and pings without an answer | < 20 ms, 0 |

The guard's actions are logged as `Wi-Fi: …`.

`PixelProbe` reads the given points with the given delay, which helps with another TV model. `HalProbe` tries
other render HAL calls that could make reading faster: local-dimming block data, `WaitVsync`, and one-call-per-frame
pipelined reads (`info`, `ldm <type> <count>`, `vsync <count>`, `pipe <count> <x,y> <x,y>`). Turn Ambilight off in
the app first, so the daemon isn't using the same latch:

```bash
APK=$(adb shell pm path local.ambilight | cut -d: -f2)
adb shell "CLASSPATH=$APK app_process /system/bin local.ambilight.PixelProbe 50 3 100,540 3700,1080"
```

To see how the strip handles a piece of content, record the daemon's readings with timestamps (Ambilight off in
the app, as above; arguments: panel size, sides, zones, frame ms, points per zone) and replay them through the
`ColourEngine`. The replay writes a picture of the readings and of the strip, and counts flashes:

```bash
adb shell "CLASSPATH=$APK app_process /system/bin local.ambilight.PixelDaemon 3840 2160 4 14 19 2 trace" > trace.txt
TRACE=$PWD/trace.txt OUT=$PWD/replay ./gradlew testDebugUnitTest --tests local.ambilight.TraceReplayTest --rerun
```

## DDP packet (as used here)

UDP to port 4048. A 10-byte header, then 3 bytes (R, G, B) per LED.

| Byte | Value |
|---|---|
| 0 | `0x41`: version 1, push (`0x40` on all but the last packet of a frame) |
| 1 | sequence number, 1–15 |
| 2 | `0x01`: RGB, 8 bits per channel |
| 3 | `0x01`: destination, the display |
| 4–7 | data offset in bytes, big-endian |
| 8–9 | data length in bytes, big-endian |

## History

The first version drove a Govee H605C (Envisual TV Backlight T2) over Bluetooth. Its BLE protocol topped out
at about 45 commands per second for 14 segments. WLED and DDP support was contributed by
[krzocha1119](https://github.com/krzocha1119), and the project now targets WLED only. The Govee version is in
commit `a3b339d`.

## License

MIT, see [LICENSE](LICENSE). An unofficial project, not affiliated with Xiaomi, MediaTek or WLED. Use at your own
risk.
