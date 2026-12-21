# Stream tuning for the GP520 over Wi-Fi

Status: implemented 2026-10-31; emulator-measured, GP520 NOT_TESTED.

## Target

- BenQ GP520: native 3840×2160 DLP (XPR), 60 Hz, HDR10/HDR10+/HLG, Wi-Fi 6,
  Google TV on Android 11 (API 30). BenQ lists 17.9 ms input lag at 1080p60 and
  4K60, reached with the **Game** picture preset plus **Game Boost**.
- Network: the stream will mostly run over Wi-Fi.
- FACT: PS5 Remote Play tops out at 1080p60; the projector upscales to 4K.

## What GPSx does

| Area | Change | Why |
|---|---|---|
| Native engine | Pylux built with `RelWithDebInfo` (`-O2`) instead of the debug `-O0` build, then stripped | Decryption, FEC and Opus run in software on the receive path |
| Engine logging | Per-packet `DEBUG` lines dropped unless verbose logging is requested | Logging every packet costs CPU on the receive thread |
| Decoder | `low-latency`, `priority=0` and Qualcomm/MediaTek/Exynos low-latency keys, with a plain-format retry if refused | Ask the decoder to output each frame immediately |
| Wi-Fi | `WIFI_MODE_FULL_LOW_LATENCY` lock (API 29+, high-perf before) held only while a session exists | Wi-Fi power save adds tens of ms of jitter |
| Display | `preferMinimalPostProcessing` (API 30) and screen kept on while streaming | Asks the display for its game mode |
| Frame rate | `Surface.setFrameRate(60, FIXED_SOURCE)` (API 30) | Keeps the panel at 60 Hz without judder conversion |
| Codec | Cold Auto prefers hardware HEVC at 1080p60, H.264 on the emulator | See fallback rules below |
| Metrics | Real FPS, bitrate, RTT, loss, lost frames and audio state shown during the stream | Diagnose Wi-Fi problems on screen |
| Audio | AAudio, then OpenSL ES when AAudio opens but never pulls audio for 1.5 s (or OpenSL ES forced in Settings); shared Oboe stream (low latency, then default), Game usage, reopened after a route change such as a Bluetooth speaker (re)connecting; underflow/overflow/reopen counters in reports | The original engine never reopened a disconnected stream and requested exclusive mode, which Bluetooth A2DP lacks |

## Owner settings on the GP520

- Picture mode **Game** and **Game Boost** on. UNKNOWN whether the Android
  minimal post-processing hint switches the built-in Google TV to Game mode by
  itself, so set it manually.
- Prefer 5 GHz or 6 GHz Wi-Fi, PS5 wired to the router if possible, and the
  projector within direct sight of the access point.

## Before/after (2026-10-31, Google TV API 36 x86_64 emulator, real PS5 home screen)

| Metric | Debug engine | Optimized engine |
|---|---|---|
| Engine log lines, 60 s stream | 1,225 | 287 (−77 %) |
| Decoder threads CPU (3 × 10 s) | 47.1–48.2 % | 46.3–47.1 % |
| Engine + app threads CPU (3 × 10 s) | 17.9–18.5 % | 17.1–18.5 % |
| FPS / loss / lost frames | 60 / 0 % / 0 | 60 / 0 % / 0 |
| Decoder low-latency hints | not requested | accepted (`AMediaCodec configured with low-latency hints`) |

- FACT: the home screen streams at only 0.1–0.3 Mbit/s, so the engine had little
  work; CPU differences are within run-to-run noise. No CPU improvement is
  claimed. The `-O2` build matters for gameplay at about 15 Mbit/s, which was
  not measured.
- FACT: on the emulator the "decoder" threads are host-emulated decoding; on the
  GP520 that work runs on the hardware decoder.
- FACT: emulator RTT (26–155 ms) reflects the emulator NAT, not Wi-Fi.
- UNKNOWN: GP520 latency, decoder low-latency support, Game mode switching and
  thermals until the physical gate opens.

## Console controls and diagnostic limits

FACT — PS5 settings persist. Auto starts at 15 Mbit/s without history. For 24 hours it can use the last 30 to 120 observations after the first five seconds, grouped by transport (Wi-Fi or Ethernet). No network name is retained. Different Wi-Fi networks can therefore share advice. Network pressure selects 720p60 at 10 Mbit/s. Video pressure selects H.264 with automatic codec selection. Manual quality overrides the advice. H.265 requires advertised hardware support. Cloud retains its own profile and 40 ms buffer.

HYPOTHESIS — The diagnostic prioritizes network pressure if at least 20% of observations show loss ≥ 1% or RTT ≥ 50 ms, or if RTT changes ≥ 15 ms meet that threshold. It suspects video pressure when decode time reaches 16.67 ms or the queue reaches four units in at least 20% of observations, or when frames repeatedly arrive late. RTT changes do not measure packet arrival jitter. Thresholds need calibration. The independent TCP probe starts after two seconds and waits ten seconds between attempts. Timeouts remain missing. Decode latency is smoothed. Local input age ends when native submission returns.

FACT — A console session with automatic codec selection and no presented frame can reconnect once in H.264 after ten consecutive HEVC observations with a valid Surface and queued data. Reconnection interrupts playback. Bitrate does not switch midstream. The 20, 25 and 30 Mbit/s requests and 25 ms buffer are experimental. Audio targets are 25, 40, 60 or 80 ms. Depth measured before consumption excludes Bluetooth latency. Older engines without these counters show missing values. Rebuild Pylux with the current patch before distribution.

## Controllers

FACT — Xbox A/B/X/Y map to Cross/Circle/Square/Triangle. View and Menu map to Create and Options. Share clicks the touchpad when Android delivers MEDIA_RECORD. The Xbox setting swaps View and Share. Sony touchpads accept two contacts when Android exposes a touchpad source with axis ranges. Stick dead zones from 0 to 25% apply to streaming and retro until disconnect. Basic rumble defaults off and targets the last active controller. Remote Play merges pads for one player. Retro assigns separate ports.

UNKNOWN — System-reserved buttons, touch, rumble and driver variations need USB and Bluetooth checks on both families. Adaptive triggers, gyroscope and high-fidelity haptics are unimplemented. This run did not validate physical GP520 behavior.

## Offline evidence on 2026-12-21

FACT — Google TV API 36 x86_64 emulator replay of 30 batches of 1,000 inputs after five warm-up batches changed median time from 3,131 to 2,294 ns per event and P95 from 8,657 to 8,748 ns. JNI calls fell from six to two. P95 shows no improvement. JVM search on 50,000 synthetic titles with the same “mega” query and warm-up changed median time from 38.5 to 6.3 ms and P95 from 57.2 to 11.1 ms. Index construction rose from 55 to 200 ms and moved off the main thread. One comparative run. These figures do not predict gameplay latency or GP520 performance.

## 0.3.0 · Controls and diagnosis

FACT — In fullscreen playback, Back or Menu opens quick controls. On a controller use Create + Options, or View + Menu with the default Xbox mapping. Opening the panel neutralizes input while the game continues. Resume closes the panel and Quit stops the session. A live audio target applies only to that session. Refilling or trimming audio may be audible.

FACT — In Controllers, select Test and calibrate. Use the TV remote while capturing. Release both sticks for three seconds. Fewer than five distinct observations spanning 500 ms, or movement above 20%, leaves the setting unchanged. The suggested dead zone adds one point to the peak rounded up. Face-button swaps and dead zones are scoped to one connection. On Xbox hold the button mapped to touchpad click and move the right stick to simulate a gesture.

FACT — The report uses at most 120 recent samples. At least 30 post-warmup observations and advancing frame counts are required. Find it in PS5 settings and Diagnostics. Bitrate advice applies to the next session. Optional reconnect defaults off. Only a local console stream with a compatible transport error and observed network loss within 15 seconds qualifies. GPSx waits up to 20 seconds for the same transport type, a Surface and a reachable console port. One attempt without waking the console, cancellable with Back. Matching transport does not guarantee the same Wi-Fi access point. Cloud and explicit stops are excluded.

### PlayStation Plus account

FACT — A new account is committed to encrypted storage only after the engine returns a structured catalog. An empty games array is valid. This does not verify subscription status or the ability to launch a title. Invalid responses leave the saved account unchanged. Retry a stored account or sign in again after an error. Explicit authorization failure while reserving a server reopens sign-in. A 401 alone during a previous allocation release is insufficient.

The existing local transfer uses cleartext HTTP. Use a trusted private network only. The external relay receives the secret and requires separate confirmation. Manual entry is masked. Codes expire after at most ten minutes. Back or backgrounding closes input and the local server. Android screen capture is blocked on the sign-in screen. Never type a PlayStation password into GPSx.

### Offline validation

FACT — Tests on 2026-12-21 used a Google TV API 36 x86_64 emulator in airplane mode. Synthetic audio logic replay with steady 48 kHz input in 5 ms blocks, four runs of 120,000 callbacks, kept 40 ms with a fixed target. Live adjustment tracked 40, 80 and 25 ms with no counted underflows. Refilling can produce silence. The replay also ran under ASan. No latency gain claimed.

UNKNOWN — No real Sony authentication, PS5 session, GP520 measurement, physical controller or Bluetooth link was tested for this version. Battery readings and axes depend on the driver.
