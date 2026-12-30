# YouRec acceptance checks on Android

The reference is [YouRecApp at addcdece](https://github.com/antirez/YouRecApp/tree/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21).
The numbers below follow the 323 `func test…` declarations in
[EditorUITests.swift](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/Tests/EditorUITests.swift)
in file order, starting at 1. They include conditional hardware tests.
The table maps behavior to [Android suites](TESTING.md). A suite checks part
or all of a workflow. The last column records separate acceptance work.
Keep skipped checks visible in the report, including missing equipment.

Run `python3 scripts/check-qa-coverage.py --csv artifacts/qa-map.csv` with the
reference checkout present. It verifies the pinned Swift file, the sequence
of case numbers and the names of the Android suites. The CSV links each
method to its source. Use the actual instrumentation logs to assess coverage.

| Cases | Workflow | Android checks | Additional evidence to collect |
| --- | --- | --- | --- |
| 1 | Remote editing | `test-remote-editor.py`, editor tests | Approval and refusal on a second physical computer |
| 2–4 | Tablet editor | responsive-layout, media-editing | Large Android tablet, split screen, resizable window |
| 5–10 | Lens aperture and recording formats | camera-quality, capture-focus, zoom-gestures | Control and verify multiple apertures on a variable-aperture camera |
| 11–12 | Appearance and credits | references, package license check | Inspect credits on screen. Liquid Glass is Apple-specific |
| 13–15 | LUT and subtitle navigation | editor-performance, effect-contracts, speech | Selected frame through a LUT switch and transcript shortcuts |
| 16–25 | Camera startup, menus, Log and grading | camera-entry, camera-start, capture-controls, hdr-color-parity, existing-effects | Cold launch after changing color mode, large type, native Log hardware |
| 26–33 | Censor, export, backup, voice recording and help | audio-editing, archives, movie-exports, media-editing, tool-workspaces | External file provider round trip and large type |
| 34–45 | Live rotation, dual capture and effects | live-rotation, camera-gaps, capture-controls, effect-audit, new-ui | Inspect clipping with a narrow display |
| 46–53 | Subtitles, transcript, generation | speech, speech-hexagon, parity | Drag each axis, copy a marked transcript and interrupt generation from the UI |
| 54–73 | Camera pairs, shapes, front light and follow | camera-assistance, capture-controls, composition, camera-preview | Actual face in motion at 2×, lighting changes, additional camera pairs |
| 74–86 | Recovery, storage pressure, timeline and Record | storage, storage-ui, originals, movie-exports, capture-controls, test-reliability.py | Real low-space replacement, call or alarm during a recording |
| 87–103 | Audio gestures, processing and waveforms | audio-editing, restoration, studio, audio-performance, media-editing | Repeated off-center swipes during playback |
| 104–111 | Horizon, projects, deletion and selfie | camera-assistance, camera-preview, orientation, editor tests | Physical edge and upright text chart |
| 112–125 | Links, clipboard, cuts and filmstrip | media-editing, timeline, editor-performance, editor tests | Rapid edits during playback on a long captioned timeline |
| 126–145 | Move, overlap, snap and placement | media-editing, preview, editor tests | Repeated off-screen drags with fractional frame rates |
| 146 | Imported Cinematic depth | Check ordinary video import | Apple depth editing depends on the source format and platform |
| 147–174 | Backgrounds and visual effects | background-effects, recorded-backgrounds, effect-audit, existing-effects, effect-contracts, tool-workspaces | Inspect matte edges in motion, low-light scenes and live effect timing |
| 175–184 | Transitions and settings | transition-parity, parity, capture-controls, editor tests | Verify help on a narrow device |
| 185–199 | Pauses, photos, movie insertion and relinking | time-effects, media-editing, tool-workspaces, originals, archives | Cancel an external picker and relink a missing overlay |
| 200–208 | Playback and inspection | playback, preview, editor-performance | Rapid pause and resume through orientation changes |
| 209–226 | Crop, image, keyframes and trimming | preview, effect-contracts, media-editing, tool-workspaces, editor tests | Drag handles across cuts and compare inspector endpoints |
| 227–241 | Titles, custom duration, fonts and looks | text, effect-contracts, tool-workspaces | Import through the system font picker and verify removal from Settings |
| 242–251 | Speed, stabilization and audio strip | time-effects, stabilization, audio-editing | Cancel a long stabilization and rotate with large text |
| 252–261 | Flip, marks, menus and microphone priority | capture-controls, capture-motion, microphone, capture-rates | Disconnect and reconnect a preferred external microphone |
| 262–282 | Pinch, pan, preset zoom and duration | capture-controls, zoom-cadence, zoom-presets, zoom-gestures, camera-assistance | Visually compare the wider live picture and recording with effects and peaking active |
| 283–291 | Focus, peaking, audio comparison, portrait fit | capture-focus, camera-preview, audio-performance, preview | Fixed-focus device and a cut while audio is processing |
| 292–297 | Teleprompter and audio interruptions | capture-controls, microphone, test-reliability.py | Appearance after a cold launch, physical notification interruptions |
| 298–305 | Output format, interruption, sharing and saving | movie-exports, exports, test-reliability.py | Listen for completion and open the result in another app |
| 306–308 | Recently deleted and retention | references, storage | Check cleanup again after process restart |
| 309–311 | Cover picker | covers, editor-performance | Open the shared full-resolution file in an external viewer |
| 312–320 | Catalogue, project import and action layout | movie-exports, archives, storage-ui, references, responsive-layout | Large text, different navigation modes, picker permission denial |
| 321–323 | Audio fades and undo history | audio-editing, storage-ui, editor tests | Reopen after a process restart and compare the audible result |

## Targeted regression checks

* `new-ui` taps the top padding of Color & style and Color Correction in
  both orientations at normal and double text size (41–42).
* `camera-assistance` requests front-camera face following at 2× with and
  without stabilization and verifies manual pan cancellation (67–68).
  `capture-focus` checks that peaking appears over live monochrome video
  on the front camera and disappears when switched off (286). It also
  measures lens recovery, tap location, the lifetime of the focus mark
  and whether changing the crop clears the previous metering area.
* `capture-controls` exercises off-center shutter and swap taps (86, 252–253),
  long-press help without toggling stabilization (181), the temporary zoom
  hint (281), seeking the timed teleprompter while recording (295), the
  Do Not Disturb guide and the recording audio settings (296–297).
* `editor-performance` samples both sides of a graded or captioned cut
  immediately after splitting, during the rebuild and after undo (117–118).
  It also checks the three playback-ending fixtures at 100 ms after stopping,
  in full preview, on previous and next edit and after replay. These three
  playback tests are separate from the numbered editor scenarios.
* `tool-workspaces` checks large-text pause controls, accessible crop zoom
  and effect range navigation (189, 221, 223). `media-editing` cancels Add
  video at a cut in both orientations (194). `text` saves and reuses a
  grouped title look and applies a saved title with a collection font to a
  second project's captions after removing the library entry (237, 240).
* `zoom-gestures` and `zoom-presets` exercise physical front and rear
  cameras and use independent sensor and saved-picture checks (262–282).
  Check two-finger pans at 2×, combined pinch and pan, landscape and
  portrait previews, and a double tap with the duration set to Instant.
  See [Testing](TESTING.md) for the scene, measurement method and limits.
* `movie-exports` checks that the completion sound is requested when share
  and save become available and that reusing a render does not repeat it.
  The gallery test decodes both published copies (302, 303, 305).
* `test-reliability.py --device-checks` simulates ringing with audio
  protection on and off, followed by a call that requires manual resume.
  `--active-take` externally stops the isolated
  process while recording and while paused (85). Inspect hardware skips
  separately from passing assertions.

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
