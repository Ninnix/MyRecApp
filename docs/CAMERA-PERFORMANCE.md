# Camera and playback checks on OnePlus 15

These short runs used a OnePlus 15 (CPH2747, Android 17) and an isolated
debug installation. Exposure, driver scheduling, refresh rate and temperature
can change the results.

## Recording quality and preview on 29 December 2026

The `--camera-start` test switches between Fit and Fill, starts recording,
and inspects the texture separately from the controls. Before the fix,
the top 10 rows and rightmost 10 columns of a 64 × 64 sample were black
at 1080p. The same bands persisted after pressing Record. Android had reset
the texture buffer to the view size while the renderer still used 1080 × 1920.

After the fix all four edges contained picture in 32 checks across 14
recordings in two runs. No black frames appeared in 1,967 samples of the
window center. The first eight decoded frames of each movie contained picture. Run
this check with the camera pointed at a lit scene.

The `--camera-quality` test reads dimensions, color tags and video timestamps
from each saved file. The table shows one run, using about 2.5 seconds per
mode after startup. Single-camera timings also use Camera2 sensor timestamps.

| Selected mode | Sensor fps (SDR / HLG) | Saved SDR fps | Saved HLG fps |
|---|---:|---:|---:|
| Rear 1080p30 | 30.01 / 30.01 | 30.01 | 30.01 |
| Rear 1080p60 | 60.01 / 60.01 | 60.01 | 60.01 |
| Rear 4K30 | 30.01 / 30.01 | 30.01 | 30.01 |
| Front 1080p60 | 58.54 / 58.54 | 58.53 | 58.53 |
| Dual 1080p30 | — | 29.36 | 29.61 |

The front camera's longest saved interval was 17.18 ms. The two-camera
composite had intervals up to 47 ms. An earlier run reached 30.01 fps in
both dual modes. All HLG files reported HEVC Main10, BT.2020, HLG transfer
and limited range. SDR used H.264 and BT.709. The regular camera sessions
offered 4K at 30 fps on the rear camera. No 4K60 option was available.

## Retest on 20 December 2026

At 1080p30 SDR, ordinary switching now keeps the outgoing sensor live while
the replacement starts. This needs an advertised camera pair and a driver
that allows both sessions to overlap. Other combinations can still have a
gap. The interval between saved frames measures continuity. The new view
can take longer to appear after tapping the switch.

| Two runs with four switches each | Longest preview interval | Longest saved interval |
|---|---:|---:|
| Ordinary front and rear | 44.5–55.1 ms | 38.7–38.9 ms |
| Fast flip with both cameras already open | 56.0–78.1 ms | 37.3–66.5 ms |

Neither ordinary run had a missing recording period. Fast flip had one
missing period in the second run. It remains useful for changing views
without waiting for a sensor to start.

| Rear camera at 1080p SDR | Camera fps | Preview fps | MP4 fps | Editor fps |
|---|---:|---:|---:|---:|
| 24 | 24.00–24.01 | 23.96–23.98 | 24.01 | 24.13–24.20 |
| 30 | 30.01 | 29.94–30.08 | 30.01 | 30.01–30.08 |
| 60 | 60.01 | 59.83–60.07 | 60.01 | 59.92–60.15 |

The two five-second 60 fps samples each had 300 preview updates. Individual
preview intervals still reached 33.8 ms. The longest saved interval was
16.8 ms. Frame counts can differ by one at the observation boundaries.

The first take in each process began after the preview was ready. The first
recorded frame arrived in 159–166 ms, including 25 ms polling. Across all
six captures, saving took 117–146 ms and the stop handler took 0.8–1.5 ms.
The largest difference between presented audio and video durations was
0.1 ms. The rapid restart test decoded both ends of both recordings.

With Auto Background, the portrait and landscape previews averaged
30.0 fps before and during recording. The longest interval between preview
updates was 67 ms. The longest interval in the four saved movies was
33.8 ms. Hexagon ran inference while a CPU worker prepared the backdrop.
The live preview can lower its working edge to 320 pixels. The recording
keeps its existing mask resolution.

## Earlier measurements from 17 December 2026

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
for setting up a pair opens both devices before configuring either session.
MyRec still asks for a pause to enter the full two-camera layout. An ordinary
switch now tries the shorter overlap described above.

### Frame rates and button latency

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
