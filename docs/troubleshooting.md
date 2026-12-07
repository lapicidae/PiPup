# PiPup Troubleshooting & FAQ

This document collects known hardware quirks, Android TV platform limitations, and practical workarounds observed on real devices.

---

## 1. Video & Streaming on Amlogic Devices

Devices powered by Amlogic SoCs (for example **Chromecast with Google TV (`sabrina`, Amlogic S905D3)** and many budget Android TV boxes) share a single hardware video decoding block (`amvdec`) and a global `codec_mm` / `UVM` CMA buffer pool across all `c2.amlogic.*` hardware decoder instances.

### Background video briefly flashes with decoding artifacts inside a WHEP popup

**Symptom:** While another app (such as SmartTube, YouTube, or Kodi) is playing hardware-decoded video in the background, a `whep` popup occasionally shows corrupted frames from the background video inside the popup stream.

**Cause:**
- PiPup renders `whep` streams inside Android's **WebView** (Chromium WebRTC), which defaults to the device's hardware H.264 decoder (`c2.amlogic.avc.decoder`) and cannot use PiPup's `VideoDecoderPolicy`.
- Running two `c2.amlogic.*` hardware decoders concurrently on Amlogic can cause sporadic `codec_mm` / `UVM` buffer and reference-frame collisions. Because resolution, stride, and codec differ between the two streams, the leaked buffer appears inside the popup with heavy decoding artifacts.
- The issue is intermittent and depends on buffer allocation layout, active background codec (e.g. VP9 vs. H.264), and keyframe timing. Switching away from the video app and returning often clears it temporarily.

**Workarounds:**
1. **Use `"video"` (ExoPlayer) instead of `"whep"`** for local camera streams (RTSP/HLS) on Amlogic devices. With **Video Decoder** set to **Auto** (default) or **Software (CPU)**, PiPup automatically avoids `c2.amlogic.*` and decodes via Android's software codec (`c2.android.*`).
2. **Transcode WHEP to VP8** (e.g. in `go2rtc`) if WebRTC latency is required: on Chromecast (`sabrina`), VP8 uses software decoding (`c2.amlogic.vp8.decoder.sw` / libvpx) rather than the shared Amlogic hardware VDEC.

### Background HDMI / video freezes when a `"video"` popup plays or closes

**Cause:** On Amlogic and older Android versions (< Android 8), initializing a hardware `MediaCodec` decoder via ExoPlayer can disrupt the active HDMI or background video compositor layer.

**Fix:** Keep **Settings → Performance → Streaming → Video Decoder** on **Auto** (which detects Amlogic automatically and switches to software decoding) or force **Software (CPU)** (`"videoDecoderMode": "software"` via `POST /settings`).

### Slow-waking RTSP cameras (`go2rtc`, battery cameras) time out or fail during startup

**Symptom:** Battery-powered cameras proxied via `go2rtc` take several seconds to wake up, send a single pre-roll still frame before pausing, return transient `404`/`503` responses, or fail on an unsupported RTSP audio track.

**Built-in RTSP Resilience & Diagnostics:**
- **Wake-up headroom:** For RTSP URIs (`rtsp://`, `rtsps://`, `rtspt://`), PiPup applies an instant-start buffer profile, enforces an effective minimum `mediaTimeout` of **20 seconds** (whenever `mediaTimeout > 0`), and uses a **5-second** TCP connect timeout so unreachable hosts fail quickly.
- **Automatic recovery:** Transient startup errors (`404`, `503`, early `EOFException`, socket timeouts, or mid-stream `STATE_ENDED`) are retried with bounded backoff up to `mediaRetries`. TCP transport falls back to UDP on RTSP `461` (*Unsupported Transport*), and audio track failures automatically retry with audio disabled.
- **Actionable `mediaError` diagnostics:** On failure or timeout, `/state` (`lastPopup.mediaError`) and the popup placeholder show the transport protocol (`TCP`/`UDP`), playback state, RTSP status code or root cause, and negotiated track codecs (with any `user:pass@` credentials redacted).

---

## 2. Background Service Reliability & Wake-Up Latency

### First popup after a long idle period is delayed or the service stops in standby

**Cause:** Android TV's Doze mode, App Standby Buckets, and aggressive OEM background killers can throttle or terminate background services when no popups arrive for a while.

**Recommended setup:**
1. Keep **Settings → Performance → Background Service → Service Keep-Alive** enabled (`serviceKeepAlive: true`, enabled by default). This runs an allocation-free 60-second heartbeat only while the screen is on and schedules a 15-minute `WorkManager` self-healing watchdog (without using a permanent overlay or `WakeLock`).
2. Grant the optional **Background Activity** permission (**Settings → Permissions → Background Activity**, or via ADB: `adb shell dumpsys deviceidle whitelist +nl.rogro82.pipup`). While Service Keep-Alive works without it as long as the Overlay permission is granted, exempting PiPup from battery optimization makes the `WorkManager` watchdog much more reliable under Doze and OEM power managers.
3. On **TCL Google TV** devices, also enable the **Vendor Optimizations** module (**TCL Keep-Alive**) and the `android:auto_start` AppOp documented in the [README](https://github.com/lapicidae/PiPup/blob/master/README.md#tcl-google-tv-stability).

---

## 3. Permissions & Sideloading on Android TV

Many Android TV builds omit standard Android settings screens for special permissions such as **Display over other apps** (`SYSTEM_ALERT_WINDOW`), **Install unknown apps**, or **Battery optimization**.

- Check **Settings → Permissions** inside PiPup to see which permissions are granted and whether a system settings screen is available on your device.
- When a settings screen is missing or blocked by the OEM firmware, use the ADB commands listed under [Sideloading in the README](https://github.com/lapicidae/PiPup/blob/master/README.md#sideloading).
