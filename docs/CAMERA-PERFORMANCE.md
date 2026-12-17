# Camera and playback checks on OnePlus 15

Measured on 17 December 2026 using a OnePlus 15 (CPH2747, Android 17) with an
isolated debug installation. The measurements below are short runs. Exposure,
driver scheduling, refresh rate and temperature can change the results.

## What to use while recording

For a front/rear cut without closing a camera, choose **Camera settings →
Fast flip · Use both cameras** before recording. Use Swap to change the visible
camera. Use Layout to add the second view and Solo to return to a single view.
Both cameras remain active. Disable **Use two cameras** to release the other
one. The OnePlus supplied two 1920 × 1080 inputs at 30 fps.

| Operation | Longest preview interval | Longest saved interval |
|---|---:|---:|
| Four ordinary single-camera switches | 416–417 ms | 400–413 ms |
| Four Fast flip switches | 50–52 ms | 33.4 ms |
| 18 layout changes including Solo | 66–67 ms | 33.4–46.6 ms |

The table gives the range of maxima from two runs. A normal 30 fps interval
is 33.3 ms. No saved interval reached 1.5 times that period during Fast flip
or layout changes. The layout preview fell two frames short in one run.
Preparing the pair initially left the last picture visible for 0.5–0.6 seconds.
The longest UI interval during that setup fell from 150 ms to 17 ms.
The [Camera2 concurrent camera sequence](https://developer.android.com/reference/android/hardware/camera2/CameraManager#getConcurrentCameraIds())
requires closing configured cameras and opening both devices before configuring
either session. MyRec keeps that operation outside an unpaused recording.

## Frame rates and button latency

Two consecutive runs with the selected preview timing gave the following
ranges. All clips used the rear camera at 1080p SDR. The session stayed open
while switching between frame rates.

| Requested fps | Camera fps | Preview fps | MP4 fps | Editor fps |
|---|---:|---:|---:|---:|
| 24 | 24.00 | 24.01 | 24.01 | 24.15 |
| 30 | 30.01 | 29.97–30.11 | 30.01 | 30.06 |
| 60 | 59.26 | 57.13–57.31 | 59.26 | 59.12–59.62 |

At 60 fps the two preview runs were 14 and 13 frames short of the nominal
five-second target. The input and MP4 were each four frames short, with no
video interval longer than 17 ms. The longest 60 fps preview interval was
45.9 ms. At 30 fps the preview reached 57.4 ms even though its average was
close to the target. A steady average does not guarantee evenly spaced updates.
Zoom tests varied between zero and two missing intervals, also observed in
the camera timestamps.

In a separate 30 fps check, the dual-camera SDR preview averaged 29.18 fps
with a longest interval of 66.7 ms. The saved video averaged 30.06 fps with
a longest interval of 33.4 ms. Rear stabilization, horizon leveling, HDR
and HDR with horizon leveling each recorded at 30.01 fps with no missing
intervals in that run.

| Record control | Before preparing encoders | With prepared encoders |
|---|---:|---:|
| Start, UI thread | 72–134 ms | 10–23 ms |
| Stop, UI thread | 332–399 ms | 1–2 ms |

The first frame advanced the recording clock about 100–185 ms after the tap,
including test polling. Saving took 321–717 ms and ran in the background. An
immediate restart produced two separate clips with decodable first and last
frames. Presented audio and video track durations differed by at most 0.2 ms.
The test reads the MP4 track durations because AAC packets include padding.

## Source comparison

The reference was the local YouRec source at `addcdec`. No iPhone was used.

- `CaptureController.swift` prefers continuous autofocus and meters a tapped
  region. MyRec keeps continuous video AF, uses single-shot AF on a tap when
  supported and returns to continuous operation. Metering now follows the
  selected pane. On one rear-camera tap, Camera2 reported a scan at 228 ms and
  lock at 394 ms. A lock report cannot establish optical sharpness in every scene.
- `MultiCameraCapture.swift` targets 1080p at 30 fps and prefers low-latency
  stabilization. MyRec checks the concurrent combination and uses the Android
  stabilization modes the camera advertises. Neither platform's stabilization
  performance can be inferred from the other's settings.
- `CaptureSegmentWriter.swift` requests one-second keyframes, no frame
  reordering, H.264 for SDR and 10-bit HEVC for HDR. MyRec already used these
  settings. At 30 fps the reference requests six bits per output pixel per
  second and MyRec requests eight. MyRec now doubles its target at 60 fps
  within codec limits. This can increase file size. Bit rate alone cannot
  measure image quality.

## Repeating the checks

Use `scripts/test-device.py --capture-rates` for 1080p capture, rapid restart
and playback of the same clips. Use `--capture-motion` for ordinary lens
changes, opening a pair, Solo swaps and layout changes. The test runner writes
the corresponding JSON reports under `artifacts/`. `--zoom-cadence` compares
sensor and file timestamps during repeated zooms. `--capture-focus` exercises
tap metering, recovery, lock, manual focus and peaking.

The tests use sensor exposure timestamps, MP4 video presentation timestamps,
camera TextureView updates and changes to the editor's visible video texture
on display callbacks. These measure different stages. UI refresh alone cannot
establish video cadence. The editor check uses plain SDR footage without
effects. The sensor and file samples span five seconds after startup. The
editor observation spans four seconds. The reported shortfall counts the net
difference from the selected rate. A long interval followed by a short one
may leave that count unchanged.
