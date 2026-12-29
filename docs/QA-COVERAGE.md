# YouRec acceptance checks on Android

The reference is [YouRecApp at addcdece](https://github.com/antirez/YouRecApp/tree/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21).
The numbers below follow the 323 `func test…` declarations in
[EditorUITests.swift](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/Tests/EditorUITests.swift)
in file order, starting at 1. They include conditional hardware tests.
The table maps behavior to [Android suites](TESTING.md). A suite checks part
or all of a workflow. The last column records separate acceptance work.
Keep skipped checks visible in the report, including missing equipment.

| Cases | Workflow | Android checks | Additional evidence to collect |
| --- | --- | --- | --- |
| 1 | Remote editing | `test-remote-editor.py`, editor tests | Approval and refusal on a second physical computer |
| 2–4 | Tablet editor | responsive-layout, media-editing | Large Android tablet, split screen, resizable window |
| 5–10 | Lens aperture and recording formats | camera-quality, capture-focus | Variable-aperture camera and per-lens readback |
| 11–12 | Appearance and credits | references, package license check | Inspect credits on screen. Liquid Glass is Apple-specific |
| 13–15 | LUT and subtitle navigation | editor-performance, effect-contracts, speech | Selected frame through a LUT switch and transcript shortcuts |
| 16–25 | Camera startup, menus, Log and grading | camera-entry, camera-start, capture-controls, hdr-color-parity, existing-effects | Cold launch after changing color mode, large type, native Log hardware |
| 26–33 | Censor, export, backup, voice recording and help | audio-editing, archives, movie-exports, media-editing, tool-workspaces | External file provider round trip and large type |
| 34–45 | Live rotation, dual capture and effects | live-rotation, camera-gaps, capture-controls, effect-audit | Tap the edges of effect cards with enlarged text |
| 46–53 | Subtitles, transcript, generation | speech, speech-hexagon, parity | Drag each axis, copy a marked transcript and interrupt generation from the UI |
| 54–73 | Camera pairs, shapes, front light and follow | camera-assistance, capture-controls, composition, camera-preview | Front face at 2×, lighting changes, additional camera pairs |
| 74–86 | Recovery, storage pressure, timeline and Record | storage, storage-ui, originals, movie-exports, capture-controls, test-reliability.py | Real low-space replacement, call or alarm during a recording |
| 87–103 | Audio gestures, processing and waveforms | audio-editing, restoration, studio, audio-performance, media-editing | Repeated off-center swipes during playback |
| 104–111 | Horizon, projects, deletion and selfie | camera-assistance, camera-preview, orientation, editor tests | Physical edge and upright text chart |
| 112–125 | Links, clipboard, cuts and filmstrip | media-editing, timeline, editor-performance, editor tests | Rapid edits during playback on a long captioned timeline |
| 126–145 | Move, overlap, snap and placement | media-editing, preview, editor tests | Repeated off-screen drags with fractional frame rates |
| 146 | Imported Cinematic depth | Check ordinary video import | Apple depth editing depends on the source format and platform |
| 147–174 | Backgrounds and visual effects | background-effects, recorded-backgrounds, effect-audit, existing-effects, effect-contracts, tool-workspaces | Inspect matte edges in motion, low-light scenes and live effect timing |
| 175–184 | Transitions and settings | transition-parity, parity, editor tests | Large type and long-press help on a narrow device |
| 185–199 | Pauses, photos, movie insertion and relinking | time-effects, media-editing, originals, archives | Cancel an external picker and relink a missing overlay |
| 200–208 | Playback and inspection | playback, preview, editor-performance | Rapid pause and resume through orientation changes |
| 209–226 | Crop, image, keyframes and trimming | preview, effect-contracts, media-editing, editor tests | Drag handles across cuts and compare inspector endpoints |
| 227–241 | Titles, custom duration, fonts and looks | text, effect-contracts, tool-workspaces | Device font picker and reuse of a saved look in another project |
| 242–251 | Speed, stabilization and audio strip | time-effects, stabilization, audio-editing | Cancel a long stabilization and rotate with large text |
| 252–261 | Flip, marks, menus and microphone priority | capture-controls, capture-motion, microphone, capture-rates | Disconnect and reconnect a preferred external microphone |
| 262–282 | Pinch, pan, preset zoom and duration | capture-controls, zoom-cadence, camera-assistance | Front and rear timed pinch, stabilized HDR, inspect actual magnification between lenses |
| 283–291 | Focus, peaking, audio comparison, portrait fit | capture-focus, camera-preview, audio-performance, preview | Fixed-focus device, cut while processing, peaking over a live effect |
| 292–297 | Teleprompter and audio interruptions | capture-controls, microphone | Appearance after a cold launch, physical notification interruptions |
| 298–305 | Output format, interruption, sharing and saving | movie-exports, exports, test-reliability.py | Listen for completion and open the result in another app |
| 306–308 | Recently deleted and retention | references, storage | Check cleanup again after process restart |
| 309–311 | Cover picker | covers, editor-performance | Open the shared full-resolution file in an external viewer |
| 312–320 | Catalogue, project import and action layout | movie-exports, archives, storage-ui, references, responsive-layout | Large text, different navigation modes, picker permission denial |
| 321–323 | Audio fades and undo history | audio-editing, storage-ui, editor tests | Reopen after a process restart and compare the audible result |

## Additional release checks

* Run `:app:testEditor` and the Android `transition-parity` suite. The seeded
  regressions exercise 2,000 retimed linked splits with removed pauses and
  90 neighboring transition edits. Keep the trial and seed on failure.
* Check the end of playback after seeking and after editing with `playback`,
  `preview` and `editor-performance`. Android dual-camera inset tests exercise
  dragging, resizing, swapping and saved pixels. Desktop screen capture
  and macOS window behavior are separate platform features.
* Follow [camera acceptance](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/docs/CAMERA-QA.md).
  In a separate test install, reproduce the problem on the same physical
  camera before and after the change. Use asymmetric markers at all four
  edges and readable upright text. Record the input dimensions, rotation,
  preview crop and mirror state, then compare the displayed preview with
  decoded frames at the start, middle and end. Include supported SDR and
  HLG modes at 1080p and 4K. Exercise the visible controls while idle,
  recording, stopping, restarting and leaving capture.
* Run `capture-endurance`, the interruption checks, the native numerical
  comparisons and the model checks described in [Testing](TESTING.md).
  Record the build hash, phone, API level, supported formats, timing,
  skipped checks and fixture provenance. Keep personal media out of reports.
* Check the same layouts on Android 15 and later and on an older Android
  device. Show and hide the bars and keyboard, rotate both ways and try
  gesture and three-button navigation. Verify controls clear the cutout
  and the last row remains reachable. Check the optimized APK and bundle
  as well as the debug installation.
