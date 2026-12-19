# diskinfer-android - Run ultra-large-parameter GGUF language models on edge Android devices

<div align="center">
  <a href="README.md">中文</a> | <a href="README_EN.md">English</a>
</div>

<div align="center">
  <img src="docs/screenshots/home-1.1.0-en.png" width="32%" alt="Home" />
  <img src="docs/screenshots/chat-1.1.0-en.png" width="32%" alt="Chat" />
  <img src="docs/screenshots/cluster-1.1.0-en.png" width="32%" alt="Cluster" />
</div>

diskinfer is a llama.cpp modification that uses an arena to swap disk weights during computation, enabling streaming model loading so that models much larger than the device's own RAM can run on low-RAM devices. During diskinfer inference, weights remain on disk and do not rely on system swap or mmap. At inference time, tensors are read into a fixed-size memory arena at compute-graph node granularity and evicted with LRU after use. The tradeoff is that the model is read from disk once per token, so running speed is basically proportional to disk read speed. For this reason, the largest model a device can run depends on the size of its largest single tensor or layer.

**Models and release downloads**: ModelScope repository [HornStudio/diskinfer-engine](https://www.modelscope.cn/models/HornStudio/diskinfer-engine) (models, Android APKs, engine/backend packs and Windows packages).

---
**Version 1.1.0 is released! This is a major update**:
🌟Termux is no longer required (TUI traces remain in the source, but it will no longer be shipped as a release)! It has become the AI Studio on your phone. Just install one APK and use it like a normal app to experience the thrill of burning through your disk (?
🌟Pipeline-parallel inference! You can now install diskinfer on all your old devices. In the same WLAN environment (or even remotely through FRP), the primary device automatically splits the model (with a manual option as well) and distributes it to secondary devices, then runs inference. It has advantages with multiple concurrent requests; with a single request it can also provide more memory. If you have enough devices and they are not extremely weak, you can increase the arena to a large value so that the model can be fully unloaded into RAM. Speed will then improve noticeably and the devices will be fully utilized.
🌟Beginner-friendly experience! This app provides an extremely simple workflow and a complete model download entry point, similar to LM Studio's download logic: simple and fast.
🌟The Stable Diffusion module (based on Local Dream, currently attempting streaming image generation) and the fine-tuning module (based on qvac, currently attempting streaming unload during fine-tuning) are now available! Gemma3, Qwen3, and Llama architectures are supported. Take on alchemy training on your phone.
🌟Customizable backends! We created a zip backend packaging format that can update the internal engine or add new engines. The release includes many backends that the original APK never had, and you can add them yourself. Updates to the diskinfer backend engine will also be distributed through this format.
🌟We partially ported NewAPI. Your old phone can now act as a relay station, although functionality is still incomplete. For more features, use the original NewAPI or the Windows version of diskinfer.
🌟More customizable settings! Please explore; there are also many clever little touches hidden inside…

## Supported devices

- `arm64-v8a`
- `armeabi-v7a` (note: after installing this version, Fine-tune and Create disappear from the status bar because they cannot run and are difficult to adapt)
- `x86_64` (note: although Fine-tune and Create appear in this version, they are still unusable, even with a translation layer)
- Android version requirement: `8.1.0` or later

## About backends

The Universal APK bundles only two inference backends:

1. **diskinfer**: the disk-streaming fork, supporting arena, the MoE fast path, layer progress, and cluster parameters.
2. **llama.cpp**: the original CPU `llama-server`, used for conventional in-memory inference.

Optional engines such as Vulkan and Snapdragon NPU are no longer packed into the Universal APK; they are distributed as separate zip engine packs.

## Main features

- Local GGUF model import, scanning, searching, downloading, and remote Range model mounting
- Android-style chat: Markdown, code blocks, reasoning traces, token / speed / first-token metrics, session history, attachments, and stop generation
- Android clusters: discovery, primary/secondary switching, full-model and shard distribution, layered chains, and worker monitoring
- armv7a cluster entry and native cluster parameters
- OpenAI / Anthropic-compatible API relay and API Key management
- Engine pack import, deletion, and ABI display
- External JSON language packs: Simplified Chinese, English, and Traditional Chinese
- An AI Studio designed with Material 3

## Upstream synchronization

- Baseline: `ggml-org/llama.cpp` master `16f090f92c0e2ac6dfddcaf93589a9b158c598c7`
- CMake version: `1.1.0-dev`
- Fork patch: `patch/disk-stream-master-16f090f.patch`

## Build the App

JDK 17, Android SDK 37, and the Gradle wrapper are required. The repository already includes `gradlew`.

```powershell
cd diskinfer-android
.\gradlew.bat assembleRelease
```

Output:

```text
app/build/outputs/apk/release/app-release.apk
```

By default, a universal APK for all three ABIs is built. Optional parameters:

```powershell
.\gradlew.bat assembleRelease -Parm64Only
.\gradlew.bat assembleRelease -Parm32Only
.\gradlew.bat assembleRelease -Px86Only
```

## Build the built-in engines

The App's `.so` files are actually static Android ELF executables renamed to `.so` so that Android extracts them into `nativeLibraryDir`.

```powershell
pwsh -File build/build-android-app-engines.ps1 -Mode all `
  -UpstreamSource H:\src\llama.cpp `
  -OutputRoot build\out\app-engines
```

- `diskinfer`: build `llama-diskui` from `src/llama.cpp-fork`
- `llamacpp`: build `llama-server` from a clean upstream checkout
- Output: `build/out/app-engines/<abi>/libdiskinfer-engine.so` and `libllamacpp-engine.so`

The build script does not generate a TUI release zip.

## Engine zip packs

Package the build output into a format the App can import:

```powershell
python build/package-app-engine-zips.py `
  --binaries build/out/app-engines `
  --output build/out/engine-packs
```

Outputs:

- `diskinfer-engine.zip`
- `llamacpp-engine.zip`
- `diskinfer-llamacpp-engines.zip` (the two packs above + SHA-256)

The structure of each engine zip is:

```text
engine.json
bin/arm64-v8a/engine
bin/armeabi-v7a/engine
bin/x86_64/engine
```

Import an inner zip from **Settings → Engine pack** in the App.

## Native TUI / Termux toolchain

All original repository content is retained:

- `src/llama.cpp-fork`
- `src/PATCHES.md`
- `src/UPSTREAM.txt`
- `device/`
- `build/build-android.ps1`
- `build/build-android.sh`
- `build/package-android.sh`
- `build/release/`

They can still independently build `disktui`, `diskrun`, `llama-completion`, and Termux/adb installation packages. This delivery no longer includes a new TUI zip; the App release and the native TUI source do not replace each other.

## License

The repository's native code follows [LICENSE](LICENSE). llama.cpp / ggml are MIT; external modules and model weights follow their respective upstream licenses.
