> **1.1.1 update (optional backend):** the QNN runtime (assets/creation/qnnlibs, ~250 MB) and the DiT engine (assets/creation/dit, ~56 MB) are **no longer inside the APK**. They moved to the optional creation backend package (tools/optional-backends, kind=creation) which installs to files/optional-backends/creation/<id>/ with runtime_libs/ + dit/; CreationStore now uses those directories directly and the 画图 tab only appears after import. Paths below that mention assets/creation/qnnlibs|dit are historical build notes.

> **Lead integration update (dev):** the prebuilt arm64 `libstable_diffusion_core.so` is now packaged as `libcreation_core.so`; MuMu ARM translation was fixed by not passing x86 `/system/lib64` in `LD_LIBRARY_PATH`. Actual 512×512 generation was verified on MuMu. The notes below remain as build background.
>
# Creation feature — implementation handoff

Status: **UI, model library, importer, downloader and engine facade are complete and compile-checked.
Native generation is deliberately unavailable until the Local Dream artifacts below are built and
packaged. The UI reports that honestly and never fabricates an image.**

- Upstream reference: [xororz/local-dream](https://github.com/xororz/local-dream)
- Upstream license: **Attribution-NonCommercial 4.0 International (CC BY-NC 4.0)** — this port is
  distributed under the same NonCommercial terms. See §12.
- Local checkout used for this work: `F:\work\gh\local-dream` (shallow clone is enough for reading;
  the native build needs `--recurse-submodules`).

---

## 0. TL;DR for the Lead

1. No shared file was edited. All new code lives under
   `app/src/main/java/com/hornstudio/diskinfer/creation/` plus
   `app/src/main/java/com/hornstudio/diskinfer/ui/CreationScreen.kt`.
2. Add `CreationScreen()` as a fourth tab (`tab == 3`) in `MainActivity.kt` — exact snippet in §2.
3. Add one manifest permission (`EXECUTE_PRIVATE_BINARY`) and optionally `largeHeap` — §3.
4. Gradle needs **no new dependencies**. Only if you want to build the native core inside Gradle:
   §4.2. The recommended path is to build once in the Local Dream checkout and drop the `.so`
   into `jniLibs` (§6).
5. Copy the native artifacts exactly as listed in §5. Until then the Creation tab shows
   **“创作引擎未就绪”** with the remaining build steps and a disabled Generate button.
6. Build serially. A standalone offline Kotlin 2.2.10 + Compose-compiler typecheck of the new files
   passed; the real Android build still has to be run by you.

---

## 1. What was delivered

### New production files (all owned by this feature)

```
app/src/main/java/com/hornstudio/diskinfer/creation/
├── CreationTypes.kt        enums, params, engine status, device capability helpers, formatting
├── CreationCatalog.kt      fixed Local Dream model catalog (21 entries, package file lists, defaults)
├── CreationLayout.kt       fixed on-disk layouts, type detection, config.json, patch scanning
├── CreationStore.kt        model library, zip import, manifest, asset extraction, selection/prefs
├── CreationDownloader.kt   HF / hf-mirror downloads, resumable HTTP, repo search, repo zip import
├── CreationEngine.kt       real native-process facade + SSE client + availability inspection
├── CreationImages.kt       PNG save to MediaStore (API 29+) or Pictures (API 26–28)
└── CreationViewModel.kt    Compose state, generation, import/download, online search
app/src/main/java/com/hornstudio/diskinfer/ui/CreationScreen.kt   public @Composable entry
app/src/main/assets/creation/NOTICE.txt                 attribution / modification notice
app/src/main/assets/creation/LICENSE-local-dream.txt    full CC BY-NC 4.0 license text
docs/creation-handoff.md                                 this file
```

The feature is self-contained: it does not reference `AppViewModel`, `MainActivity`,
`SettingsScreen`, `HomeScreen`, `RunScreen`, the GGUF `ModelsRepository`, or the existing
`ModelCatalog`. It only shares the Compose theme/resources (`R.drawable.ic_ms_*`) and the app
package.

### Public entry signature

```kotlin
package com.hornstudio.diskinfer.ui

@Composable
fun CreationScreen(modifier: Modifier = Modifier)
```

It obtains its own `CreationViewModel` through `viewModel()`. Because the ViewModel is scoped to the
Activity’s `ViewModelStore`, tab switches keep the model selection, parameters and result. Leaving
the Activity clears it and stops the native process (`onCleared`).

---

## 2. `MainActivity.kt` integration (exact changes)

Add the import:

```kotlin
import com.hornstudio.diskinfer.ui.CreationScreen
```

Add a bottom-bar item after the existing 设置 item (append as index 3 so current branches do not
shift):

```kotlin
NavigationBarItem(
    selected = tab == 3,
    onClick = { tab = 3 },
    icon = { Icon(painterResource(R.drawable.ic_ms_brush), contentDescription = null) },
    label = { Text("创作") },
)
```

Add the branch to the `when (tab)` block, before the `else -> SettingsScreen(...)` arm:

```kotlin
3 -> CreationScreen()
```

No other change is required:

- The existing `BackHandler(enabled = tab != 0 && !showModelSearch) { tab = 0 }` already covers tab 3.
- The existing top bar actions only branch on `tab == 0`/`1`; CreationScreen renders its own
  header, library and import actions.
- The existing `Scaffold` padding is applied to the content `Box`; `CreationScreen` fills it.

Optional: when `tab == 3`, suppress the “添加模型” top-bar action for tab 0 (no change needed
because the current `when (tab)` only matches 0/1).

---

## 3. `AndroidManifest.xml` changes (exact)

Add next to the existing `INTERNET` permission:

```xml
<!-- Android 16+ gating for executing app-private binaries. Local Dream declares it
     too; older releases ignore unknown permissions. -->
<uses-permission android:name="android.permission.EXECUTE_PRIVATE_BINARY" />
```

Recommended on the `<application>` tag:

```xml
android:largeHeap="true"
```

Rationale: native model memory is **not** affected by `largeHeap` (it is native heap/ashmem), but
the Java heap holds the Base64-decoded PNG/JPEG bytes and one or two `Bitmap`s at 1024². On low-RAM
devices the default 256 MB Java heap can be tight; `largeHeap` is cheap insurance.

Do **not** add storage permissions: the app already declares
`READ_EXTERNAL_STORAGE` and `WRITE_EXTERNAL_STORAGE` with `maxSdkVersion="28"`. MediaStore saves on
API 29+ need no permission; API 26–28 request `WRITE_EXTERNAL_STORAGE` at runtime from
`CreationScreen`.

Do **not** add a foreground service for this implementation. Generation runs in
`CreationViewModel`/`viewModelScope` while the screen is visible. Consequence: if the user
backgrounds the app or the process is killed, generation stops (the native process is killed in
`onCleared`). A background service is a possible follow-up; it would need:

```xml
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
<service
    android:name=".creation.CreationBackendService"
    android:exported="false"
    android:foregroundServiceType="dataSync" />
```

plus a `CreationBackendService` class (not delivered). Until that exists, do not declare the
service.

Networking: the app already has `INTERNET` and `usesCleartextTraffic="true"`. Downloads go to
HuggingFace/hf-mirror over HTTPS. No network-security-config change is needed.

---

## 4. Gradle changes

### 4.1 Required: none

The feature uses only dependencies already present in `app/build.gradle.kts`:

| API used | Existing dependency |
|---|---|
| Compose Material3 / foundation / runtime | `androidx.compose.*` via BOM |
| `viewModel()` | `androidx.lifecycle:lifecycle-viewmodel-compose` |
| `rememberLauncherForActivityResult`, `BackHandler` | `androidx.activity:activity-compose` |
| `ContextCompat` | `androidx.core:core-ktx` |
| coroutines / `viewModelScope` | `kotlinx-coroutines-android` |
| `org.json`, `HttpURLConnection`, `ZipInputStream` | Android platform / JDK |
| PNG save | `MediaStore` / `FileOutputStream` |

No OkHttp, no Room, no DocumentFile, no new image library.

The existing `packaging { jniLibs { useLegacyPackaging = true } }` is **required** and already
present: it makes AGP extract `libcreation_core.so` into `nativeLibraryDir` with the execute bit so
`ProcessBuilder` can run it (Local Dream relies on the same behavior). `targetSdk = 28` is also
required: Android 10+ blocks executing binaries from app-writable directories for targetSdk ≥ 29,
and Android’s `/data/app` native-library exec path is the one Local Dream uses.

Optional but recommended, to store the DiT engine/fastrpc skels uncompressed in assets:

```kotlin
androidResources {
    noCompress += listOf("so")
}
```

This is not strictly needed — `CreationStore.ensureAssets()` copies assets to `files/creation/` and
sets the execute bit, which works with compressed assets too. It only reduces first-run copy time.

### 4.2 Optional: `externalNativeBuild` (only if you choose to build the core in-tree)

**Recommended path is §6: build once in the Local Dream checkout and copy the prebuilt `.so`.**
Building the core in this repo would mean vendoring `app/src/main/cpp` from Local Dream (C++ with 12
submodules: MNN, stable-diffusion.cpp, xtensor, tokenizers-cpp, zstd, cpp-httplib, nlohmann/json,
stb, QNN SampleApp patch, …), which is far larger than this feature and would collide with the
existing `jniLibs` ownership. If you still want Gradle to drive it, the exact DSL is:

```kotlin
android {
    // Only needed for the externalNativeBuild path. Local Dream presets target NDK r28;
    // the machine used here has NDK 30.0.16248370 installed under the SDK.
    ndkVersion = "28.2.13676358"

    defaultConfig {
        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DQNN_SDK_ROOT=$qnnSdkRoot",          // see §6, must exist
                    "-DANDROID_STL=c++_static",
                    "-DANDROID_PLATFORM=android-21",
                    "-DCMAKE_POLICY_VERSION_MINIMUM=3.10",
                )
                cppFlags += "-O3"
            }
        }
    }

    externalNativeBuild {
        cmake {
            // Your vendored copy, not this repo's.
            path = file("src/main/cpp/creation/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}
```

with a wrapper `CMakeLists.txt` that sets `QNN_SDK_ROOT` and delegates to Local Dream’s
`app/src/main/cpp/CMakeLists.txt`. This will produce
`build/intermediates/cxx/.../obj/arm64-v8a/libstable_diffusion_core.so`; rename it to
`libcreation_core.so` and let AGP package it. The DiT engine is a **separate** CMake project
(`cpp/dit/CMakeLists.txt`) and needs the Hexagon SDK; it cannot be built by the same
`externalNativeBuild` block. That is the main reason the prebuilt path is recommended.

### 4.3 ABI

The native core from Local Dream is **arm64-v8a only**. The app still builds all three ABI splits;
`CreationEngine.inspect()` checks `Build.SUPPORTED_ABIS` and reports “当前设备 ABI 不含 arm64-v8a”
on armeabi-v7a/x86_64 devices. If you later build an x86_64 core for emulator testing, put it under
`jniLibs/x86_64/libcreation_core.so` and the same code will pick it up (also build
`libdit_engine.so` for x86_64 if testing DiT).

---

## 5. Native artifacts to package

Place these exactly (paths are relative to `app/src/main/`):

| Path | Source in Local Dream | Required for |
|---|---|---|
| `jniLibs/arm64-v8a/libcreation_core.so` | `app/src/main/jniLibs/arm64-v8a/libstable_diffusion_core.so` (renamed) | everything |
| `assets/creation/dit/libdit_engine.so` | `app/src/main/jniLibs/arm64-v8a/libdit_engine.so` | DiT: Z-Image / Klein / Qwen Image / Krea 2 |
| `assets/creation/dit/libggml-htp-v79.so`, `v81`, `v85` | `app/src/main/assets/ditlibs/*` | DiT on Hexagon HTP v79+ |
| `assets/creation/qnnlibs/*.so` | `app/src/main/assets/qnnlibs/*` produced by `cpp/build.sh` | SD1.5 NPU / SDXL / Anima |
| `assets/creation/qnn-notices/LICENSE.pdf`, `NOTICE.txt`, `QNN_NOTICE.txt` | `build/android/qnn-notices/*` | license compliance (not loaded at runtime) |

Why `libdit_engine.so` is in assets, not `jniLibs`: the ownership rule for this task allows only
new `jniLibs/<abi>/libcreation*.so`. The core `dlopen`s `libdit_engine.so` from
`--lib_dir`, and `CreationStore.ensureAssets()` copies it to
`files/creation/dit/libdit_engine.so` and sets the execute bit. `CreationEngine` passes
`--lib_dir files/creation/dit`, so the fixed filename inside the file system is preserved.
FastRPC skels (`libggml-htp-v*.so`, `libQnnHtpV*Skel.so`) are copied to
`files/creation/runtime_libs` and exported via `ADSP_LIBRARY_PATH`/`DSP_LIBRARY_PATH`, exactly like
Local Dream’s `BackendService`.

`assets/creation/qnnlibs` must contain at least `libQnnHtp.so` and `libQnnSystem.so`; the facade
treats those as the readiness gate. The full Local Dream set also includes
`libQnnHtpV{68,69,73,75,79,81,85}Stub.so`, `libQnnHtpV*.so` (hexagon) and `libQnnHtpV*Skel.so`;
copy the whole `qnnlibs` directory, don’t cherry-pick.

`CreationStore.ensureAssets` behavior: every file in `assets/creation/qnnlibs` and
`assets/creation/dit` is copied when missing or when its size differs from the asset. There is no
version stamp, so after replacing a same-size `.so` wipe
`files/creation/runtime_libs` / `files/creation/dit` once (or bump the APK version; the copy check
also compares `available()` size only, not mtime). This is a deliberate simplification over Local
Dream’s version stamp; note it for release QA.

---

## 6. Native build / packaging runbook

### 6.1 Prerequisites

- Local Dream source with submodules:
  `git clone --recurse-submodules https://github.com/xororz/local-dream.git F:\work\gh\local-dream`
- Android NDK r28 (Local Dream `CMakePresets.json` hardcodes `/data/android-ndk-r28`; override
  `ANDROID_NDK_ROOT`). Core build also works with newer NDKs.
- Qualcomm AI Runtime SDK **2.51.0.260929** (`QNN_SDK_ROOT`) — license-gated download. The core’s
  CMake reads `${QNN_SDK_ROOT}/examples/QNN/SampleApp/SampleApp`, applies `SampleApp.patch`, and
  copies `libQnnHtp.so`, `libQnnSystem.so`, `libQnnHtpV*Stub.so`, `libQnnHtpV*.so` and skels.
- Hexagon SDK 6.7+ (`HEXAGON_SDK_ROOT`) **only for DiT**; skip if you only ship SD1.5/SDXL.
- CMake 3.22+ and Ninja on `PATH`, bash (Git Bash on Windows), JDK for Gradle.

### 6.2 Build the core

```bash
cd F:/work/gh/local-dream/app/src/main/cpp
export ANDROID_NDK_ROOT=/c/Users/Horn.Studio/AppData/Local/Android/Sdk/ndk/<r28>
export QNN_SDK_ROOT=/c/QNN/2.51.0.260929          # wherever you installed it
bash build.sh
```

`build.sh` runs `cmake --preset android-release` + `cmake --build --preset android-release`, then
copies:

- `build/android/bin/arm64-v8a/libstable_diffusion_core.so` → `app/src/main/jniLibs/arm64-v8a/`
- `build/android/qnnlibs/*.so` → `app/src/main/assets/qnnlibs/`
- `build/android/qnn-notices/*` → `app/src/main/assets/licenses/qnn-2.51.0.260929/`

### 6.3 Build the DiT engine (optional, DiT models only)

```bash
cd F:/work/gh/local-dream/app/src/main/cpp/dit
export ANDROID_NDK_ROOT=/c/Users/Horn.Studio/AppData/Local/Android/Sdk/ndk/29.0.14206865
export HEXAGON_SDK_ROOT=/c/Hexagon/6.7.0.0
bash build.sh
```

Outputs `app/src/main/jniLibs/arm64-v8a/libdit_engine.so` and
`app/src/main/assets/ditlibs/libggml-htp-v{79,81,85}.so`.

### 6.4 Copy into Horn AI.Studio

PowerShell (from `F:\Diskinfer\android-client`):

```powershell
$src = "F:\work\gh\local-dream\app\src\main"
$dst = "F:\Diskinfer\android-client\app\src\main"

New-Item -ItemType Directory -Force "$dst\assets\creation\dit","$dst\assets\creation\qnnlibs","$dst\assets\creation\qnn-notices" | Out-Null

Copy-Item "$src\jniLibs\arm64-v8a\libstable_diffusion_core.so" "$dst\jniLibs\arm64-v8a\libcreation_core.so" -Force
Copy-Item "$src\jniLibs\arm64-v8a\libdit_engine.so" "$dst\assets\creation\dit\libdit_engine.so" -Force
Copy-Item "$src\assets\ditlibs\*.so" "$dst\assets\creation\dit\" -Force
Copy-Item "$src\assets\qnnlibs\*.so" "$dst\assets\creation\qnnlibs\" -Force
Copy-Item "F:\work\gh\local-dream\app\src\main\cpp\build\android\qnn-notices\*" "$dst\assets\creation\qnn-notices\" -Force
```

Verify:

```powershell
& "C:\Program Files\Android\Android Studio\jbr\bin\javap.exe" -version 2>$null
# better: use llvm-readelf from the NDK
& "$env:ANDROID_NDK_ROOT\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-readelf.exe" -h "$dst\jniLibs\arm64-v8a\libcreation_core.so" | Select-String "Machine|Type"
```

Expect `ELF64`, `AArch64`, `Type: EXEC` (or DYN with an entry point). The file must be executable:
AGP’s legacy packaging preserves the mode. Confirm after install with
`adb shell ls -l /data/app/.../lib/arm64/libcreation_core.so`.

### 6.5 Fallback without QNN SDK: unpack the published APK

If you have a Local Dream APK built for arm64:

```powershell
# 1. unzip LocalDream_armv8a_*.apk
# 2. copy lib/arm64-v8a/libstable_diffusion_core.so -> jniLibs/arm64-v8a/libcreation_core.so
# 3. copy lib/arm64-v8a/libdit_engine.so            -> assets/creation/dit/
# 4. copy assets/qnnlibs/*.so                        -> assets/creation/qnnlibs/
# 5. copy assets/ditlibs/*.so                        -> assets/creation/dit/
```

This gives exactly the same binaries but only for the APK’s QNN SDK version. It is the fastest way
to smoke-test the integration; do a source build for release. Keep the APK’s QNN notices.

---

## 7. Engine protocol (for debugging the integration)

`CreationEngine` starts one process per selected model/resolution and reuses it until the model,
size or app lifecycle changes:

```
libcreation_core.so
  --type <sd15cpu|sd15npu|sdxl|sdxlmnn|anima|zimage|klein|qwen21|krea2turbo>
  --model_dir <files/creation/models/<id>>
  --port 18087
  --no_img2img
  [--lib_dir <files/creation/runtime_libs>]      # QNN types
  [--lib_dir <files/creation/dit>]               # DiT types
  [--lowram]                                     # SDXL / Anima
  [--patch <model_dir>/<size>.patch]             # SD1.5 NPU + non-512
```

Environment (same as Local Dream `BackendService.startBackend`):

- `LD_LIBRARY_PATH=<runtime_libs>:/system/lib64:/vendor/lib64:/vendor/lib64/egl`
- `DSP_LIBRARY_PATH=<runtime_libs>`
- DiT only: `ADSP_LIBRARY_PATH=<runtime_libs>;/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/dsp`
  (Local Dream also probes the Mali SoC directory into `LD_LIBRARY_PATH`; the facade keeps the
  standard paths only. Add `BackendService`’s Mali probe if a QNN model fails to find OpenCL/GL.)

HTTP (localhost only, `Proxy.NO_PROXY`):

- `GET /health` → any 2xx means ready. Startup is considered failed after 120 s.
- `POST /generate`, JSON body:
  `prompt`, `negative_prompt`, `steps`, `cfg`, `seed`, `width`, `height`, `scheduler`,
  `denoise_strength`, `use_opencl`, `preview_format:"jpeg"`, `output_format:"png"`,
  `show_diffusion_process:true`, `show_diffusion_stride:1`.
- Response is `text/event-stream`. `data:` lines are JSON:
  - `{"type":"progress","step":n,"total_steps":m,"image":"<base64 jpeg>","format":"jpeg"}`
  - `{"type":"complete","image":"<base64 png>","format":"png","seed":n,"width":w,"height":h,
    "channels":4,"generation_time_ms":ms,"first_step_time_ms":ms}`
  - `{"type":"error","message":"..."}`
- Cancellation = close the HTTP connection; the native side aborts when the SSE write fails.

Port **18087** was chosen to avoid `8081` (Local Dream) and `4000` (this app’s API). It is a
compile-time constant (`CreationEngine.PORT`). If a future version needs multiple creation
sessions, make it configurable.

Model layouts validated before launch (`CreationLayout`), matching
`app/src/main/cpp/src/main.cpp:createPipeline()`:

| type | required files (`vae_encoder` optional because we pass `--no_img2img`) |
|---|---|
| sd15cpu | tokenizer.json, clip_v2.mnn, unet.mnn, vae_decoder.mnn, pos_emb.bin, token_emb.bin |
| sd15npu | tokenizer.json, clip_v2.mnn, unet.bin, vae_decoder.bin, pos_emb.bin, token_emb.bin |
| sdxl | tokenizer.json, clip.mnn, clip_2.mnn, unet.bin, vae_decoder.bin, pos_emb.bin, token_emb.bin, pos_emb_2.bin, token_emb_2.bin |
| sdxlmnn | same as sdxl with .mnn instead of .bin |
| anima | tokenizer.json, tokenizer_t5.json, clip.bin, unet_part1.bin, unet_part2.bin, vae_decoder.bin, token_emb.bin |
| zimage/klein/qwen21/krea2turbo | tokenizer.json, llm.gguf, vae.safetensors, dit.safetensors **or** dit.gguf, + llm_vision.gguf for qwen21/krea2turbo |

Model directories live in `filesDir/creation/models/<id>/` with a `creation-manifest.json`. Zips are
flattened on import (Local Dream’s downloader does the same), so a package with a top-level folder
works. DiT marker files (`ZIMAGE`, `KLEIN`, `QWEN_IMAGE_2_1`, `KREA_2_TURBO`) are written on
install.

---

## 8. Model catalog, add-model and search behavior

- The catalog is **fixed and offline**: 21 entries copied from Local Dream’s `ModelRepository`:
  7 DiT (Z-Image Turbo, FLUX.2 Klein 4B/9B, FLUX.3 Image Klein, Qwen Image 2.1 / Turbo, Krea 2
  Turbo), 4 SDXL (CyberRealistic v10 / DMD2, Illustrious v16 / DMD2), 5 SD1.5 NPU and 5 SD1.5 MNN
  CPU. Names, approximate sizes, package file lists, download paths, generation sizes and default
  prompts come from `data/Model.kt` / `GenerationDefaults.kt`.
- **Recommended defaults** are marked in the catalog: Z-Image Turbo, Klein 4B, Qwen Image 2.1
  Turbo, Krea 2 Turbo, Illustrious v16 DMD2, CyberRealistic v10 DMD2, Anything V5 CPU, QteaMix CPU.
  The list renders with no network access.
- “Add model”/“search model” UI is analogous to the existing GGUF library: search field, filter
  chips (全部/推荐/SD1.5/SDXL/DiT/已安装), per-model cards with size/type/tags, download progress,
  delete with confirmation, and a separate “已安装的自定义模型” section for imported layouts that
  are not in the catalog.
- Downloads go through `HttpURLConnection` with Range resume, 256 KiB buffers, 20 s connect /
  60 s read timeouts, free-space checks and a HuggingFace → hf-mirror fallback. The source toggle in
  the library selects which host is tried first. Both use the same repo-relative paths.
- Local import: SAF `OpenDocument` → copy → unzip → layout validation → atomic-ish swap into the
  library. Type can be forced (auto / 9 backend types), which is required for third-party DiT
  packages without marker files. Imported zips are deleted on success, kept on failure for retry.
- Optional “在线仓库” tab queries the HF/hf-mirror model API and only offers `.zip` files. Generic
  Diffusers repositories cannot be installed without conversion; the tab says so and the importer
  reports the missing layout.
- **ModelScope is not mapped.** Its revisions/paths and archive layouts differ from the HF
  packages, and mapping them blindly would produce broken installs. This is listed as a limitation,
  not hidden. hf-mirror is supported because it mirrors the exact HF path space.
- The app never uploads prompts/images; all generation is local once a model is installed.

---

## 9. Minimal-memory SD loading: research and recommendations

### 9.1 What this project can and cannot reuse

`diskinfer` (already shipped in `jniLibs/*/libdiskinfer-engine.so`) is a **disk-streaming LLM**
engine: the model file is only referenced by path, and the engine reads weights from disk as the
graph executes, using a tiny arena (README: “模型只记录路径、不复制，推理时引擎按计算图节点从磁盘
读权重，用极小的 arena 跑大模型”). Its source is not in this repository, and its runtime is
built around GGUF/llama.cpp graph scheduling, not Stable Diffusion MNN/QNN graphs. It cannot be
reused for image models simply by pointing it at a `.safetensors`.

Local Dream’s current engine is the opposite trade-off: **resident weights** (with `--lowram`
stage offloading for SDXL/Anima and `te=disk` for the DiT text encoder). Readiness for this port is
therefore “Local Dream engine available”, not “diskinfer-like streaming”.

### 9.2 Techniques Local Dream already implements (verified in the checkout)

| Technique | Where | Effect |
|---|---|---|
| mmap + `createFromBuffer` for MNN models | `src/MnnUtils.hpp:createMnnInterpreterMmap` | avoids `createFromFile`’s ~2× anonymous copy; source stays file-backed and reclaimable; `MADV_SEQUENTIAL`; mapping unmapped after MNN copies |
| mmap FP16 token embeddings | `src/MemUtils.hpp`, `src/TextEncoder.hpp` | only prompt-token rows fault in; pages are clean/reclaimable |
| MNN `BackendConfig::Memory_Low` + `Precision_Low` | `src/MnnUtils.hpp`, `src/PipelineSdxlMnn.hpp` | lower activation precision / memory plan |
| release per-stage MNN models (`releaseModel`) | `PipelineSd15Cpu`, `PipelineSdxlMnn` | idle CPU models do not stay resident |
| QNN `--lowram` stage loading | `PipelineSdxl`, `PipelineAnima` | load CLIP → release, load UNet → release, load VAE → release |
| split UNet (`unet_part1.bin` / `unet_part2.bin`) | `PipelineAnima` | never hold both halves when `--anima_seq_dit` |
| QNN spill-fill sharing | `PipelineSdxl::spillFillGroupBytes` | one shared buffer across UNet/VAE contexts instead of per-context buffers |
| zstd patch applied in memory | `QnnRuntime.hpp:applyZstdPatchToBuffer` | resolution variants without storing a second full UNet; patch buffer freed after context init |
| VAE tiling | `Pipeline.vae_tile_size` / `Tiling.hpp` | decode large images in tiles |
| DiT text encoder disk streaming (`params_backend="te=disk"`) | `PipelineDit.hpp` / `DitEngine.h` | the LLM text encoder is streamed rather than held resident |
| `--no_img2img` | `main.cpp` | skips VAE encoder + inpaint support, saving a model’s worth of RAM |
| distilled models (DMD2 / Turbo / LCM) | catalog defaults | fewer steps = less total memory bandwidth/time |

### 9.3 Recommendations for a genuinely low-memory image path

These are ordered by effort/impact. They are **not implemented** in this handoff; the current
facade is honest about that.

1. **Make the file layout execution-ordered and indexed.** Store each tensor with `(offset, size,
   dtype)` in a sidecar index, ordered by graph execution. Sequential reads make the page cache and
   UFS readahead effective; random tensor access destroys streaming throughput.
2. **Map, don’t read.** Use `mmap(PROT_READ, MAP_PRIVATE)` for weight regions, `madvise(MADV_SEQUENTIAL)`
   for the next block and `MADV_DONTNEED` after a block is consumed. Read-only file-backed pages are
   reclaimed under pressure instead of becoming anonymous memory. This is the same reasoning as
   Local Dream’s MNN mmap change and stable-diffusion.cpp’s mmap work
   ([PR #1414](https://github.com/leejet/stable-diffusion.cpp/pull/1414)).
3. **Block streaming with double buffering.** Load block *i+1* while computing block *i*; keep at
   most two block buffers resident. On Android use `O_DIRECT`/aligned reads or a bounded prefetch
   queue; bound readahead so it cannot exceed the memory budget. This is the image analogue of
   diskinfer’s per-node disk reads.
4. **Chunk the runtime, not just the weights.** QNN contexts are per-graph and cannot stream a
   monolithic `unet.bin`. To stream the UNet you must export it as per-block graphs (or at minimum
   two halves, as Anima does), then load/teardown each block context. This is the largest native
   change and the real blocker for “SD on 8 GB phones”.
5. **Quantize aggressively, dequantize in-kernel.** FP8/INT8 per-channel weights for QNN, Q4_0/Q4_K
   GGUF for CPU/DiT, FP16 norms/biases; keep the VAE decoder at higher precision. DiT packages
   already ship FP8 or MXFP4 weight files. Weight-only quantization cuts both I/O and resident
   memory; activation memory is then dominated by attention at the chosen resolution.
6. **Stage and offload.** Text encoder → UNet/DiT → VAE decoder, releasing each stage before the
   next. Local Dream’s `--lowram` does this within a process; a future loader can additionally
   `munmap`/close stage files. Keep the text encoder on disk (`te=disk`) or in a small mmap window
   since it runs once per prompt.
7. **Bound the output path.** VAE tiling (`vae_tile_size`), sequential decode, and direct PNG
   encoding from the tile buffer avoid a full-image temporary. On the Kotlin side, do not keep
   Base64 strings and decoded `Bitmap`s simultaneously: the facade already decodes progress previews
   at half resolution and drops the Base64 string immediately.
8. **Android memory hygiene.** Native PSS is what matters; `largeHeap` does not change it. Watch
   `dumpsys meminfo <pkg>`, `showmap`, major page faults and `/proc/<pid>/io`. Avoid `mlock`; let
   the kernel evict clean weight pages. Storage speed (UFS 3.1+) matters more than CPU for a
   streaming loader, so measure `read` throughput before optimizing kernels.
9. **Measure per stage.** Log peak RSS/PSS, bytes read, page faults, per-step time and first-step
   time. A streaming loader that reads 2 GB per step is slower than a resident 1.1 GB SD1.5 model;
   the right target for SD1.5 is “text encoder + current UNet block + VAE tile resident”, for SDXL
   “two UNet halves max”, and for 8–14 GB DiT packages “bounded block window + quantized weights”.

### 9.4 Honest status / next steps

- Current port: resident Local Dream engine with `--lowram` for SDXL/Anima, `--no_img2img`, QNN
  spill-fill sharing and VAE tiling as shipped upstream. Memory is therefore Local Dream’s, not
  diskinfer’s.
- The only memory work this feature adds is on the Kotlin side: half-resolution previews, no
  duplicate Base64/Bitmap retention, PNG save streaming, and `--no_img2img` to drop the VAE encoder.
- A true streaming SD loader requires native changes in a fork of Local Dream / stable-diffusion.cpp
  (per-block graphs + mmap block loader). If that happens, only `CreationEngine.ensureServer()` and
  the model-layout validation need to change; the UI/ViewModel/import surface stays the same.

References:

- [xororz/local-dream](https://github.com/xororz/local-dream) — engine, catalog, lowram/stage logic
- [leejet/stable-diffusion.cpp PR #1414 — memory-mapping model weights](https://github.com/leejet/stable-diffusion.cpp/pull/1414)
- [Alibaba MNN LLM runtime tuning notes (Memory_Low, mmap/createFromBuffer)](https://leeroopedia.com/index.php/Heuristic:Alibaba_MNN_LLM_Runtime_Tuning)
- [Qualcomm Stable Diffusion / QNN deployment notes](https://huggingface.co/qualcomm/Stable-Diffusion-v1.5)

---

## 10. Limitations / known risks

1. **Native artifacts are not included.** Generation is unavailable by design until §6 is done. The
   UI banner, Build Steps dialog and disabled button make that explicit. There is no mock output
   path anywhere.
2. **arm64-v8a only.** The Local Dream core is arm64. Emulator x86_64 and 32-bit devices show the
   unavailable reason. QNN NPU paths additionally need a Qualcomm SoC; DiT needs SM8750+; SDXL QNN
   needs SM8650/SM8750/SM8850-class parts. SD1.5 MNN CPU works on any arm64 device (still needs the
   native core).
3. **txt2img only.** The facade always passes `--no_img2img`; there is no img2img, inpaint,
   outpainting or upscaler UI. Aspect-ratio/UltraFix features from Local Dream’s run screen are not
   ported.
4. **No background service.** Generation dies when the Activity/ViewModel is destroyed or the
   process is killed. There is no notification, no “continue in background”, no wake lock.
5. **In-process downloads.** A download continues only while the ViewModel lives; app kill
   interrupts it. Range resume makes the next attempt cheaper. There is no checksum verification of
   downloaded weights (HTTPS only, plus layout validation); Local Dream likewise only publishes
   SHA256SUMS for QNN libs, not model weights.
6. **ModelScope not mapped**; only HuggingFace/hf-mirror. Online repo search is best-effort and
   only installs `.zip` packages that match the fixed layout.
7. **Size and storage.** Recommended DiT packages are 6.7–13.7 GB; SDXL packages ~4.2 GB. The UI
   warns, but there is no multi-part background downloader. `filesDir` is internal storage; users
   cannot move the library to SD card in this version.
8. **Port 18087 is fixed.** A conflicting local listener makes startup fail with a clear error;
   only one creation backend can run per device.
9. **No thermal/availability gating beyond SoC checks.** Long DiT runs can throttle; the engine
   reports its own errors, which the UI surfaces.
10. **Native license.** The core bundles Qualcomm QNN runtime (proprietary) and MNN/ggml
    (Apache-2.0/MIT). Keep the QNN notices and upstream licenses with any APK. The Kotlin port is
    CC BY-NC 4.0; the whole feature must stay non-commercial.
11. **Exactness of download URLs.** The fixed paths come from Local Dream 3.0.0-alpha.7. Upstream
    repositories can rename or gate files; failures are reported per file with the HTTP status, and
    the built-in catalog remains visible offline.

---

## 11. Verification checklist for the Lead

1. **Compile first.** `assembleDebug` (serially). The new code has no new dependencies; if Kotlin
   reports an error, it is most likely an API rename in this project’s Compose BOM — check
   `CreationScreen.kt` imports. (Offline typecheck against Kotlin 2.2.10 + Compose compiler 2.2.10
   passed with only the `TabRow` deprecation warning.)
2. **No-GPU smoke test.** Install the APK on an arm64 device without native artifacts. Open 创作:
   the banner must say 未就绪, list missing `libcreation_core.so`, Generate must be disabled, and
   `查看构建步骤` must show 10 steps. No crash, no fake image.
3. **Library without network.** Open 模型库: 21 entries, recommendations, filters and source toggle
   render. Toggling filters/search works offline.
4. **Import validation.** Pick a random zip via 导入: it must fail with a missing-file list, not
   crash. Pick a Local Dream SD1.5 zip: it installs, appears under 已安装的自定义模型 if the id is
   not a catalog id, and can be selected.
5. **Native ready.** After §6, reopen 创作: banner becomes 就绪. Select the CPU Anything V5 (1.2 GB),
   generate 512×512 at 20 steps. Watch logcat for `COMMAND:` and the SSE progress. Save creates a PNG
   in `Pictures/Horn AI.Studio` (API 29+) or requests WRITE on API 28.
6. **Failure paths.** Kill the app mid-generation (process should be reaped by `onCleared`); deny
   storage permission; select a model then delete it; start two downloads quickly (second must be
   blocked). Check no ANR from process teardown.
7. **License files.** Confirm `assets/creation/NOTICE.txt`, `LICENSE-local-dream.txt` and
   `qnn-notices/*` are in the APK (`unzip -l app-release.apk | findstr creation`).

---

## 12. Attribution and licensing

- Upstream: **Local Dream**, https://github.com/xororz/local-dream, Copyright (c) xororz and
  contributors.
- License: **Attribution-NonCommercial 4.0 International (CC BY-NC 4.0)**,
  https://creativecommons.org/licenses/by-nc/4.0/legalcode. Full text:
  `app/src/main/assets/creation/LICENSE-local-dream.txt`; notice and modification list:
  `app/src/main/assets/creation/NOTICE.txt`.
- Every ported Kotlin file carries the attribution header. The UI shows a “来源与许可” dialog and a
  footer line.
- Modification summary: reimplemented the client/catalog/store/import/facade in Kotlin for Horn
  AI.Studio; renamed the native executable to `libcreation_core.so`; added the availability
  inspector and model library UI; moved `libdit_engine.so` packaging from `jniLibs` to
  `assets/creation/dit` so the core can load it from the app-private directory.
- **NonCommercial only.** Do not ship this feature in a paid, ad-supported or otherwise
  commercially monetized build without separate permission from the upstream authors.
- Model weights are published by their respective authors under their own licenses; the catalog
  only stores download URLs.

---

## Appendix A — quick file/ownership map

| Concern | File |
|---|---|
| Public composable | `ui/CreationScreen.kt` |
| State / orchestration | `creation/CreationViewModel.kt` |
| Model metadata / recommendations | `creation/CreationCatalog.kt` |
| Layout validation / detection | `creation/CreationLayout.kt` |
| Installed library / zip import / assets | `creation/CreationStore.kt` |
| Network downloads / repo search | `creation/CreationDownloader.kt` |
| Native process + SSE | `creation/CreationEngine.kt` |
| PNG save | `creation/CreationImages.kt` |
| Types / device checks | `creation/CreationTypes.kt` |
| Attribution | `assets/creation/NOTICE.txt`, `LICENSE-local-dream.txt` |

## Appendix B — troubleshooting

| Symptom | Likely cause / fix |
|---|---|
| Banner: 缺少 libcreation_core.so | Artifact not in `jniLibs/arm64-v8a/` or APK ABI is 32-bit. Check `unzip -l` for `lib/arm64-v8a/libcreation_core.so`. |
| Banner: 缺少 QNN 运行库 | `assets/creation/qnnlibs` missing `libQnnHtp.so`/`libQnnSystem.so`, or `ensureAssets` copy failed. Check `adb shell run-as <pkg> ls files/creation/runtime_libs`. |
| Banner: 缺少 DiT 引擎 | `assets/creation/dit/libdit_engine.so` missing; DiT only. Copy from Local Dream’s jniLibs. |
| “创作引擎启动失败（退出码 …）” | Read the in-app error detail (it includes the process tail) or `adb logcat` for `creation-engine-log`. Common: wrong model layout, missing QNN skel, unsupported SoC, port conflict. |
| Generation starts then HTTP 400 “Invalid Arg” | Prompt/params rejected by the native parser; check `steps` 1–50, `cfg` 1–30, size multiple of 8/64 for DiT. |
| 1024×1024 SD1.5 fails | SD1.5 NPU needs a `1024.patch`; UI only offers sizes found on disk. Use 512 or import the patch. |
| Download always fails | Try the hf-mirror source toggle; check the per-task error (HTTP code). Gated repos need the HF token flow, which this port does not implement. |
| Save fails on Android 9 | WRITE permission denied; grant it or check `CreationImages.hasLegacyPermission`. |
| App killed during generation | Expected without a foreground service. Reopen the tab; the next generate restarts the process. |
