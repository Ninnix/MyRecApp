# Third-party components

MyRec's application code and documentation are MIT-licensed under [LICENSE](LICENSE),
with a matching copy in `app/src/main/assets/licenses/MyRec.txt`. Scope and
branding notices are retained in `app/src/main/assets/licenses/MyRec-notices.txt`.
Third-party components retain the licenses listed below.

MyRec follows [YouRec for iPhone](https://github.com/antirez/YouRecApp), by
Salvatore Sanfilippo (antirez). YouRec's original source and documentation use
MIT; its name and icon are reserved as branding. The complete upstream license
at revision `faf1815e82e1f2d5f03034a583363d3c3af464a2` is retained in
`app/src/main/assets/licenses/YouRec.txt`. MyRec uses a separate name and new
hippopotamus artwork.
The single-title presets also use the [YouRec title designs](https://github.com/antirez/YouRecApp/blob/dadc258/YouRec/TitleDesign.swift).

Application source is Kotlin and C11. Android framework APIs provide camera, decoding, encoding, audio routing, drawing, and storage. No Android UI or media library is bundled.

* RNNoise v0.1, Xiph.Org Foundation, BSD 3-Clause. Its C runtime and trained denoising network are built from the external source archive. [Source](https://github.com/xiph/rnnoise/tree/v0.1). The redistribution notice is included in the APK assets under `licenses/RNNoise.txt`.
* Qwen-ASR, Salvatore Sanfilippo, MIT, revision `924694251d9e0f18e5d86bbd06aa3ab5f870002d`. The external runtime is called through its C API. [Source](https://github.com/antirez/qwen-asr/tree/924694251d9e0f18e5d86bbd06aa3ab5f870002d). The license is included under `licenses/Qwen-ASR-runtime.txt`.
* Optional Qwen3-ASR-0.6B model weights, Qwen Team, Apache 2.0. The [Q4_K GGUF conversion by cstr](https://huggingface.co/cstr/qwen3-asr-0.6b-GGUF) is pinned at `58bd3202f835f46b24b17142cb503b0860c737a5`; the original tokenizer is pinned at Qwen revision `5eb144179a02acc5e5ba31e748d22b0cf3e303b0`. [Original model card](https://huggingface.co/Qwen/Qwen3-ASR-0.6B). Weights are downloaded separately and are not embedded in the APK.
* Optional [Qwen-ASR Hexagon fork](https://github.com/Ninnix/qwen-asr/tree/a48aecfdc925dbe16853f8544a2e7f8fa1e4a0cd), MIT. The fork uses the same `licenses/Qwen-ASR-runtime.txt` notice.
* [ggml](https://github.com/ggml-org/ggml/tree/1b7fc2e968acd728a254926a97e673ce375e0942), ggml authors, MIT. The C11 loader follows the GGUF Q4_K format. The optional Hexagon build also includes the ggml runtime and DSP kernels for captions and PPHumanSeg. Its notice is included under `licenses/ggml.txt`. The Hexagon build includes the SDK toolchain notice under `licenses/hexagon-toolchain.txt`.
* Kotlin standard library, JetBrains, Apache 2.0.
* ONNX Runtime 1.31.1, Microsoft, MIT with third-party notices. The ARM64 Android library provides CPU and WebGPU inference through its C API. [Source](https://github.com/microsoft/onnxruntime). Notices are bundled under `licenses/ONNX-Runtime.txt` and `licenses/ONNX-Runtime-ThirdParty.txt`.
* ncnn 20261020, Tencent, BSD 3-Clause with third-party notices. Its external ARM64 Vulkan runtime is called through the C API for Auto Background preview, using the same FP32 PPHumanSeg tensors. [Source](https://github.com/Tencent/ncnn/tree/20261020). The complete redistribution notice is bundled under `licenses/ncnn.txt`.
* PPHumanSeg FP32 model from OpenCV Zoo, revision `2027dd2f5a8a5746b5d4964900a0465afc6d3a53`, Apache 2.0. [Source](https://github.com/opencv/opencv_zoo/tree/2027dd2f5a8a5746b5d4964900a0465afc6d3a53/models/human_segmentation_pphumanseg). The bundled model's notice is `licenses/PPHumanSeg.txt`; no OpenCV runtime is included.
* Optional LavaSR v2 learned weights and its ONNX conversion, Apache 2.0. [Author's source](https://github.com/ysharma3501/LavaSR), [ONNX conversion](https://github.com/Topping1/LavaSR-ONNX). Notices are bundled under `licenses/LavaSR.txt` and `licenses/LavaSR-ONNX.txt`; model files are downloaded separately.

* Optional DeepFilterNet3 model, Hendrik Schröter and contributors, MIT/Apache-2.0. [Author's source and models](https://github.com/Rikorose/DeepFilterNet/tree/978576aa8400552a4ce9730838c635aa30db5e61). The pinned public mirror contains the same three ONNX graphs; the MIT notice is bundled under `licenses/DeepFilterNet.txt`.
* VoiceFixer architecture/code, Haohe Liu and contributors, MIT. [Source](https://github.com/haoheliu/voicefixer). The optional model weights originate from Haohe Liu et al., [VoiceFixer Model CheckPoint v3 (2021)](https://doi.org/10.5281/zenodo.5600188), **CC BY 4.0**. The [pinned ONNX conversion](https://huggingface.co/TigreGotico/audiosronnx-voicefixer/tree/aa259fa578b9d5f4c76fda3cd967f73542b0e15b) credits [Kazuhito Takahashi's exporter](https://github.com/Kazuhito00/VoiceFixer-ONNX/tree/8ee7c45b84e0a30bb1d2563b8b04231eba327e3d), MIT. Conversion does not replace the weights' license. Changes include ONNX conversion, fixed input-shape adaptation from 501 to 256 frames without changing learned tensors, C11 feature extraction/resampling, bounded processing windows and wet/dry mixing; no retraining. Code notices are `licenses/VoiceFixer.txt` and `licenses/VoiceFixer-ONNX.txt`; attribution and the full weights license are in `licenses/VoiceFixer-weights.txt`.

The MyRec hippopotamus launcher artwork was generated for this project with the
built-in image generation tool. Its source and prompt are under `docs/branding/`.
It does not reuse YouRec's reserved icon. The MyRec name and hippopotamus icon
are branding assets excluded from the source-code grant. Salvatore Sanfilippo
reserves the YouRec name and original icon. The source licenses grant no
permission to use either project's branding. Reference-derived test fixtures are identified in
`app/src/androidTest/assets/README.md` and are not production media assets.

Runtime revisions and file hashes are recorded in `runtimes.json` and `data/models.json`. The application code does not incorporate the external runtime implementation sources.

## Title fonts

The title editor bundles Atkinson Hyperlegible Next, Barlow Condensed, Archivo
Black, Bodoni Moda, Source Serif 4, Fraunces, IBM Plex Mono, Unbounded, and Caveat from YouRec's title
font distribution. Each family is licensed under the SIL Open Font License 1.1.
Its copyright notice and full license accompany the fonts under
`app/src/main/assets/title-fonts/` and `app/src/main/assets/licenses/Title-*.txt`.
