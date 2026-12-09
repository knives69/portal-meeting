<p align="center">
  <img src="icon.png" width="112" alt="Portal Meeting icon" />
</p>

# Portal Meeting (`dev.portal.meeting`)

Turn a **Meta Portal / Portal+** (`aloha`, Android 9) or **Meta Portal TV** (`ripley`) into a low-latency PC webcam for **Zoom, Meet, Teams, TeamViewer, and OBS Studio** over USB (`adb forward`) or Wi-Fi — **zero root / zero `uid 0` required**.

### Tested Devices
- **Meta Portal+ (`aloha`)** — confirmed working
- **Meta Portal TV (`ripley`)** — confirmed working (reported by XDA community)

## Features
- **720p @ 30 fps Smart Camera**: Uses Meta's AI-tracking `Device 0` (`1280×720`) with hardware dewarp.
- **Real Portal Microphone**: 48 kHz mono `AudioRecord` (`VOICE_COMMUNICATION` hardware AEC or raw `MIC`), exposed via RTSP AAC and HTTP WAV.
- **30 fps GPU Virtual Backgrounds & Blur**: OpenGL ES 2.0 compositor (`GlCompositor`) + MediaPipe `selfie_segmenter_landscape.tflite` (`SegmenterEngine`) with dynamic synchronized ROI crop, motion-adaptive temporal EMA/hysteresis, and 3×3 colour-guided joint bilateral edge smoothing, live switching between `Off`, `Blur`, 10 static backgrounds (`bg_01`–`bg_10`), and **4 animated GPU shader backgrounds** (`Neon Grid`, `Space Warp`, `Bokeh Studio`, `Sky Clouds`) with zero camera restart.
  - *Want higher vertical mask detail?* Check out the [`variant/256x256`](https://github.com/knives69/portal-meeting/tree/variant/256x256) branch using `selfie_segmenter.tflite` (`256×256` square input, ~30 fps render / ~17 fps segmentation vs ~31 fps / ~25 fps on `main`).
- **Dual Streaming Protocols**:
  - **RTSP** (`rtsp://<portal-ip>:8554/stream`): Hardware Qualcomm Venus H.264 (`1280×720 @ 30 fps`) + AAC (`TCP interleaved` for `adb forward` + `UDP unicast`), async per-client queues.
  - **HTTP** (`http://<portal-ip>:8080/`): `/video` (MJPEG `640×360 @ 15 fps`), `/shot.jpg` (`640×360`, shares the 4-slot video pool), `/audio.wav`, `/status`, `POST /api/config` (requires `X-Portal-Request: 1` + per-device `X-Portal-Token` and IP/`.local`/`localhost` `Host` header), and browser control panel.
- **On-Demand Standby**: Automatically closes camera & mic 8 seconds after all clients and preview disconnect (0% idle CPU).

> **Security Note:** Video/audio streams (`/video`, `/shot.jpg`, `/audio.wav`, and RTSP `:8554`) are unauthenticated on the LAN by design for plug-and-play compatibility with OBS, VLC, and browsers, and the web dashboard (`/`) embeds the per-device token used for `/api/config`. Use only on trusted local networks or over USB (`adb forward`).

## Quick Install (ADB, zero root)

```bash
adb install -r -g portal-meeting.apk
adb shell pm grant dev.portal.meeting android.permission.CAMERA
adb shell pm grant dev.portal.meeting android.permission.RECORD_AUDIO
adb shell appops set dev.portal.meeting CAMERA allow
adb shell appops set dev.portal.meeting RECORD_AUDIO allow
adb shell am start -n dev.portal.meeting/.MainActivity
```

### USB Tunneling (for OBS / PC)
```bash
adb forward tcp:8088 tcp:8080
adb forward tcp:8554 tcp:8554
```
- **OBS Media Source (RTSP)**: `rtsp://127.0.0.1:8554/stream` (or `rtsp://<portal-ip>:8554/stream` over Wi-Fi)
- **Browser / MJPEG**: `http://127.0.0.1:8088/video`

## Build from Source (Zero Gradle)

```bash
./scripts/fetch-deps.sh
./scripts/build.sh
```

## Verification (`v2.7.0`)
- **`portal-meeting.apk` SHA-256:** `0a7f1d901958e7da836beb692b906cc564409e59cc6f7ec4921c8ad8c784ad80`
- **Signing cert SHA-256:** `e094cdc2aea74f3f980b157f96c5e69e85ffe5d680f38ed728ca3ff606208281` (`CN=Android Debug`)

## Credits & Acknowledgements
- **[moonubhunter/portal-tv-webcam](https://github.com/moonubhunter/portal-tv-webcam)** — Original Meta Portal PC webcam philosophy, Camera2/MJPEG baseline, and USB/OBS workflow.
- **[sgranman/portalsnap](https://github.com/sgranman/portalsnap)** — MediaPipe `selfie_segmenter_landscape` CPU segmentation pipeline, temporal EMA/hysteresis smoothing, and OpenGL ES 3×3 colour-guided joint bilateral mask composite shader.
- **[letmaik/meeting-backgrounds](https://github.com/letmaik/meeting-backgrounds)** — Virtual meeting background images (`bbc_joy_of_sets`, `pixar`, `fox_animation`, `iwm`).
- **[Google MediaPipe Tasks Vision](https://developers.google.com/mediapipe)** — On-device `ImageSegmenter` (`com.google.mediapipe:tasks-vision:1.0.0`) and `selfie_segmenter_landscape.tflite`.
