#!/usr/bin/env python3
"""Build the optional speech and person accelerators and matching DSP kernels."""
import hashlib, json, os, pathlib, shutil, subprocess, tarfile

root = pathlib.Path(__file__).resolve().parent.parent
specs = json.loads((root / 'runtimes.json').read_text())
sources = root / '.build/runtime-sources'
build = root / '.build/upstream-htp'
sdk = pathlib.Path(os.environ.get('HEXAGON_SDK_ROOT', '')).resolve()
android = pathlib.Path(os.environ.get('ANDROID_HOME', pathlib.Path.home() / 'Android/Sdk'))
ndk = pathlib.Path(os.environ.get('ANDROID_NDK_ROOT', android / 'ndk/28.2.13676358')).resolve()
if not (sdk / 'hexagon_sdk.json').exists() or not (ndk / 'build/cmake/android.toolchain.cmake').exists():
    raise SystemExit('Set HEXAGON_SDK_ROOT and ANDROID_NDK_ROOT to the SDK and NDK directories')

build.mkdir(parents=True, exist_ok=True)
def source(key, folder):
    spec = specs[key]
    src = sources / (folder + '-' + spec['revision'])
    if src.is_dir():
        return src.resolve()
    archive = build / 'source.tar.gz'
    subprocess.run(['curl', '-fsSL', '--retry', '3', spec['archive'], '-o', archive], check=True)
    if hashlib.sha256(archive.read_bytes()).hexdigest() != spec['sha256_archive']:
        raise SystemExit(key + ' source checksum mismatch')
    with tarfile.open(archive) as tar:
        tar.extractall(sources, filter='data')
    archive.unlink()
    return src.resolve()

src = source('qwen-asr-hexagon','qwen-asr')
ggml = source('ggml-hexagon','ggml')
native = build / 'native'
native.mkdir(exist_ok=True)
# Compile the fixed preview graph into tensor indices. Both accelerators
# read the same binary, so no additional weights travel in the APK.
param = root / 'app/src/main/assets/models/person-preview.param'
meta = json.loads((root / 'data/models.json').read_text())['person_preview']
if hashlib.sha256(param.read_bytes()).hexdigest() != meta['files'][0]['sha256']:
    raise SystemExit('Person graph checksum mismatch')
layers, indices = [], {'x': 0}
for line in param.read_text().splitlines()[3:]:
    op, _, ni, no, *fields = line.split()
    ni, no = int(ni), int(no)
    inputs = [indices[name] for name in fields[:ni]]
    if op == 'Split':
        for name in fields[ni:ni+no]:
            indices[name] = inputs[0]
        continue
    if op == 'Softmax':
        break
    assert no == 1 and op in ['Convolution','BinaryOp','ReLU','Interp','Concat']
    params = dict(s.split('=') for s in fields[ni+no:])
    inputs += [0] * (4-len(inputs))
    layers.append('    {%s,{%s},%s,%s,%s},' % (op, ','.join(map(str,inputs)),
                  params.get('0',0),params.get('1',0),params.get('3',0)))
    indices[fields[ni]] = len(layers)
header = native / 'person-layers.h'
graph = '\n'.join(layers)+'\n'
if not header.exists() or header.read_text()!=graph:
    header.write_text(graph)

versions = (81, 73, 75, 79, 85)
subprocess.run(['cmake', '-G', 'Ninja', '-B', native, '-S', root / 'scripts/hexagon',
    '-DQWEN_ROOT=' + str(src), '-DGGML_ROOT=' + str(ggml),
    '-DHEXAGON_SDK_ROOT=' + str(sdk), '-DPREBUILT_LIB_DIR=android_aarch64',
    '-DCMAKE_TOOLCHAIN_FILE=' + str(ndk / 'build/cmake/android.toolchain.cmake'),
    '-DANDROID_PLATFORM=28', '-DANDROID_ABI=arm64-v8a', '-DANDROID_STL=c++_static', '-DCMAKE_BUILD_TYPE=Release'], check=True)
subprocess.run(['cmake', '--build', native, '-j2', '--target','qwen_htp',
                *('htp-v'+str(v) for v in versions)], check=True)

libs = build / 'android/jniLibs/arm64-v8a'
licenses = build / 'android/assets/licenses'
libs.mkdir(parents=True, exist_ok=True)
licenses.mkdir(parents=True, exist_ok=True)
shutil.copyfile(next(sdk.glob('tools/HEXAGON_Tools/*/NOTICE.txt')), licenses / 'hexagon-toolchain.txt')
for version in versions:
    shutil.copy2(native / 'qwen/ggml/src/ggml-hexagon' / f'libggml-htp-v{version}.so', libs)
shutil.copy2(native / 'qwen/libqwen_asr_htp.so', libs)
shutil.copy2(native / 'libqwen_htp.so', libs)
