# Testing MyRec

Test the behavior a change can affect. A camera change needs a real camera;
a layout change does not need a fresh model download. Run commands from the
repository root.

See the [YouRec coverage map](QA-COVERAGE.md) for shared workflows and physical acceptance checks.

## Build first

```sh
./scripts/build.sh :app:testEditor :app:assembleDebug :app:assembleDebugAndroidTest
```

The pure editor suite checks source clocks, splits, copies, independent effect
state, transitions, restored editing sessions, recording-safe undo, track
movement, microphone identities, and camera capability selection. It needs no
phone. Storage and ZIP tests use isolated cache projects and need a device for
Android filesystem and JSON APIs; they do not need a camera or foreground UI.

The background kernels also have host comparisons for display-byte conversion
and sliding guided-filter moments:

```sh
python3 scripts/test-background-filters.py
cc -std=c11 -O3 scripts/test-background-color.c -o .build/background-color-test -lm -pthread
.build/background-color-test
```

## Choose a device suite

```sh
python3 scripts/test-device.py --serial SERIAL
python3 scripts/test-device.py --serial SERIAL --parity
```

For release QA alongside an existing install, use a separate package.
Build both debug APKs together. The runner checks the application IDs before
installing either APK. The temporary app uses its own files and permissions.

```sh
./scripts/build.sh -I scripts/qa.gradle :app:assembleDebug :app:assembleDebugAndroidTest
python3 scripts/test-device.py --serial SERIAL --isolated --responsive-layout
python3 scripts/test-remote-editor.py --serial SERIAL --package org.myrec.app.releaseqa
```

The remote check needs curl and ffprobe. It binds the test server to the
phone's loopback interface and forwards a temporary USB port. The client
pins the session certificate key and checks source frames, contact sheets,
duplicates, draft previews, audio and video in the audition, commit retries,
stale edits, splitting at the paused playhead, export and source integrity.
Use a fresh fixture store for each run. After QA, uninstall only the two
temporary packages created for the run, `org.myrec.app.releaseqa.test` and
`org.myrec.app.releaseqa`. Their fixtures and recordings are disposable.

The runner installs the app and test APK without clearing app data, grants
camera/microphone access, and stores evidence in `artifacts/`. Test project
metadata uses isolated cache folders. Recording and editor preferences use
separate files for each test session, including the microphone selection used
by voiceover. After the run, the app opens normal project storage and settings.
Recording checks create short fixture recordings.
Keep the test phone unlocked and MyRec in the foreground.

Use `--serial` or `ANDROID_SERIAL` to select a particular connected phone. The runner can
start its isolated activity through ADB when a device delays the instrumentation
launch. It first checks that the display is awake and the keyguard is unlocked.
It does not send wake/unlock commands or change the screen timeout.

The storage UI check deliberately makes its isolated `current` file unreadable
to exercise save Retry. The phone labels this step “Storage test · expected save
failure”. A warning in the MyRec log is expected during that step. The test
restores access, retries the save, and verifies the latest edit was retained.

| Option | Checks |
| --- | --- |
| `--effect-audit` | Every available spatial effect with non-neutral controls, moving-source time effects and zero intensity, Gaussian blur/linear strength, reference frame ratios/Black/Blur fill/colored horizontal flares, clean bars after rotation over another track with text above, legacy and typed schema persistence, portrait/landscape controls, live Letterbox/Blur recording and decoded export |
| `--background-effects` | Linear green/blue keying, border detection, clean plates, transparent fringes in ARGB/half float, real person inference, background fit/fill and loops, frozen foreground motion, deterministic matte seeks, −18 dB/keyed background audio, held-audio cut, owned assets and ZIP clocks, portrait/landscape apply/undo, live screen sampling, camera preview and recorded recipe/export |
| `--recorded-backgrounds` | Accepted-mask playback/export, reverse seeks and holds, split/undo/archive ownership, corruption, rejected/paused candidates, continuous background audio, live recording, fixed-canvas preview geometry through both starting orientations and live rotation with decoded tail export, mask analysis after paused camera rebuilds |
| `--background-hexagon` | Require the optional Hexagon build and a compatible phone. Measure 12 moving frames and compare masks with the CPU graph. |
| `--audio-performance` | With the three audio packs installed, compare CPU and WebGPU samples, frame times, interaction and worker failure. The benchmark explicitly runs GPU variants that normal editing avoids. |
| `--background-performance` | Camera startup before surface layout, scalar/native and compact-guide agreement, exact camera readback orientation, fresh frames under an opaque preview, matched frame/mask prefetch, GPU/CPU FP32 agreement and service-death recovery, warm timings and actual drawn portrait/landscape preview and recording frame rates |
| `--camera-assistance` | Rear and front pinch gestures, sensor zoom readback, actual face detection and manual-pan cancellation, gravity and Max angle preview, per-frame horizon crop through rear/front switches in preview and recording, HDR HLG preservation, portrait/landscape dual dividers/diagonal/shapes/reset, starting-picture gesture ownership across the diagonal, paused camera setup changes. Controlled GPU fixtures check no-face hold, mirrored panning, leveled edges, matching decoded movie pixels and reference diagonal coverage/opacity. |
| `--microphone` | Encoded AAC gain/stereo/priming, remembered input gain, portrait/landscape volume controls and clipping hold, one input across camera switches, read-failure recovery, SDR/HDR pause/resume, missing-audio pause/restart and one-minute SDR timing |
| `--responsive-layout` | Actual screen pixels for Projects headings with cards and after scrolling, portrait/landscape/portrait navigation, visible and hidden system bars, cutout and keyboard insets, five compact/tall screen sizes, unchanged project and recorder visibility |
| `--hdr-graphics` | Missing HDR graphics requirements despite camera/codec support, exact extension names, actual ten-bit EGL probe, and preservation of an existing context/framebuffer |
| `--hdr-color-parity` | Independent Log recovery equations, temperature/tint adaptation, O-Log interpretation, grading drafts and persistence, HDR/SDR preview/export agreement, native Log control probes, real P010 camera capture and ten-bit ramp/color-patch recording without external YUV textures |
| `--stabilization` | Actual 60 fps/VFR presentation times, held frames at trims/seeks, rejection of isolated moving foreground, rendered shake reduction, bounded crops and rotation, reference reuse through split/trim/speed/freeze/copy/history/ZIP, checked cache reuse/corruption/source replacement, Off and legacy stability, cancellation, decoded export with unchanged audio/duration/source, portrait/landscape inspector comparison/apply/cancel/remove |
| `--hdr-full` | Requires actual native ten-bit HDR decoding and Main10 HLG output. Checks a known ramp at 720p/1080p/4K and compares linear alpha, preview and decoded SDR/HDR exports for an animated SDR layer over HLG |
| `--hdr-pipeline` | Half-float headroom and grading, linear composition, synthetic P010 HLG code steps, consistent display conversion, inactive-HDR isolation, actual decoder precision gate, tagged Main10 export or explicit capability rejection, export controls |
| `--time-effects` | Actual VFR/B-frame index, backward/repeated seeks, linear Step Printing smear, source phase and animated-speed persistence/undo, source clocks and constant-rate audio pieces, stereo pitch, pause detection/padding across speed keys and exact export length, negative inversion |
| `--restoration` | Stereo/mono rational resampling, anti-aliasing, cancellation and file safety, checkpoint validation, actual 256-frame VoiceFixer inference, and full LavaSR/VoiceFixer mixer renders when speech fixtures are available |
| `--scene` | Optional eight-second landscape excerpt: import/frame index, random-seek time effects, half-speed picture/sound export; install the source at external-files `test-inputs/sicily-8s.mp4` first |
| `--audio-editing` | Reference Low-cut/EQ frequency response, neutral/headroom gain, stereo state across buffer sizes, mixer seeks, new-stage persistence/reset/undo and legacy stability; pitch/length/stereo and deterministic stretch/seek checks, cancellation, fade/censor persistence and archives, preview/export timing, MP4 AAC priming, tool apply/remove/undo in both orientations |
| `--movie-exports` | Saved picture timing and integrity, latest and previous movie actions, read-only sharing, edit/source/settings identity, same-size/timestamp changes, damaged receipts, HDR refusal and SDR retry/resume, codec checks, cancellation, verified replacement and gallery publication/reuse on API 29+ |
| `--export-timing` | Warm up the encoder, then time three 15.3-second H.264 exports at each of 360p and 720p. Check all 459 timestamps and seekable section starts. Compare the luma of 24 decoded 60 fps frames with the uncompressed render and save timings, PSNR and bytes in `artifacts/export-timing.json`. |
| `--covers` | Scoped chronological choices, refresh, full-resolution JPEGs through rotation, bounded 4K detail previews on first and cached loads, read-only provider metadata/bytes and traversal rejection, cancelled generation and unchanged edit history |
| `--originals` | Original access with unreadable/newer metadata, bounded path scanning, external symlinks/cycles, verified bulk copies and real Android Files folder permission/write/read/cleanup, duplicate names, failure/cancel cleanup, independent recovered projects and sidecars, failed-index recovery, review Start/End through rotation and append/undo, both orientations and picker cancellation |
| `--preview` | Continuous pinch, pan/reset, inspection without changing edits, Crop Inspect, immediate pause state, cancelled startup, actual draft EOF and replay |
| `--editor-performance` | EXIF-rotated panoramas, preview allocations, overlay and filmstrip reuse, source, graded and audio-only playback endings in full screen, on-screen SDR Surface playback and bitmap handoff, mixed-rate edited playback and the final frame after a burst of seeks |
| `--effect-contracts` | Linear RGB sampling, source-time parameters, fixed rendering order, old-project conversion, shared/per-clip drafts, source keys and A/B motion/history/ZIP transfer, channel pads and touch/accessibility, primary grading, film-color/Halation/Noir goldens and grain presentation clock, inspector controls in both orientations, Kaleidoscope wedge math/guide gestures; CUBE/Log, Dolly separation, RNNoise source stereo/tails, pause/subtitle/hold persistence and portrait/landscape workspaces |
| `--storage` | Persistent history/redo, typed capture recipes in originals/ledger/receipts/ZIPs, immutable revisions, bounded decoded history cache/private copies and changed/missing disk checks, read timing for 65 states × 15 clips, legacy upgrade, recovery indexes, future-schema refusal, save failure, independent copies, deletion safety, checksum relinking, staging cleanup, damaged-history repair and Record here/voiceover receipt recovery |
| `--archives` | ZIP checksums, source/history/redo assets, sidecars, missing/damaged media and checked relinking, unsafe paths, future versions, cancellation, no overwrite; native-only crop/mirror pixels, animated image opacity, placement/title composition, held-frame styling/audio offsets, generated Still joins, shared photo/overlay assets; nested/trimmed OTIO tracks and dissolve phase, actual document-provider tree copies, ambiguous media and changed/cancelled imports |
| `--tool-workspaces` | Start/Split/Tools/Export order, Text duration/tabs/apply/cancel, bundled font glyphs, title motion/outline/background export, LUT previews/comparison/favorites, saved/source-clock grade animation, imported source-crop animation edits with Cancel/Apply/Undo in both orientations; open Tools grid reflow and preservation of the Settings scroll position through rotation |
| `--showcase` | Reproduce the Colosseum landscape timeline and portrait Text/LUT screenshots from the documented clip in an isolated project store |
| `--storage-ui` | Project switching, portrait/landscape originals, actual Retry recovery, undoable unavailable-take removal, real paused capture, Record here insertion and undo protection |
| No option | Native image/audio calls, runtimes, persistence, decode/export, stabilization, composition, camera switching, pause/resume, AF, microphone labels, portrait recording |
| `--parity` | Portrait/landscape tools, drafts, cancellation, rotation, placement, volume, sliders, timeline, Settings, Animate controls |
| `--exports` | Transition pixels, person-isolation ranges, 720p/1080p/4K and longer multitrack export |
| `--speech` | RNNoise, offline Qwen transcription, automatic language detection, completed-section reuse with stable word identities, cancellation and invalid-input rejection. Requires the caption model |
| `--speech-hexagon` | Compare first and repeat Hexagon transcripts with CPU, check completed DSP operations and verify CPU recovery after stopping the speech process. Requires the caption model and a Hexagon build on supported hardware |
| `--studio` | Neural filters, order, ranges, mute, cache, cancellation, live changes, audio export; models required |
| `--gaps` | DeepFilterNet3/VoiceFixer inference, all neural ranges, multi-model order, camera inventory, Kaleidoscope/Widescreen pixels |
| `--orientation` | Asymmetric markers, four metadata rotations, different input sizes, real camera switches, frame orientation, AV timing |
| `--timeline` | Thumbnails scroll together across split boundaries; clip data stays unchanged |
| `--composition` | Encoded pixels for five dual layouts, round masks, swaps, normal framing, four rotations |
| `--camera-gaps` | Real concurrent capture, layout changes, pause/resume, timing, Main10 HLG metadata, HDR decode/SDR export, live effect ranges |
| `--live-rotation` | Window pixel checks while switching lenses, display rotation during one SDR, HDR, or dual take; UI reflow and saved-frame comparison |
| `--capture-controls` | Physical 1× and 2× zoom readbacks, duration swipe, teleprompter position through resize, record, pause and resume, toolbar, Camera settings and color/setup locks, lower-strip Layout, Mark/Pause positions, saved marks, torch, front-light width/color/opacity, custom Grid/Spectrum/RGB sheet with immediate persistence and close in both orientations, rounded border/resize, brightness restoration and saved-edge pixels, PiP movement/resize/swaps |
| `--media-editing` | Portrait/landscape copy/paste, horizontal overlaps and lower-card selection, release-position snapping, free scrubbing until release, snap targets and Off, frame/cut-aligned marks, minimum selection length and Move end, shared Snap to cuts/Tools preference across fresh activities, neighbor modes, long-press selection, stable Move rows, exact boundary picking, Cancel/Done, Placement, audio import and ordered mixed photo/video import/export, persistence, foreground pixels and decoded sound, real voiceover passes/audition/discard and rotation |
| `--playback` | Moving frames in a fifth take after seeking earlier takes |
| `--camera-preview` | All independent selfie preview/save mirror combinations in portrait/landscape, saved-switch lock during a take and Kaleidoscope framing |
| `--camera-entry` | Four Projects-to-Record transitions, fresh preview timestamps and Back during startup. Checks the black preview and red shutter with the camera held open before its first frame. Writes tap duration, time to controls, maximum UI gap and time to first live frame to `artifacts/camera-entry.json`. Saves no recordings. |
| `--camera-recovery` | Simulates transient and persistent Camera2 open failures on a phone with front and rear cameras. Checks live preview frames, fallback and cancellation on leaving capture. Saves no recordings. |
| `--capture-compatibility` | Cold camera and microphone startup, decoded SDR after a mid-take HDR request, fallback settings and Software HDR chart. If every camera supports native HDR, the settings test injects an unsupported capability and labels the result as simulated |
| `--capture-endurance` | Eleven-minute SDR take without user input, visible and awake recorder, pause/resume and marker, memory and thermal samples, full track timestamp continuity, AV drift, endpoint decoding and source checksum with cleanup of the test take |
| `--zoom-presets` | On a stationary phone with a detailed scene, measure two one-second 6× to 1× sweeps per stabilization mode in decoded 30 fps footage. Also check reversals and a five-second single tap |
| `--zoom-gestures` | Set duration through accessibility at 200% font size. Check parallel two-finger pans, combined pinches, composing before recording, hold and cancel, front landscape and both portrait cameras. Verify the sensor on release, midway and at rest, including HDR with stabilization where supported |
| `--zoom-cadence` | Recorded H.264 timestamps and Camera2 sensor timestamps through repeated rear-camera zoom presets, with a cadence report in `zoom-cadence.json` |
| `--capture-focus` | Cold start, tap-to-focus regions and focus boxes in both orientations, continuous focus during a take, recovery after sustained loss, reference peaking pixels and manual-focus recall. Inspect `focus-timing.csv` in the test app's external files for the tap, mode and focus states. These are camera reports. Verify sharpness separately with a chart at two distances |
| `--transition-parity` | 90 seeded neighboring transition edits, undo, redo, storage, style picker layout and accessibility, split framing, nine transition renders, picture and audio fitting, and Flash Cut at the chosen export frame rate |
| `--references` | Project delete/restore, cleanup review and cancellation, missing and damaged dates, stale confirmations, shared-media safety, project controls, mirror geometry, RGB offsets |
| `--new-ui` | Live effects sheet, Clear all, Widescreen, 4:5 crop, quarter turns |
| `--hdr-color` | Full/limited P010 patches through GL, C11, decoder, and Main10 encoder; primaries detection and sidecars |
| `--camera-start` | Window pixels, texture edges and decoded first frames during startup and restart |
| `--camera-quality` | Fit and Fill, advertised resolutions and rates, per-lens SDR and HLG, dual capture and incompatible lenses |
| `--capture-rates` | Selected 24/30/60 fps, immediate restart, decoder startup and displayed editor frames |
| `--capture-motion` | Front and rear switches, concurrent camera opening and layout timing |
| `--remaining-parity` | Streaming audio and recovery, deferred history, independent mirror axes, project lists and stabilization |
| `--text` | Text styles, placement and title rendering |
| `--existing-effects` | Editing and rendering existing effects |
| `--capture-cadence` | Compares live TextureView updates, per-lens Camera2 timestamps and saved 1080p30 presentation timestamps for single, dual, HLG, Software HDR, horizon, stabilization and lens changes. Writes `artifacts/capture-cadence.json`. |
| `--hdr-playback` | Plays and scrubs each moving HLG MP4 in `/sdcard/Android/data/org.myrec.app/files/hdr-preview-fixtures/` in the editor. Counts distinct displayed pictures during three seconds of playback and checks three separate seeks. Writes `artifacts/hdr-playback.json`. |
| `--hdr-scene` | SDR/HDR scene comparison and a direct HDR recording bypassing the compositor |

Use `--serial SERIAL` to select an attached phone. `--apk-directory DIRECTORY`
selects a pair named `app-debug.apk` and `app-debug-androidTest.apk` signed with
the installed app's certificate. This allows testing a phone with an existing
release installation without uninstalling its projects. The two APKs must share
a certificate. The responsive-layout suite checks hardware screenshots before
any software view draw, so a valid view hierarchy alone cannot pass the heading
visibility check. Tests use isolated projects and recording preferences.

Use `--current-project` only with `--playback`. It opens a read-only copy of the
active project in the isolated store. Other suites use fixtures.

The renamed app and test package are `org.myrec.app` and `org.myrec.app.test`.
Old `org.yourec.app` data is separate. Tests needing model downloads cannot
reuse that package's private model storage automatically.

For orientation, zoom and preview checks, leave the phone still in a lit scene with
asymmetric detail visible to both cameras. For HDR scene checks, keep the rear
lens clear. Encoded dimensions alone do not prove that the picture is upright.

For `--capture-focus`, aim the phone at a stationary, well-lit pattern.
On adjustable lenses the test changes the focus manually, switches back
to continuous focus and compares the central image gradients. A drop in
detail of at least 20% is needed to exercise recovery. The preview must
regain at least 85% of its initial detail within 2.5 seconds. A scene
without sufficient contrast is reported separately. On supported multi-lens
cameras, keep the same pattern centered at 6×. The median of five detail
readings after a tap must retain at least 85% of the pre-tap median.
Compare the focus
box with [YouRec's camera controls](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/YouRec/CaptureController.swift#L2905-L2911).
The box fades independently of the selected focus point.

Zoom presets need fine detail in the center of the image even at 6×. The
test registers adjacent pictures on the phone with normalized luma
correlation and subpixel alignment. It checks both scale and displacement
in both directions. If the central match fails, a second search averages
4×4 pixel blocks to cover larger shifts between lenses. That search needs
correlation above 0.85 in both directions. If it also fails, the test tracks
features in overlapping crops and requires at least six inliers each way.
All methods require the forward and reverse scales to cancel within 0.03
in log space.
It uses the motion limits in YouRec's
`scripts/check-preset-zoom.py`, which uses OpenCV optical flow. Each
widening must measure 5.5–6.5× over 0.7–1.1 seconds. Each step must have
a positive interval below 55 ms and a log magnification change no larger
than `ln(6) * 1.875 * seconds + ln(1.03)`. A missing sweep or a poor match
fails the measurement. Check the scene and repeat before drawing conclusions
about camera motion. A timing-only pass in `--zoom-cadence` cannot establish
a smooth change of magnification.

When checking zoom across Android devices, record the available lenses,
frame rate range and stabilization mode. Include single-lens and logical
multi-camera devices when available. Compare fixed-rate capture in bright
light with a variable-rate camera in dim light. Check both directions
across each available lens boundary. A distant flat subject helps separate
zoom from parallax. Repeat with a nearby subject to inspect the visible
shift in perspective.

`--composition` checks the zoom measurement with shifted portrait and
landscape patterns. At 30 fps it must accept a 10% widening and reject a
19.15% jump. It also supplies known frame timestamps at 24, 30 and 60 fps.
The encoder must preserve both real timestamps and fill a single missed
exposure even when the camera delivers the two buffers back to back.
Use `--capture-rates` to check the modes a phone actually records. Report
unavailable modes separately from successful recordings.

## Check HDR independently

```sh
ANDROID_SERIAL=SERIAL python3 scripts/check-hdr.py --device
```

This uses FFmpeg to inspect encoded patch values. Generate the fixture with
`scripts/hdr-fixture.py`. Optional `hdr-color-reference.png` and
`hdr-color-input.png` in the app's external-files directory exercise a known
camera interpretation; personal images are not committed fixtures.

## What a pass means

A passing suite verifies its Android checks. The `--parity` name denotes the UI
suite; it is not a pixel-equality test against iOS. A short clip is not a thermal
or quality benchmark. Physical accessories, calls/alarms, difficult masks, and
long recordings still need broader testing.

Local verification reports live in the ignored `artifacts/` directory. Match
their dates and APK hashes to the build being assessed; historical runs do not
certify a newer build.
Test-media provenance is beside the [fixtures](../app/src/androidTest/assets/README.md).
APKs, raw captures, logs, and the iOS checkout stay out of Git.

## Reliability acceptance

Run the capture endurance check on a physical phone with the recorder in the
foreground and at least 2 GiB free. Leave the phone awake in a lit scene and
keep USB connected until the endpoint decoding and checksum finish. The report
is `capture-endurance.json` in the app's external-files directory.

Build and install debug app and instrumentation APKs with a separate
`applicationIdSuffix`, such as `.releaseqa` from the isolated build above. Grant Camera and Microphone to
the isolated package before passing `--device-checks`.

```sh
python3 scripts/test-reliability.py --serial SERIAL --package org.myrec.app.releaseqa --device-checks
```

The device checks simulate Android's ringtone and call audio modes while
recording with the real microphone. Test both settings for Protect recording
audio. Answering a call must pause recording and require a manual resume.
Repeat with an incoming call before release on a separate test phone.

Use `--active-take` with the same isolated package to stop the process
during an active take and during a paused take in separate projects. Each
test restarts twice, checks there is exactly one recovered take and decodes
the picture and microphone audio. It needs a
foreground camera and granted microphone permission.

The controller stops the test process after the save is on disk and before
its index rename, while an unverified export section is rendering, and before
the verified replacement movie is published. After restart it checks the last
committed edit, the original hashes, single attachment of a finished take,
and reuse of the verified export sections. The suite also exercises a
34-minute timeline and a backgrounded capture. It injects `ENOSPC`, free-space
readings and thermal status into the isolated app. These checks exercise the
pressure responses without filling the phone or inducing hardware overheating.
The normal run targets the save and export transactions. The active-take run
uses new encoded sample journals. Recovery of older unfinished MP4 files
still needs separate testing.

The audio speed stage uses a stereo waveform-similarity overlap-add implementation
based on the [WSOLA method](https://www.isca-archive.org/eurospeech_1993/roelands93_eurospeech.html).
It uses no additional library. Device frequency and duration tests establish the
properties listed above; they do not establish perceptual equivalence to Apple's
time-pitch engine. AAC export measures its encoder's priming with a private prefix
and trims it through an MP4 edit; cross-check generated movies with an independent
decoder as well as Android's decoder.

The last source-decoder frame is retained. MP4 imports and thumbnail timing use
the movie presentation clock: Android 10's generic metadata duration can include
AAC preroll, even when its decoder correctly applies the MP4 edit list.

The effect-contract suite also checks independent RNNoise channels and final
partial-frame flushing, native CUBE interpolation and linear-light
strength, technical adjustments at zero strength, Apple Log viewing ramps,
Halation extraction/blur/flash goldens in SDR and half float, exact bypass and
algorithm identity, source-key persistence and all film-color inspector controls,
deterministic Dolly foreground protection, saved pause playback, source-owned
subtitle words, hold metadata and project asset/history/archive ownership. The
host editor suite tests speech-island bounds, word timing outside silence,
correction/regrouping, pause source clocks and linked tracks, reflected independent
stereo windows, checkpoint reuse and structural hold split/copy/undo.

`--studio` requires the existing verified LavaSR pack on the phone. It checks
real speech inference, filter order, scoped bypass, mute, cancellation, cache
reuse, preview restart and exported duration. Model loading verifies the pinned
SHA-256 values before inference. The window/cache tests use a supplied processor
as well, to isolate channel and boundary behavior from model quality. No full
Qwen recognition or imported Cinematic depth acceptance is claimed by these tests.

A successful capability-rejection test does not prove HDR encoding.
`--hdr-full` requires actual ten-bit decoding and Main10 HLG output. Check
supported sizes, distinct ramp codes, headroom, profile and color tags with an
independent decoder as well as Android. Keep numerical results and device/build
fingerprints in the local verification report.

Codec selection checks source/output sizes and tries compatible encoders.
Android 17 reports the foreground activity as `topResumedActivity`; the runner
recognizes that form so its ADB fallback cannot restart a running test session.
AAC checks include explicit decoder preroll handling and MP4 presented-duration
bounds. Older extractors express AAC edits as decoder delay/padding, while newer
ones can shift packet timestamps. The decoder retains the first path when
timestamps are nonnegative and avoids applying both paths to negative preroll.
The encoder's timing probe deliberately decodes the raw prefix. Check encoded
pitch, fade and censor timing independently with FFmpeg as well. The relevant platform behavior is in
[AOSP's MP4 extractor](https://android.googlesource.com/platform/frameworks/av/+/0da67bb0e7facf146be789e4c67afa4fc5788995/media/extractors/mp4/MPEG4Extractor.cpp)
and [ACodec's skip/cut handling](https://android.googlesource.com/platform/frameworks/av/+/9c318e64f58b11b1eda587a5d741d36d2511d42f/media/libstagefright/ACodec.cpp).

Imported depth needs an original Cinematic movie with its disparity track.
YouTube excerpts contain ordinary video/audio and cannot validate depth decoding.
The reference's real-depth integration tests require `YOUREC_CINEMATIC_FIXTURE`;
they skip without it. Synthetic maps test rendering separately from decoding.
The landscape excerpt used locally came from the user-supplied YouTube link;
it is kept under `.build/` and is not a redistributed test asset.

## Quantized captions

```sh
python3 scripts/test-gguf.py
cmake -S scripts/qwen -B .build/qwen-host -DCMAKE_BUILD_TYPE=Release
cmake --build .build/qwen-host --parallel 2
cc -std=c11 scripts/test-qwen-kernels.c -o .build/test-qwen-kernels -ldl -lm
.build/test-qwen-kernels .build/qwen-host/libqwen_asr.so
```

The GGUF tests exercise F32/F16/Q8_0/Q4_K decoding, packed six-bit scales and
minima, multiple blocks, truncated headers/data, invalid shapes, wrong model
architecture and unsupported types. The kernel probe compares parallel matrix
and convolution outputs against the runtime's scalar implementations, including
bias, odd dimensions and stride. Compile and run the same probe with the NDK/ADB
to exercise ARM64 NEON; maximum observed difference was below 0.000001.

A four-thread ARM64 comparison used the previous BF16 caption library and the
C11 Q4_K backend on the same audio, sequentially, without model-loading time:

| Audio | Duration | BF16 | Q4_K |
| --- | ---: | ---: | ---: |
| Existing speech fixture | 3.64 s | 13.29 s | 6.13 s |
| Existing JFK fixture | 11.00 s | 37.46 s | 11.93 s |
| Existing film dialogue | 6.86 s | 23.47 s | 7.09 s |
| FLEURS Italian test sample | 11.52 s | 50.55 s | 14.87 s |

Peak process RSS was approximately 2.5 GiB with BF16 and 1.3 GiB with Q4_K.
The change includes parallel float/NEON kernels as well as packed weights.
Italian, JFK and film-dialogue words matched BF16 after ignoring punctuation.
Both backends misrecognized the invented system name in the speech fixture,
with different spellings. A deterministic 10 dB white-noise version of the speech fixture also kept the
spoken sentence, with different proper-name errors on both backends (6.78 s Q4_K
versus 17.49 s BF16). These few samples do not establish corpus-wide WER,
speed on every phone, or equivalence to the iOS MLX backend.
The Italian sample is `test/10000151032537989529.wav` from
[google/fleurs, it_it](https://huggingface.co/datasets/google/fleurs/tree/main/data/it_it),
used locally for validation and not bundled in the application.

Run `scripts/prepare-model.py`, `scripts/install-model.py` and the device
`--speech` suite to check the complete mixer/resampler/JNI/checkpoint path.
The CPU caption runtime requires only libc, libdl and libm, and keeps
16 KB ELF alignment. The model download is 635,475,022 bytes including the
tokenizer. Previous BF16 files are retained rather than deleted during migration.

### Hexagon and editor measurements

On a OnePlus 15 (CPH2747, Hexagon v81), `--speech-hexagon` ran the 3.64 s
English fixture through the Q4_K adapter in two separate test sessions.
The first call includes loading the model. The accelerated first call also
starts the speech service and uploads weights. The repeat call reuses them.
Each accelerated call completed 3,471 Hexagon operations.

| Call | First session | Second session |
| --- | ---: | ---: |
| CPU, first call | 4.991 s | 5.073 s |
| Hexagon, first call | 1.874 s | 1.922 s |
| Hexagon, repeat | 1.160 s | 1.153 s |
| CPU after worker loss | 4.999 s | 4.991 s |

All calls returned the same transcript on this clip. In a separate comparison
with added noise, the backends spelled a name differently. Only v81 was
tested on hardware. The separate `--speech` suite includes the mixer, file
checks and checkpoints.

The editor test trims 7 ms from 30 fps footage on a 640 × 360, 60 fps
timeline. Mirror and Mono use the decoder Surface. PixelCopy checks that
the mirrored picture is grayscale. A four-second run delivered 120 Surface
updates with a longest gap of 58.3 ms. Mirror and Vignette use the bitmap
renderer. The same run delivered 240 bitmap updates with a longest gap of
33.3 ms. These counts
measure preview updates. A source frame can appear in multiple updates.

### Segmentation and audio on OnePlus 15

With the Hexagon build the app took a median 8.8 ms per mask on 12 moving
frames, including transfer, against 29.6 ms on CPU. The largest mean absolute
probability difference was 0.000050. The largest individual difference was
0.00259. A later run after sustained use took 9.1 ms on Hexagon and 33.3 ms
on CPU. `--background-performance` counts newly drawn bitmaps over ten
seconds per orientation and reads presentation timestamps from the saved
movies. The following measurements come from a sustained run with the
adaptive preview at a 384-pixel long edge. Recorded mask readback retained
its 512-pixel limit.

| Auto Background | Preview | Preview during recording | Saved movie |
| --- | ---: | ---: | ---: |
| Portrait, fps | 27.6 | 30.0 | 30.01 |
| Portrait, longest gap | 67.1 ms | 66.5 ms | 33.44 ms |
| Landscape, fps | 30.1 | 30.0 | 30.01 |
| Landscape, longest gap | 66.6 ms | 66.7 ms | 33.44 ms |

The 30 fps recording preview can still have uneven frame spacing. In a separate
build without Hexagon, Vulkan handled live preview and CPU handled mask
recording. Before adaptive sizing, the preview reached 21.9–22.7 fps before
recording and 17.1–21.6 fps during recording. Both movies averaged 30.01 fps.

The audio benchmark forces each backend to run on the same mono speech.
These times are the last two of three calls, excluding model load.

| Job | Audio per call | CPU | WebGPU |
| --- | ---: | ---: | ---: |
| Speech detail | 4 s | 266–269 ms | 194–196 ms |
| Studio restoration | 2.55 s | 4.07–4.11 s | 1.57–1.60 s |
| Noise reduction | 1 s | 205 ms, one thread | 3.12 s |

During Speech detail the longest UI callback gap was 16.7 ms. A simulated
interaction during a live GPU window ran 1 ms after its scheduled time and
caused the window to be recomputed on CPU. Terminating the service separately
also recovered the same CPU samples. Studio restoration produced a rendered
frame of 83.7 ms in this run, so normal interactive use stays on CPU.
The Android Neural Networks API on this device listed only `nnapi-reference`
(CPU). No DeepFilterNet3 NPU timing was obtained.

## Processing fidelity comparisons

Use a YouRec source checkout under `reference/YouRecApp`. With FFmpeg,
NumPy and host C/C++ compilers available, pass natural handheld clips to
`scripts/compare-stabilization.py`. It feeds identical decoded luma planes to
MyRec's camera tracker and YouRec's reference tracker and reports coverage and
centered transform differences on jointly tracked pairs. It also checks a hard
cut and a moving patch surrounded by a flat background. `--myrec-library` can
select a previously compiled tracker for a before/after comparison. Add
`--verify` to run the reference checkout's unchanged
`Tests/StabilizationMotionTests.cpp` against both implementations before
timing them. A C adapter converts the origin of the transform. The Android
tracker reports an inlier count only, so the ratio is printed as NaN.

`scripts/compare-restoration.py` takes a 48 kHz speech WAV, an output folder and
`--runtime` pointing to the host ONNX Runtime shared library. It uses the pinned
model directories from `docs/MODELS.md`, with NumPy, SciPy, SoundFile and the
matching Python ONNX Runtime available. It renders dry and processed examples
from clean, 8 kHz-sampled and clipped/noisy inputs, and measures errors before
level matching. The host and Android runs use the same PCM fixtures. Both model
paths use the same ONNX graphs. YouRec's checked-in C++ DSP
provides the comparison frontend and LavaSR crossover. VoiceFixer shares the
host resampler between paths to isolate inference and DSP differences.

For the Android source-processing comparison, place the generated
`device-inputs` WAVs in external-files `test-inputs/processing-fidelity` and
install both model packs. When scoped storage blocks files copied by ADB, use
the debuggable app's private `files/processing-fidelity` directory with the same
layout (`models/studio-lava-v1`, `models/voicefixer-256` and
`test-inputs/processing-fidelity`). From a local staging directory that contains
`models` and `test-inputs`, the debug package accepts:

```sh
adb shell run-as org.myrec.app mkdir -p files/processing-fidelity
tar -cf - models test-inputs | adb shell -T run-as org.myrec.app tar -xf - -C files/processing-fidelity
```

The `--restoration` suite writes 48 kHz interleaved stereo float PCM and a
source-hash/timing report under external-files `processing-fidelity-audio`.
The host WAVs are loudness matched for audition. The host numerical checks
cover the reference source DSP. Actual Core ML and Metal rendering require an
Apple-device comparison.
