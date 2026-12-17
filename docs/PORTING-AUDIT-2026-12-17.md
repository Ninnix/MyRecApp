# MyRec and YouRec mobile parity, 17 December 2026

## Changes after the audit

The original findings below apply to MyRec `ac29bd8`. The follow-up used a
separate test installation on the same OnePlus 15. Test media includes known
tones, silence, opposing color patches and a synthetic disparity map. Project
tests inspect JSON and include round trips with the Android payload removed.
No iPhone was used.

| Area | Follow-up |
| --- | --- |
| Imported sound | Select one enabled alternate per movie track group, combine independent tracks and include center and surround channels in stereo. New PCM and movie cache keys prevent reuse of affected exports. Uncompressed AIFF and AIFF-C use a dedicated reader. |
| Short auditions | Seek into ordinary clips and stop at the required source window with decoder preroll. Speed changes, pause maps, frozen audio and neural processing still need source context. |
| Gain and waveforms | Commit a waveform drag as one scoped edit. Discard its draft on cancellation. Draw signed peaks after processing. Automatic pause review uses RNNoise speech scores, room tone and onset checks. |
| Validation | Split overlapping audio chains into disjoint regions. Check gain and filter bounds before publishing the archive, including undo and redo. Give a photo separate source and overlay names and verify both entries. The full MyRec ZIP remains available for gains above +12 dB. |
| Exchange | Preserve pre-mute levels, known model recipes, static palettes, supported original recording effects and the oval bokeh setting. The writer uses the export time for the new container and file dates for sources. |
| Workflow | Review a batch of videos and photos in order before creating a project. Use Tools → Range, hold a clip edge to trim or hold an effect for timing, navigation and scope. Playback includes 2.5×. |
| Color and depth | Save or lock quantization palettes, choose ordered 4×4 or 8×8 dithering and retain face detail. Labeled normalized depth and disparity video tracks drive oval bokeh and Dolly Zoom. A synthetic foreground stayed sharp and the exported background was visibly defocused. |
| Dialogs | The Android 10 and newer theme now inherits the editor dialog style. Device screenshots cover linking, range editing, import order and discarding a recording. |

### Verification

The host editor suite passed 243 checks. The final OnePlus regression run
passed 210 checks across ten suites. A separate HDR and camera run passed
15 checks earlier in the follow-up. The regular debug APKs built successfully.
Android lint completed with 0 errors and 210 warnings. The isolated test
packages were removed after the run.

| OnePlus suite | Passed |
| --- | ---: |
| Media editing | 32 |
| Archives | 42 |
| Audio editing | 19 |
| Effect audit | 14 |
| Effect contracts | 47 |
| Time effects | 7 |
| Movie exports | 14 |
| Preview | 8 |
| Tool workspaces | 16 |
| Responsive layout | 11 |
| HDR color and camera | 15 |

The automated tests click the confirmation buttons on a short timer. In the
app, linking, deleting a take and confirming import order all wait for the user.
The new checks inspect the action color in each dialog and save screenshots
of the app's own windows.

### Hardware and format limits

The OnePlus Camera2 probe ran standard and HLG sessions with the vendor Log
mode unset and set to 0, 1 and 2. All four responses matched within each
profile at 11 sensor settings. The patterns did not establish a monotonic
transfer curve. Native Log capture remains unverified. HLG recording and
manual Log grading remain separate options.

An Android decoder must expose the auxiliary track. Apple Cinematic focus
metadata, proprietary disparity and spatial Audio Mix processing remain
outside the tested path. Some saved analyses, captured background masks,
animated palettes, sliced transitions and custom recipes still require a
MyRec ZIP. Cross-source moves reject conflicting layers or tracked animation
that cannot be moved safely. Model settings can travel between projects, but
runtime outputs may differ.

## Baseline

**Verdict.** MyRec covers most creator workflows. I would fix three problems
before calling it a release-quality Android port. Imported movies can lose sound,
a cancelled gesture can change the mix, and a project ZIP can fail the iOS
reader's validation rules.

On the OnePlus 15, 350 checks passed across 30 completed suites. Another suite
stopped at a stale timeline assertion. All 238 host editor checks passed. Lint
failed. The effect menu covers all 24 YouRec effects and all nine transitions
rendered their endpoints. Matching picture and sound still needs an iPhone
comparison.

This review uses the iPhone app as the reference for creator outcomes. It includes
iPad touch workflows where they apply to Android tablets. It excludes Mac-only
capture, Finder and desktop controls. Independent branding, Android system UI
and different inference engines are reasonable. A feature that depends on
unavailable hardware needs a clear capability check and a usable fallback.

| Baseline | What was checked |
| --- | --- |
| [MyRec main at ac29bd8](https://github.com/Ninnix/MyRecApp/tree/ac29bd8662eec2997492da75d9fe8f6b11065ce5) | Four commits after [v0.1.10](https://github.com/Ninnix/MyRecApp/compare/v0.1.10...ac29bd8). The build still reports 0.1.10, code 11. The tests below use this newer source. |
| [YouRec main at addcdec](https://github.com/antirez/YouRecApp/tree/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21) | Both remote heads matched the local checkouts. The Xcode project still says 1.0.3 build 212. [Three commits](https://github.com/antirez/YouRecApp/compare/749f006...addcdec) follow MyRec's previous pin. This is a source comparison. Distribution to iPhone users was not verified. |
| Test scope | Source, reference test expectations, Android host tests and a physical OnePlus 15. No iPhone, Mac render, signed upgrade, Play submission, external editor or second Android device was tested in this run. |

[Fix first](#fix-first) · [Mobile workflows](#remaining-mobile-workflows) · [Picture quality](#picture-quality) · [Android release checks](#android-release-checks) · [OnePlus evidence](#oneplus-15-results)

## Fix first

### 1. Imported movies can play and export the wrong sound

All three upstream changes are dated 30 November. The first preserves the
[saved iPhone Audio Mix](https://github.com/antirez/YouRecApp/commit/b9cf1eef05da1070247c07f2a414b426d80efccf).
The second keeps the [private ordered picker](https://github.com/antirez/YouRecApp/commit/ad688e01ebc981e338115e204727d282f43c7c01)
and the current edited representation. The third resolves
[alternative versus simultaneous tracks and limits preview work](https://github.com/antirez/YouRecApp/commit/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21).
[YouRec's soundtrack resolver](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/YouRec/MediaRenderer.swift#L555-L601)
selects an enabled alternative within each group, falls back to the first
when necessary and retains independent enabled tracks. Spatial processing
depends on the Cinematic framework and device support. YouRec also invalidates
older cached sound, peak data and export receipts.
[Receipt version 4](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/YouRec/Project.swift#L714-L720)
is separate from edit schema 17.

**Reproduced on the OnePlus.** A movie containing two AAC tracks goes through the
first matching track in [Audio.kt](../app/src/main/java/org/myrec/app/Audio.kt#L90-L110). The [channel loop](../app/src/main/java/org/myrec/app/Audio.kt#L171-L185) takes the
first two channels and duplicates mono. The same decoded file feeds waveforms,
the mixer and export. Multiple separately imported clips already mix correctly.
The failure concerns multiple soundtracks *inside one source file*.

| Four-second input | Expected early / late sound | MyRec waveform peaks | Export peaks decoded with FFmpeg |
| --- | --- | --- | --- |
| One enabled track, 1 kHz throughout | Tone / tone | 0.12579 / 0.12543 | 0.17858 / 0.17737 |
| Two alternatives, second enabled | Silence / 1 kHz | 0.12534 / 0 | 0.17940 / 0 |
| Two independent enabled tracks | 500 Hz / 1 kHz | 0.12534 / 0 | 0.17940 / 0 |

The test follows [YouRec's soundtrack tests](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/Tests/TrackMediaTests.swift#L485-L570)
and [fixture generation](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/scripts/test-core.sh#L16-L31). Use 640×360 H.264 at 30 fps
with 48 kHz AAC. The first track has 500 Hz only before 1 s, the second has
1 kHz only after 1 s. Use alternate group 1 with only the second enabled, then
set both track headers to group 0 and enable both. Measure 0.2–0.8 s and
2.4–3.4 s. The export column uses FFmpeg mono conversion. Compare silence and tone
identity across columns, since downmixing changes peak scale. The originals
retained both tracks.

**The decoded waveform loses the 5.1 center channel.** A separate two-second, 48 kHz
5.1 AAC file contained a 440 Hz tone only in the center channel. FFmpeg measured
a center peak of 0.327585 with all five other channels silent. MyRec detected
the audio and duration but returned a waveform peak of zero. This exercises
one multichannel soundtrack, independently of the track-selection issue.
Use channel layout metadata for downmix and test center-only dialogue, surround
and stereo balance. A direct movie export of this particular file was not run.

**Standalone audio formats.** With the same two-second 600 Hz stereo signal,
WAV, M4A, MP3 and FLAC passed inspection and returned audible peaks. An AIFF
file with uncompressed 16-bit big-endian PCM at 48 kHz failed in
[ProjectStore.inspect](../app/src/main/java/org/myrec/app/ProjectStore.kt#L1129-L1154) at `setDataSource`.
[Add audio](../app/src/main/java/org/myrec/app/Panels.kt#L1914) advertises AIFF. Either support it consistently
or explain any device limit before import. Test duration and padding too.
The two-second MP3 was reported as 2.04 seconds.

A fresh [AudioMixer](../app/src/main/java/org/myrec/app/Audio.kt#L286-L310) on just 2–2.5 s with +6 dB gave a
0.25026 peak on the control and zero on both two-track cases. The dry cache held
192,000 frames per file for a 24,000-frame excerpt. At 48 kHz stereo float,
one hour of dry PCM costs 1.38 GB before speed or effect caches. YouRec limits
temporary PCM for suitable previews and inserts ordinary tracks directly.
Keep the context needed by neural filters and use bounded reads for short auditions.

**Acceptance.** Use a single soundtrack selection and timing policy for playback,
waveforms, pause detection, captions, enhancement, remote auditions and export.
Exercise alternate languages, screen plus mic, nonzero offsets, edits and multichannel
downmix. For an Apple-specific spatial mix, verify an already rendered stereo
rendition or explain the limitation before editing. Invalidate the affected
[PCM](../app/src/main/java/org/myrec/app/Audio.kt#L14-L25), analysis, [completed movie and resume keys](../app/src/main/java/org/myrec/app/MovieExports.kt#L53-L80).
Check warm-cache upgrades, repeat exports and relinks as well as clean installs.

### 2. A waveform gesture can change audio outside the intended edit

**Reproduced on the OnePlus.** Starting on the audio row of a four-second clip at
0 dB, a 40-pixel upward drag followed by Android `ACTION_CANCEL` left +2.31 dB
in memory. Undo did not restore the original. Repeating with a 1–3 s mark and
releasing normally cleared the mark and changed the entire clip. Undo did work
for the completed drag. These were injected touch events on the editor view.
The separate Volume inspector passed its range tests.

[EditorView](../app/src/main/java/org/myrec/app/EditorView.kt#L1268-L1295) writes directly to the clip during the
drag, [cancellation](../app/src/main/java/org/myrec/app/EditorView.kt#L1350-L1356) never restores that gain, and
[selection](../app/src/main/java/org/myrec/app/Project.kt#L544-L553) clears the marks. [setGain](../app/src/main/java/org/myrec/app/Project.kt#L1550-L1553)
operates on whole targets. Keep the gesture as a draft, restore on cancellation,
apply only the intended interval and retain one undo per committed gesture.
Test mixed gains, sideways cancellation, crossing zero, repeated drags during
playback and the samples on both sides of each mark. Compare the
[reference quick-volume tests](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/Tests/EditorUITests.swift#L3395-L3452) and
[mix-aware gain calculation](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/YouRec/AudioGain.swift).

### 3. Native ZIP interoperability has concrete validation mismatches

**Confirmed in generated files and compared with iOS source.** I inspected four
schema 12 ZIPs written on the OnePlus, reading the native history JSON separately
from MyRec's embedded state. Three contained gains of +12, +12.5 and +24 dB.
The photo ZIP referenced the same `source-…png` for both roles.
Three examples violate the validator rules below. The +12 control is within
the gain limit. I did not run the iPhone restore. All 38 Android archive tests
passed, including native-only snapshots with Android metadata removed. That
still exercises the Android reader in both directions.

| Case | What can go wrong | Required check |
| --- | --- | --- |
| Gain above +12 dB | MyRec [allows +24](../app/src/main/java/org/myrec/app/AudioEdits.kt#L121) and [writes the gain](../app/src/main/java/org/myrec/app/YouRecDocument.kt#L554). [YouRec validation](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/YouRec/TrackTimeline.swift#L1227-L1237) permits −60 through +12. Even an undo state can make a ZIP unreadable. | Extend the three gain cases to undo and redo. Preserve the exact audible result or refuse incompatible export before publishing it. |
| One photo used as source and overlay | [Android's own test](../app/src/androidTest/java/org/myrec/app/InterchangeGeometryTests.kt#L104) reuses the same path. The [writer](../app/src/main/java/org/myrec/app/YouRecArchive.kt#L47-L54) gives it a source name and [the overlay](../app/src/main/java/org/myrec/app/YouRecGeometry.kt#L44) reuses that name. [YouRec](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/YouRec/Project.swift#L484-L493) requires distinct media names and an `image-` prefix for overlays. | Write separate, role-appropriate entries with verified identical bytes or reject the combination. Check image backgrounds too, since effect assets have their own naming rules. |
| Mute and metadata | [Import](../app/src/main/java/org/myrec/app/YouRecDocument.kt#L751) maps mute to −60 dB. The saved pre-mute level is lost. [Export](../app/src/main/java/org/myrec/app/YouRecArchive.kt#L66-L93) writes zero creation, update and recording dates. | Carry independent mute and gain through unmute and remote commands. Preserve dates and test original ordering. |
| Unsupported recipes | The [bridge](../app/src/main/java/org/myrec/app/YouRecDocument.kt) explicitly rejects captured source effects, saved analysis or palettes, recorded background masks, neural chains, selected Log recipes, sliced transitions, some placements, caption styles and held-frame combinations. Mirror and color sidecars can block transfer. | Provide a preflight listing the affected clips and history states. Keep an exact MyRec ZIP available. Never drop a recipe silently. |

Run real **iPhone → Android → iPhone** and **Android → iPhone → Android**
transfers. Include schema 12–17 examples, older inline history, disjoint windows,
shared identities across cuts, speed ramps, placement, captions, fonts, LUTs,
unused sources, redo-only assets, censoring and non-default movie settings.
Verify source hashes, editable controls, clocks, undo and redo, rendered frames
and audio. [YouRec checks the document during restore](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/YouRec/ProjectArchive.swift#L330-L351).
Open the exported OTIO conform in an independent editor and document which
effects require recreation. A rendered movie can preserve appearance while
losing editability.

## Remaining mobile workflows

**Present** means an implementation was located. **Partial** identifies a specific
difference. **Verify** describes open evidence, including features that may already
work. The [iOS UI tests](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/Tests/EditorUITests.swift), [iOS overview](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/README.md),
[Android recording guide](RECORDING.md) and [editing guide](EDITING.md) are the
starting points for reproducing these workflows.

| Area | Present in MyRec main | Remaining work |
| --- | --- | --- |
| Recording | Take journal, pause, append, Record here, bookmarks, switching, focus, peaking, timed zoom, face follow, horizon and independent selfie mirroring. | **Partial.** Expose the full-frame versus fill choice and captured project duration. Verify live zoom-out surroundings, lens handoff, tap targets, fast turns and audio continuity. Test teleprompter scrolling, resize, position after rotation, pause, resume and absence in encoded frames through normal controls. [Recorder](../app/src/main/java/org/myrec/app/Capture.kt) · [Teleprompter](../app/src/main/java/org/myrec/app/Teleprompter.kt) |
| Capture color and hardware | Native HLG and exposure-based Software HDR on supported devices. Dual-camera composition supports PiP, circular, split and diagonal layouts. | **Partial.** MyRec starts SDR and requires Stop for color changes. YouRec prefers HDR where supported and allows paused single-camera changes. Evaluate an equivalent safe segmented workflow. Software HDR produces SDR. No verified native Log capture, variable-aperture control or upright wide-sensor landscape selfie mode. Gate each on measured hardware support. Dual HDR is an Android extra. Compare [frame pairing](../app/src/main/java/org/myrec/app/CameraComposition.kt#L18) at 20 ms and two queued frames to [YouRec's limit of about 17.7 ms](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/YouRec/DualCameraLayout.swift#L221-L225) and [eight queued frames](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/YouRec/MultiCameraCapture.swift#L213). |
| Microphone | Route ranking, transient selection, per-input gain, clipping display, fallback and interruption recovery. | **Partial.** The [reference settings](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/YouRec/RecorderView.swift#L1360-L1472) expose external playback, interruption protection and guidance. Define the Android behavior for other media, incoming banners, answered calls, alarms and revoked permissions. Exercise USB and Bluetooth loss, refusal, reconnect and wired headsets during a take. Test the zero-gain detent and route labels with TalkBack. |
| Project library and imports | Android system document picker, ordered editor batches with progress, cancellation and staging, independent audio, photos, originals, relink, duplication and trash. Cover grid and detail include Update and adjacent frames. | **Partial.** [Projects import](../app/src/main/java/org/myrec/app/MainActivity.kt#L861-L891) accepts one document and lacks the equivalent ordered photo/video project-creation flow. Confirm edited versus original renditions and provider fallback without broad media access. Compare [provider retries](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/YouRec/OrderedMediaPicker.swift#L9-L32). Add ordered selection of multiple unused takes, confirmed bulk erase and the 30-day review prompt including unknown dates. Verify cover swipes, retry and exact shared JPEG. |
| Timeline and navigation | Precise splits, 5–1000% edit speed, linked and independent lanes, move scopes, snapping, gestures, placement, persistent undo, filmstrip rendering, frame copy and bookmarks. | **Partial.** Close the gap between [mark handles and chips](../app/src/main/java/org/myrec/app/EditorView.kt#L1190-L1356) and [YouRec's range and effect editing](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/YouRec/EditorTimeline.swift). Cover Tools → Range with separate start/end control, holding to trim edges, dragging an effect across cuts, revealing offscreen edges, editing the whole shared effect versus a fragment, and visible add buttons at ends and gaps. [Virtual insertion actions](../app/src/main/java/org/myrec/app/EditorView.kt#L1466-L1478) already exist. Verify gap fill and overflow with music underneath. [Review speeds](../app/src/main/java/org/myrec/app/MainActivity.kt#L399) include 0.5× but omit [2.5×](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/YouRec/EditorView.swift#L622). |
| Playback and filmstrip | Edited tiles, direct preview on eligible SDR clips, pinch inspection, cut audition and playback controls. | **Verify.** Rapid split/delete/undo during rebuild, immediate pause and resume inside selections, paused frame after scrubbing, held final frame, black audio-only tail, and copying the displayed picture during playback. Measure time to first picture, scrubbing latency, dropped frames, memory and cache growth on long, mixed-format projects. |
| Titles, images and subtitles | 24 single-title looks, six grouped looks, Bodoni Moda and Unbounded, custom fonts, label/headline cards, editable poses, transcript search, corrections and sound-owned captions. | **Verify.** Independent label and headline positioning, narrow layouts, saved looks across projects, oversized image gestures, separate X/Y snapping, missing fonts, edited titles across disjoint windows, transcript regrouping after structural changes and HDR text compositing. [Title cards](../app/src/main/java/org/myrec/app/TitleCard.kt) · [Subtitle tests](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/Tests/SubtitleTests.swift) |
| Sound editing | Stereo source cache, 1 ms signed detail, ordered filters, fades, pitch preservation, beep replacement, voiceover, clipping warnings and pause review. | **Partial.** [Waveforms](../app/src/main/java/org/myrec/app/MediaIndex.kt#L130-L148) read original PCM with gain drawn by the editor. Show processed results for the audible chain. Match mixed-level feedback, ramping and cancel behavior. [Pause detection](../app/src/main/java/org/myrec/app/PauseReview.kt) uses RMS and thresholds. Compare [speech probability, steady noise and word onsets](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/YouRec/VideoTools.swift) on real speech. |
| AI and restoration | Offline Qwen3-ASR, RNNoise, DeepFilterNet3, LavaSR and VoiceFixer. Download and processing checkpoints exist. | **Verify.** Run independent clean, noisy, clipped, stereo and music examples against iPhone output. Check loudness-matched bypass, long windows across cuts, offline first use, low storage, interrupted downloads and model changes. Measure caption error and timing on multilingual speech. Estimated timing is shared by both apps. [Model evidence](TESTING.md#quantized-captions) |
| Remote editing | Opt-in encrypted LAN session, approval, transcript, frame, sheet, audition, project copies, drafts, commit, undo and jobs. | **Verify.** Run the [computer workflow](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/YouRec/RemoteEditorAPI.swift) against [MyRec](../app/src/main/java/org/myrec/app/RemoteEditorApi.kt) through the public UI. Include denial, expiry, retry with identical request ID, a stale draft after a local edit, linked and detached selections, job cancellation, network loss and shutdown on background. The preview timestamp test covers only one part. |
| Export | Movie reuse, restartable sections, cancellation, peak warnings, H.264, HEVC, HLG and gallery publishing. | **Verify.** Check non-default sizes and rates, variable-frame sources, independent decoder timing, silent censor gaps, edited-only peak warnings and resumed exports. Exercise provider failures after rendering. Long HDR, 4K and multi-layer thermal tests are still needed. |

### Picture quality

The 24 identifiers in [YouRec's catalog](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/YouRec/VideoEffects/VideoEffectModel.swift#L34-L37)
all map to entries in [MyRec's effect menu](../app/src/main/java/org/myrec/app/Frames.kt#L9-L20). All nine transition
styles rendered in the Android endpoint check. Name coverage alone cannot establish
the appearance, timing or interchange of a saved effect.

| Family | Specific differences or comparisons to make |
| --- | --- |
| Quantization | [Android](../app/src/main/java/org/myrec/app/Panels.kt#L3713-L3784) has four palette choices and a dither switch. [YouRec](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/YouRec/VideoEffects/VideoEffectCatalog.swift#L259-L267) also has saved and locked palettes, face detail and two ordered dither sizes. The [Android quantizer](../app/src/main/c/quantize.c#L5-L43) uses weighted RGB and interpolates five anchors per Pop palette. Compare authored palettes, perceptual clustering, temporal stability, resampling and scene-cut reset. |
| Widescreen 1953, Dolly Zoom, Crash Zoom, Kaleidoscope | Imported Cinematic depth and depth-driven oval bokeh are missing. Check person separation, subject loss, face targets, push/release motion blur and guide coordinates after crop, mirror or placement. |
| Auto Background, Chroma Key and Color Isolation | Compare hair, motion, occlusion, multiple people, spill, clean plates, matte recovery and repeated seeking. Measure the actual recording path under load. A GPU preview benchmark cannot establish the cadence of the CPU recording path. |
| Night fix and stabilization | Local flow and motion tracking can diverge from Apple processing. Compare motion boundaries, low light, pan, rolling shutter, scene cuts, crop limits, switching and zoom. Earlier tracker comparisons in [the previous audit](PORTING.md) measure only part of the pipeline. |
| Color Correction, RGB Offset, Silent Tint, Three-Strip, Bleach Bypass, Day for Night, Noir, Expressionism, Halation and 16mm | Android equation and pixel tests cover many controls. Compare natural footage on both phones, including HDR highlight treatment, linear blending, grain, weave and sampling after a cut. Check neutral versus geometry-only controls, CUBE interpolation, automatic Log recognition, white balance and local recovery. |
| Negative Strobe, Freeze Frame, Step Printing, Undercranking and Super 8 | Compare frame groups, animated speed, cadence through cuts and holds, mute and background sound, presentation-time texture and strobe limits at 24/25/30/50/60 fps. |
| Transitions and mixed stacks | Compare first, interior and last frames, hold extensions, sliced joins, partial effect clocks and independent edge audio after splitting, moving, undo and reopening. Include HDR plus SDR layers. |

For output comparison, share the same source bytes and settings between phones.
Archive the frame times, PCM intervals, color tags, measurements and visual or
listening judgments. Keep Android preview versus Android export separate from
Android export versus iPhone export.

## Android release checks

The [Android core quality guidelines](https://developer.android.com/docs/quality-guidelines/core-app-quality)
provide a useful baseline. These are engineering priorities for an independent
release. Store submission is a separate decision.

| Priority | Observed state | What would close the gap |
| --- | --- | --- |
| High · restore the right edit | [Saved state](../app/src/main/java/org/myrec/app/MainActivity.kt#L985-L987) retains the timeline document URI. Other in-flight requests, including import position and layer, save source, originals and relink, live in fields. [Result handling](../app/src/main/java/org/myrec/app/MainActivity.kt#L1250-L1311) can lose the request or fall back to the current playhead. This is a risk identified in code. | Kill the app process while the system picker is in front. Return with success, cancellation, stale permission and a changed project. Restore the exact target and operation or offer an explicit retry. Check voiceover, drafts, downloads, rendering, lock, background and reboot separately. |
| High · sound and interruptions | [Playback](../app/src/main/java/org/myrec/app/Playback.kt#L242-L266) uses AudioTrack. I found no audio focus request or headphone disconnect handler. Capture route recovery is a separate feature. | Use [Android audio focus](https://developer.android.com/media/optimize/audio-focus) for audible playback. Exercise loss, ducking, refusal, safe resumption and unplug while previewing private audio. Verify real calls during recording. |
| High · accessibility and layout | MyRec exposes virtual controls and passes several size and rotation tests. Custom drawing in [EditorView](../app/src/main/java/org/myrec/app/EditorView.kt) still relies heavily on density and fixed geometry. Lint flags touch accessibility, RTL and embedded text. | Complete a project with TalkBack, Switch Access and a keyboard. Include non-drag alternatives, focus order, state announcements, 48 dp targets, 200% text, high contrast, dark footage and reduced motion. Check gesture insets, RTL, split-screen, fold/unfold, tablet landscape, stylus and pointer. Move user-facing strings into resources for translation. |
| High · durability | Storage, archive and export tests cover injected failures and repair. Successful short takes leave sustained capture and storage pressure unproven. | Repeat long recordings and exports while hot, low on storage and interrupted at segment boundaries. Recover after process death mid-save. Compare last durable sample, timeline, source hashes and final lip sync. Check cleanup under cancellation and that an older good export survives failed replacement. |
| High · device coverage | [Build](../app/build.gradle.kts) targets API 35, compiles against 37 and supports arm64 from API 28. The tested flagship uses 4 KiB pages. The isolated APK passed `zipalign -c -P 16 4` and all five native libraries had load alignment of at least 16 KiB. | Repeat on the signed release and an actual [16 KiB environment](https://developer.android.com/guide/practices/page-sizes). Test API 28, intermediate releases, a low-memory phone, another camera vendor, a different GPU/codec family, missing codecs, permission refusal and an editor-only device. Include capture to export with logs for freezes, frame loss, temperature, memory and storage. |
| High · upgrades | Current main and the previous release report the same version. The lint task fails. | Give the next release a distinct code. Check signed updates with existing projects, model files, old cache entries and partially exported movies. Verify the ZIP migration path from older package IDs. Re-run the failing checks below with the actual shipping configuration. |
| Medium · trust and support | The app has privacy information and packaged notices. LAN editing can expose a project's media after approval. | Make model sizes, downloads, cancellation, offline behavior, LAN access, deletion, recovery and sharing easy to understand. Check attribution and model notices in the shipped app, add accessible credits and support details, and make diagnostic sharing opt-in with private paths and transcripts removed. |

**Before increasing the target SDK.** [MainActivity](../app/src/main/java/org/myrec/app/MainActivity.kt#L1724-L1742)
uses the legacy Back override for Move, drafts, fullscreen, recording and project
navigation. [Android 16 defaults](https://developer.android.com/about/versions/16/behavior-changes-16)
bypass that callback for apps targeting 36 or later on Android 16 and later.
Migrate these states and test gesture Back, cancelled predictive Back and three-button
Back. If submitting a phone app or update to Google Play, the
[submission requirement](https://developer.android.com/google/play/requirements/target-sdk)
is already API 36 or higher. GitHub distribution can proceed independently.
At target 37, plan the [local network permission](https://developer.android.com/privacy-and-security/local-network-permission)
for direct LAN editing, including denial and revocation. These target changes
were not in force for the tested APK.

## OnePlus 15 results

OnePlus 15 CPH2747, Android 17 / API 37, build `CPH2747_17.0.1.201(EX01)`.
I built debug from the main checkout with a temporary `.audit1217` application ID
suffix. Its data, generated projects and camera and microphone grants were
separate from the installed MyRec. I removed both temporary packages after
testing, confirmed that the regular installation remained and restored the
standard debug APK build outputs. Application code was unchanged.
The isolated app APK SHA-256 was
`382fd8465b3526e8cdcabbfc22363d228e68b9ee3721de84a943f95d33c3ecd0`.

### Completed device suites

**350 checks across 30 completed suites.** The counts are distinct PASS names
per [instrumentation suite](../app/src/androidTest/java/org/myrec/app/DeviceTests.kt). Each appears in progress and
again in the final report. Each completed suite counts once, including successful
retries. Incomplete runs and temporary diagnostics are excluded. The
[testing guide](TESTING.md) explains the fixtures.

| Coverage | Suites and passing checks |
| --- | --- |
| Capture | `capture-focus` 5, `capture-controls` 13, `camera-gaps` 4, `camera-preview` 8, `live-rotation` 5, `zoom-cadence` 1, `microphone` 8, `camera-assistance` 6 |
| Projects | `storage` 22, `storage-ui` 6, `archives` 38, `covers` 4, `movie-exports` 14 |
| Editing | `preview` 8, `editor-performance` 4, `responsive-layout` 11, `tool-workspaces` 16, `text` 9, `audio-editing` 14 |
| Rendering | `hdr-full` 12, `effect-audit` 12, `effect-contracts` 47, `transition-parity` 5, `stabilization` 13, `time-effects` 7, `hdr-color-parity` 15, `hdr-playback` 1, `background-effects` 15, `recorded-backgrounds` 13 |
| Processing, library and history | `remaining-parity` 14 |

**Measurements on this phone**

- Seven zoom commands, including 0.67× with Follow face, over 16.7856 seconds at
  30 fps. The cadence test detected zero missing camera or video intervals.
  Single and dual capture, pause/resume, live rotation, a one-minute sync check
  and injected microphone interruption passed. The phone-mode test simulates
  interruption. A real telephone call was outside this run.
- Native ten-bit input and tagged HEVC Main10 HLG output worked. Decoded ramps
  contained 741 distinct levels at 720p, 855 at 1080p and 874 at 4K.
  A six-second, 30 fps 720p ten-bit test chart tagged HLG produced 78 distinct
  sampled pictures in three seconds and three distinct seek results. This check
  establishes motion only. Frame drops and color accuracy need separate measures.
- The [vendor Log probe](../app/src/androidTest/java/org/myrec/app/NativeLogProbe.kt#L18-L79) tested the rear camera
  with the key unset and values 0, 1 and 2. Within each of the standard and HLG
  profiles, all four runs produced identical code values for the same 11 sensor
  patterns. No distinct Log response was demonstrated on this path.
- DeepFilterNet processed 180 seconds of stereo audio in 68.01 seconds with
  the original 69,120,120-byte length. Sampled Java heap grew by about 5.14 MiB
  above baseline. Native memory is outside this measurement. A separate stereo
  reference check measured maximum sample error 4.23 × 10⁻⁷. The interrupted run
  resumed to the same hash as uninterrupted output.
- A [synthetic history](../app/src/androidTest/java/org/myrec/app/RemainingParityTests.kt#L122-L140) with 100 clips,
  16 h 40 min of timeline metadata and 600 deferred undo entries reopened in
  1.596 s. This measures project state loading. It excludes media decoding and
  time to first frame. The test also repaired a damaged old revision and
  traversed all 600 undos.

### Failures and limits

- **Stock media-editing suite failed twice.** The third portrait case at
  [MediaEditingTest.kt line 211](../app/src/androidTest/java/org/myrec/app/MediaEditingTest.kt#L204-L215) expects the
  moved foreground clip above the other clip in the timeline. Compositing
  already placed it in front. [YouRec's ordering](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/YouRec/EditorTimeline.swift#L174-L197)
  and [overlap test](https://github.com/antirez/YouRecApp/blob/addcdecefb18a3e7a57983eac0dfc3ec1d9d8a21/Tests/EditorUITests.swift#L4983-L5038) allow the moved pair
  on the lower rows. A temporary copy reversing only that row expectation
  passed all 28 cases, including selection and preview/export in both orientations.
  Treat the assertion as stale. Check both row order and compositing separately
  in the permanent regression test. The tracked test is unchanged.
- **Host checks.** `:app:testEditor` passed 238 checks. The regular debug app and
  test APKs built. `:app:lintDebug` failed with one error and 201 warnings.
  [LiveMicrophone.kt](../app/src/main/java/org/myrec/app/LiveMicrophone.kt#L132-L137) reads the API 29
  `isClientSilenced` property with a nullable configuration on a minimum of 28.
  The preceding SDK check makes the configuration null below 29. Make that guard
  explicit to lint and test API 28. No crash was demonstrated. Triage 74 drawing
  allocation warnings, 41 text formatting/localization warnings, 36 hardcoded
  layout direction warnings and six clickable-view accessibility warnings first.
- Two early capture attempts lost ADB transport. The full retry completed.
  DeepFilterNet and HDR playback initially lacked files in the isolated app.
  Both passed after staging the local model, test inputs and moving chart.
- The custom probes above exercised the app's cache, mixer, movie encoder
  and editor touch handling on-device. They were temporary diagnostics.
  The multitrack probe started from local source files, bypassing picker UI.
  The independent FFmpeg measurements verify exported audio. No real iPhone
  Spatial Audio recording was available.

Local logs and measurements are in `artifacts/audit-20261217/` in the audit
workspace. They are excluded from Git. The synthetic sources and temporary
instrumentation are under `.build/audit1217/`. The local `phone-examples.zip`
bundles the synthetic inputs, exported movies, four project archives and probe
results so the failures can be checked again.

## Recommended order

1. **Protect the user's edit.** Turn the audio and ZIP examples into regression
   tests. Fix soundtrack selection, downmixing, format support, cache invalidation,
   scoped gain, cancellation and archive validation together with those tests.
2. **Finish the common workflows.** Prioritize ordered project import, range and
   effect editing, processed waveform feedback, interruption recovery and
   safe navigation. Resolve the lint and stock suite failures.
3. **Prove interchange and output.** Exchange actual iPhone projects and compare
   matched exports, including voices, captions, mixed HDR, transitions and difficult
   backgrounds. Document unsupported recipes with a recovery path.
4. **Qualify a signed build.** Record, edit, close, reopen, export and share on
   the device matrix above. Include a signed upgrade, accessible end-to-end use,
   storage exhaustion and sustained load. Publish tested capabilities per device
   class and explain hardware-dependent differences.
