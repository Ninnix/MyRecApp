<p align="center">
  <img src="docs/branding/myrec-icon.png" alt="MyRec hippopotamus" width="112">
</p>

<p align="center">
  <a href="https://play.google.com/store/apps/details?id=org.myrec.app">
    <img src="docs/google-play-badge.png" alt="Get it on Google Play" width="240">
  </a>
</p>

# MyRec

MyRec is a video recorder and editor for Android. Record a take, pause, change
cameras, cut the parts you do not want, fix the sound, and export. The recordings
and the work stay on your phone.

The project follows [YouRec for iPhone](https://github.com/antirez/YouRecApp),
by Salvatore Sanfilippo (antirez). This is an independent Android implementation.
Features and processing are being aligned with the released iPhone source.
The guides describe current behavior and limits.

## Editing a video in MyRec

The timeline shows three clips of **The Colosseum**, with their audio underneath.
Use **Split** to make a cut, then reopen a title or transition from its timeline
chip to adjust it.

[![MyRec landscape editor showing the Colosseum, three linked clips, audio waveforms, and title and transition controls.](docs/screenshots/timeline.webp)](docs/screenshots/timeline.webp)

Use **Text** to place a title and set its duration. In **Color LUTs**, choose a
look and compare **Before** and **After** on the same frame.

<p align="center">
  <a href="docs/screenshots/text-overlay.webp"><img src="docs/screenshots/text-overlay.webp" width="330" alt="MyRec portrait Text editor placing The Colosseum over the picture for 3.5 seconds, with appearance and font controls."></a>
  <a href="docs/screenshots/color-luts.webp"><img src="docs/screenshots/color-luts.webp" width="330" alt="MyRec portrait Color LUTs editor with the Colosseum, comparison controls, strength and highlights sliders, and real look previews."></a>
</p>

[Footage credit and capture recipe](docs/screenshots/README.md).

## Recording and editing

You can switch cameras during a take, use a timed zoom, lock focus, and choose a
microphone. Phones with the required camera support can record front and rear
views together or capture 10-bit HLG video.

Open **Camera settings → Teleprompter** to paste a script and choose manual or
timed scrolling. Drag the lower handle to resize the reading area. Timed
scrolling follows the take and pauses when recording pauses. The script appears
only in the camera preview. If a phone call interrupts a take, MyRec pauses
recording and reacquires the microphone when the route becomes available.
Tap **Resume recording** once the microphone meter is active.

The editor has separate video and audio tracks. Split, trim, copy, paste, move,
and arrange clips; add text, images, transitions, color effects, and stabilization.
Sequential clips share a row. During overlaps, extra tracks appear below the
primary picture and sound. Move offers Selected only, With left, With right,
and Both sides; connected neighbors stop at gaps. Drag with edge snapping or
choose an exact cut, then Done or Cancel. Use Placement to arrange overlapping
pictures and change their front/back order. Long-press clips to extend a selection.
The Snap to cuts button remembers its setting. Scrubbing
snaps to nearby clip edges or bookmarks when released. Selection marks align to
cuts, quiet waveform points and the 30 fps edit grid; marks within a transition
align to its join.
Audio filters run in order. **Speed** preserves pitch from 5% to 1000% on
picture and independent audio. **Split** uses the stopped timeline time.
Volume offers separate edge fades, and Censor audio replaces selected sound
with a generated tone.
Captions and neural audio restoration work offline after their models have been
downloaded. Titles and captions share a font library with TTF, OTF, TTC and OTC
support. Projects retain their fonts through duplication and ZIP transfer, even
when a font is removed from the library. Bookmark labels and source thumbnails
are available from Tools or by holding the timeline ruler.

Edits leave the source files alone. Undo and redo survive reopening and project
switching; ordinary new recordings stay present through earlier editor undo.
Projects can be duplicated with independent media or transferred as checked ZIP
archives, including originals, history, overlays, and an OpenTimelineIO source
conform. Compatible project ZIPs can exchange supported edits with YouRec,
including source crops, images, placement layouts and held frames; processing
that cannot be preserved is refused. Standalone `.otio` import reads nested and
trimmed tracks, can copy media from a selected folder, and can restore the
complete MyRec edit embedded in its metadata.
Noise reduction processes complete stereo sources continuously and can resume
interrupted preparation. Long undo histories load on demand.

Open **Tools → AI Server** to enable remote editing on Wi-Fi or Ethernet.
Copy the connection instructions to a computer on the same network and
approve its request on the phone. The API supports timeline inspection,
rendered previews, project copies, edit drafts, and commits that can be undone
in one step. Tap the connection indicator to disconnect. Leaving the editor
for the recorder or backgrounding the app closes the session.

Export writes H.264 SDR or, on capable devices, HEVC 10-bit HLG with
AAC audio to `Movies/MyRec`. HDR and Log editing use half-float working images;
HDR export requires a decoder and recording surface that preserve ten bits.
Color grading includes local Log highlight recovery, temperature/tint white
balance and explicit Apple Log, Apple Log 2 and O-Log interpretation.

Color LUTs accepts project-owned 1D/3D CUBE files and explicit Apple Log
interpretation. Subtitles have searchable transcript review, shared appearance and motion, and
independent corrections after cuts and copies. They follow their audio when
picture is unlinked. Structural edits retain captions and require re-transcription
before regrouping. Pauses saves reviewable source cuts. Freeze Frame inserts a hold with Clean/Print styling and
Cut, Continue or Fade-out sound.
Dolly Zoom follows a subject during capture or separates a person from the
background in the editor. Crash Zoom provides a timed push and return, triggered
on screen or with volume keys. Night fix offers spatial cleanup and three- or
nine-frame motion restoration. Undercranking and Super 8 hold the complete film
look at their selected cadence. Animated speed uses a continuous source clock
and pitch-preserved sound; Step Printing repeats and smears source frame groups.
Negative Strobe alternates positive and negative frames. Neural audio
prepares independent source channels before timeline speed and gain. These paths still have differences from the
reference; see the editing guide for current limits.

Read the [recording guide](docs/RECORDING.md) and
[editing guide](docs/EDITING.md) for the controls and their limits.

Release 0.1.14 keeps MP3 previews in sync with the timeline, prevents black
frames at tightly spaced cuts, and keeps titles in place when you edit them
over a longer music track. MyRec also retries the camera when Android
temporarily loses a lens and improves export on phones with strict encoder
alignment requirements.

When switching cameras in SDR at up to 1080p30, supported phones keep recording
from the current camera while the other one starts. See the
[OnePlus 15 measurements](docs/CAMERA-PERFORMANCE.md) for recording and preview timing.

The offline caption download is 636 MB, including the
tokenizer, while retaining Qwen3-ASR-0.6B. Its C11 GGUF backend keeps the decoder
weights packed and adds parallel float/NEON processing. Small English/Italian
comparisons showed faster recognition and lower memory use; results depend on
the phone and audio. Existing projects and subtitles remain usable.

## Try it

You need Android 9 or later and an ARM64 device. Install MyRec from
[Google Play](https://play.google.com/store/apps/details?id=org.myrec.app)
or download the APK from
[release 0.1.14](https://github.com/Ninnix/MyRecApp/releases/tag/v0.1.14).
Allow camera and microphone access when you start recording. Open Projects
to start a project, import video, or continue an existing recording.

The app is now named **MyRec**, with package `org.myrec.app`. It installs beside
the earlier `org.yourec.app` build. Android keeps their private projects, settings,
and downloaded models separate. There is no automatic migration yet; keep the
old app installed if it holds recordings or edits you need.

This is development software. Camera, microphone and HDR support depend on the
phone and its drivers. See the [porting status](docs/PORTING.md) for known
differences from YouRec and the checks still needed on Android and iOS.

## Build

Use JDK 17+, Android SDK 37, NDK 28.2.13676358, CMake 3.31.6, and Python 3.12.

```sh
python3 scripts/prepare-runtimes.py
python3 scripts/prepare-person.py
./scripts/build.sh :app:assembleDebug
```

The APK is `app/build/outputs/apk/debug/app-debug.apk`.
See [Building](docs/BUILD.md) for SDK paths and
[Releasing](RELEASE.md) for signing.

The interface uses Kotlin and Android Canvas. Camera2 and Android media APIs
handle capture and export. C11 handles image processing, stabilization, and
calls to the external inference runtimes through their C APIs.

## Models

Ordinary recording and editing need no model download. The app offers downloads
when you choose captions or a neural audio filter.

| Model | Use | Download |
| --- | --- | --- |
| RNNoise | Voice isolation | Included |
| PPHumanSeg | Person isolation and Auto Background | Included, FP32 |
| DeepFilterNet3 | Noise reduction | 8.6 MB |
| VoiceFixer | Studio restoration | 415 MB |
| LavaSR v2 | Speech detail | 56 MB |
| Qwen3-ASR-0.6B Q4_K | Captions | 636 MB |

Auto Background preview can use Vulkan. Long audio jobs can use WebGPU.
An [optional Hexagon build](docs/BUILD.md#optional-hexagon-acceleration) adds
NPU acceleration for captions and Auto Background. Each path has CPU fallback.
[Models](docs/MODELS.md) explains storage,
processing, and licenses. Downloads are pinned in [data/models.json](data/models.json).

## Privacy

The app has no advertising or analytics SDK. Recording, editing, audio
processing, and transcription run locally. Model downloads contact GitHub,
Hugging Face, and their delivery providers; they do not send recordings or
transcripts. Import and sharing use Android's picker and the app you choose.
Read the [privacy policy](PRIVACY.md).

## Acknowledgements

Thanks to **Salvatore Sanfilippo (antirez)** for
[YouRec](https://github.com/antirez/YouRecApp): the original camera and video
editor for iPhone, the design that started this project, and now the published
source that makes a careful Android port possible. MyRec is independently
maintained and is not an official YouRec release.

Thanks also to the authors of [RNNoise](https://github.com/xiph/rnnoise),
[Qwen ASR](https://github.com/antirez/qwen-asr),
[ONNX Runtime](https://github.com/microsoft/onnxruntime),
[DeepFilterNet](https://github.com/Rikorose/DeepFilterNet),
[LavaSR](https://github.com/ysharma3501/LavaSR),
[VoiceFixer](https://github.com/haoheliu/voicefixer), and
[PPHumanSeg](https://github.com/opencv/opencv_zoo/tree/main/models/human_segmentation_pphumanseg).
Runtime revisions are recorded in [runtimes.json](runtimes.json).

## Licenses and artwork

MyRec's application source code and documentation are released under the
[MIT License](LICENSE). It retains the copyright notices for Ninnix and the
MyRec contributors, and for Salvatore Sanfilippo's upstream work. The same
license is [bundled in the APK](app/src/main/assets/licenses/MyRec.txt).

YouRec's original code and documentation use the
[MIT License](https://github.com/antirez/YouRecApp/blob/faf1815e82e1f2d5f03034a583363d3c3af464a2/LICENSE).
That grant reserves the **YouRec name and icon** as branding. MyRec uses its own
name and newly generated hippopotamus artwork: a left-facing camera-like
silhouette, circular lens, and red recording eye. The MyRec name and icon are
also excluded from the source-code license. The complete upstream notice is
retained [in the app assets](app/src/main/assets/licenses/YouRec.txt).

Models and libraries keep their own licenses. VoiceFixer's code is MIT; its
published model checkpoints are CC BY 4.0. See
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) and the
[bundled license texts](app/src/main/assets/licenses).

## Development

Read [CONTRIBUTING.md](CONTRIBUTING.md) and [Testing](docs/TESTING.md).
An optional local iOS checkout can live in `reference/YouRecApp/`; it is
excluded from Git. See [Building](docs/BUILD.md) for the reference commands.
