> **1.1.1 update (optional backend):** the qvac bundle is **no longer inside the APK**. It now ships as an importable optional backend zip (tools/optional-backends, kind=finetune, installed to files/optional-backends/finetune/<id>/) and the 微调 tab only appears after it is imported in Settings → 可选引擎 (or by sharing the zip). The old assets/finetune auto-extraction was removed; FineTuneBackend probes the optional package directory. The in-screen '导入训练后端（zip）' remains as a binary-only fallback.

> **Lead integration update (dev):** a compressed qvac `llama-finetune-lora` + Vulkan/ggml arm64 bundle is now included in `assets/finetune/qvac-arm64-v1.0.zip` and extracted lazily. The Linux x86_64 equivalent completed a 3-example LoRA run; MuMu extraction/probe works but training requires Vulkan 1.2, which MuMu lacks.
>
# Fine-tune (LoRA) — handoff

Status: **Phase 1 UI complete and offline-compiled; Phase 2 is a real process runner with an honest "backend not installed" facade.**

This document is written for the Lead. It contains:

1. what was added (files you own),
2. the exact `MainActivity.kt` integration (the only shared-file edit required),
3. what actually runs today vs. what needs an external binary,
4. research findings (qvac fork, llama.cpp removal, amx-train),
5. verification evidence, licenses, risks and next steps.

---

## 1. What was added

All new files are owned by this feature; no shared file was edited.

```
app/src/main/java/com/hornstudio/diskinfer/finetune/
├── FineTuneConfig.kt          config + ranges + JSON persistence + LR formatting
├── GgufTrainingProbe.kt       independent GGUF v2/v3 metadata reader + LoRA/memory estimator
├── FineTuneDataset.kt         dataset inspection / SAF import / bundled sample JSONL
├── FineTuneLogParser.kt       tolerant step/loss/lr/epoch/save parsing + log levels
├── FineTuneBackend.kt         binary discovery, ELF/ABI/exec checks, zip installer
├── FineTuneRunner.kt          ProcessBuilder runner, \r/\n line pump, stop, child pid
├── FineTuneCommandBuilder.kt  CLI mapping for qvac and legacy dialects
├── FineTunePrefs.kt           SharedPreferences (config + last run)
├── FineTuneController.kt      single immutable UI state, logging, stats, manifest, start/stop
└── FineTuneHolder              process-wide singleton holder (bottom of controller file)

app/src/main/java/com/hornstudio/diskinfer/ui/
└── FineTuneScreen.kt          public @Composable FineTuneScreen(modifier: Modifier = Modifier)
```

No new Gradle dependency, no manifest permission, no drawable/asset, no `jniLibs` change,
no edit to `MainActivity.kt`, `AppViewModel.kt`, `app/build.gradle.kts`,
`AndroidManifest.xml`, `SettingsScreen.kt`, `HomeScreen.kt`, `RunScreen.kt`, `README.md`
or any existing engine/asset.

### UI surface (matches the Phase 1 request)

| Requirement | Where |
|---|---|
| `FineTuneScreen(modifier)` | `ui/FineTuneScreen.kt:106` |
| top-right terminal / graph toggle | `FineTuneHeader` + `ModeToggle` (终端 / 曲线) |
| GGUF model selector | `ModelCard` (reads `ModelsRepository`, filters out mmproj) |
| dataset picker | `DatasetCard` (SAF `OpenDocument` → copied into app-private dir) + "示例数据" |
| LR / steps / context / LoRA rank / alpha | `HyperParamsCard` (+ LR quick chips `1e-4 / 5e-5 / 2e-4 / 1e-3`) |
| collapsible advanced params | `AdvancedCard` (batch, epochs, threads, GPU layers, checkpoint interval, lora modules, assistant-loss-only, reset) |
| start / stop | `RunBar` (start disabled while probing/importing; stop switches to "停止中…") |
| synchronized progress / step / loss / log | one immutable `FineTuneUiState` per update; metrics strip above terminal; chart and terminal share the same `samples`/`log` |
| elapsed + status | header/RunBar/console metrics (`TIME`), phase-colored status dot |
| live CPU / memory / disk | `StatsCard` + `FineTuneController` 1.2 s ticker using the existing `data/SystemMonitor` (samples the training child pid too) |
| monospace synchronized terminal | `TerminalView` (`FontFamily.Monospace`, auto-scroll toggle, clear, 400-line ring buffer) |
| loss graph | `LossChart` (real reported points only; no interpolation or prediction) |

Also included: GGUF-derived size estimate (layers/dims/heads, LoRA parameter count,
extra-memory estimate), exact command preview (copyable), backend check details,
license footer.

---

## 2. Lead integration (exact)

`MainActivity.kt` currently (as of this handoff) has five tabs behind
`experimentalTabs`: 模型 (0), 对话 (1), 创造 (2), 微调 (3), 设置 (4).
Tab 3 renders `ExperimentalPlaceholder(title = "微调", subtitle = "LoRA 实验性微调与终端")`
at line 338.

**Step 1 — add the import** next to the other screen imports (after line 73):

```kotlin
import com.hornstudio.diskinfer.ui.FineTuneScreen
```

**Step 2 — replace the tab-3 placeholder** (currently line 337–338):

```kotlin
                2 -> ExperimentalPlaceholder(title = "创造", subtitle = "Stable Diffusion 图像工作台（移植 local-dream）")
                3 -> ExperimentalPlaceholder(title = "微调", subtitle = "LoRA 实验性微调与终端")
```

with:

```kotlin
                2 -> ExperimentalPlaceholder(title = "创造", subtitle = "Stable Diffusion 图像工作台（移植 local-dream）")
                3 -> FineTuneScreen()
```

Keep `ExperimentalPlaceholder` — tab 2 still uses it.

**Step 3 (optional, cosmetic)** — the top-bar subtitle for tab 3 is currently
`"微调 · 实验性"` (line 209). If you want it to match the screen:

```kotlin
                                3 -> "LoRA 微调 · 本地训练"
```

Nothing else is required: no `when` exhaustiveness change (there is an `else` branch),
no ViewModel plumbing, no Gradle, no manifest, no Compose dependency.

### Why no ViewModel wiring

`FineTuneScreen()` is self-contained. It obtains a process-wide
`FineTuneController` from `FineTuneHolder`, which keeps the running child process and
the terminal buffer alive across tab switches (the Compose content is disposed on tab
change). Models are read through a private `ModelsRepository` instance; refreshing the
screen re-reads `files/models.json`, so models added in the 模型 tab appear after
`LaunchedEffect` refresh or the refresh icon in the model card.

If you later want the screen driven by `AppViewModel`, the only coupling points are
`controller.selectModel(...)`, `controller.importDataset(uri)` and
`controller.state` — no changes inside this feature are needed to remap them.

---

## 3. What actually runs today (honest status)

| Capability | Status |
|---|---|
| UI, config persistence, dataset import/validation, sample dataset | **Works today** (pure Kotlin) |
| GGUF metadata read + LoRA parameter / memory estimate | **Works today** (pure Kotlin) |
| Exact command generation for both dialects, command preview | **Works today** |
| Backend discovery (ELF magic, ABI check, chmod, `--help`/`--version` probe) | **Works today** |
| Backend zip import (qvac Android archive or hand-made pack) | **Works today** |
| Spawning a real training process, streaming stdout with `\r` handling, stop, log mirror, `run.json` manifest, checkpoint dir, adapter detection | **Implemented and compiled; requires an installed training binary to execute** |
| Actual LoRA training | **Requires the user to install a training backend** — this APK contains none |

There is **no simulated training** anywhere: no synthetic loss, no timer-driven
progress. With no backend the start button reports "训练后端未安装" and the backend card
shows the exact install path; progress bars are derived only from values parsed out of
the child process.

### Why no training binary is bundled

Upstream llama.cpp removed the `finetune` and `train-text-from-scratch` examples in
January 2024 ([PR #8669](https://github.com/ggml-org/llama.cpp/pull/8669)). The shipped
extraction engine binaries confirm it: `libllamacpp-engine.so` contains the string
`adapter from "finetune" example is no longer supported` and no training entry point.
The only maintained on-device LoRA trainer we found is the qvac fork (see §4). Its
Android archive is ~180 MB and arm64-only, so it cannot be embedded in this 76 MB
universal APK without doubling it and dropping the other ABIs.

### Installing a backend (what the UI tells the user)

1. Download the qvac Android archive documented by the upstream project:
   `https://github.com/tetherto/qvac-fabric/releases/download/v1.0/qvac-android-adreno-arm64-v1.0.zip`
   (arm64-v8a, Android 10+, Vulkan/Adreno build).
2. On the 微调 tab press **导入训练后端（zip）** and pick the archive. It is extracted
   into `files/finetune/backend/<timestamp>/`, executables get `chmod +x`, and the
   binary is probed for dialect/version.
3. Alternatively push a hand-made pack to `files/finetune/bin/` (`adb push` into the
   app's private dir via `run-as`, or a zip with `bin/<abi>/llama-finetune`).
   Engine-pack imports under `files/engines/<id>/bin/<abi>/` are also detected.

The app targets SDK 28 (`app/build.gradle.kts`), which is exactly what allows executing
a binary from app-private storage on Android 10+; no Termux is needed. `LD_LIBRARY_PATH`
is set to the binary's directory and its parents (the qvac zip keeps `.so` files at the
pack root and binaries in `bin/`).

### Outputs

```
files/finetune/datasets/<name>_<timestamp>.jsonl|txt   imported datasets
files/finetune/backend/<timestamp>/                    installed backend packs
files/finetune/runs/run-YYYYMMDD-HHmmss/
├── train.log     full child stdout/stderr (mirrored, incl. command header)
├── run.json      argv, config, dataset info, backend info, exit code, adapter path
├── adapter-lora.gguf   LoRA adapter when the backend writes it
└── checkpoints/        --checkpoint-save-dir target
```

`run.json` + `train.log` make every run reproducible and support post-mortem analysis
without the UI.

### CLI mapping implemented

qvac (`llama-finetune-lora`, documented flags):

```
-m <model> -f <dataset> -c <ctx> -b <batch> -ub <batch> -t <threads>
-ngl <gpuLayers> -fa off --learning-rate <lr> --lora-rank <r> --lora-alpha <a>
--num-epochs <epochs> --output-adapter <run>/adapter-lora.gguf
[--lora-modules attn_q,attn_k,...] [--assistant-loss-only]
[--checkpoint-save-steps <n> --checkpoint-save-dir <run>/checkpoints]
```

legacy (`llama-finetune`, pre-2024):

```
-m <model> --train-data <dataset> --lora-out <run>/adapter-lora.gguf
--lora-r <r> --lora-alpha <a> --lr <lr> --n-iter <steps>
-c <ctx> -b <batch> -t <threads> [--save-every <n>]
```

Dialect is resolved by executing `--help` (looks for `--num-epochs` vs `--n-iter`),
falling back to the file name. The UI surfaces the dialect and notes when a field is
not applicable — e.g. the qvac backend is epoch-driven (`--num-epochs`), so the "步数"
field is labelled as a progress reference there.

---

## 4. Research findings (Phase 2)

### 4.1 qvac / tether.ai LoRA fine-tuning — real and on-device

- Repo: [tether-ai-research/qvac-fabric-llm-finetune](https://github.com/tether-ai-research/qvac-fabric-llm-finetune)
  (created 2025-11-25; contains docs, datasets and prebuilt release archives; the
  training code itself lives in the llama.cpp fork).
- Training code: [tetherto/qvac-fabric-llm.cpp](https://github.com/tetherto/qvac-fabric-llm.cpp)
  branches `lora-finetuning-sft` and `lora-finetuning-cpu` (the README's
  `fabric-llm-finetune` branch link now 404s — the branch was renamed; the released
  binaries are still the intended artifact).
- The archive ships `llama-finetune-lora` (LoRA), `llama-finetune` (full fine-tune),
  `llama-cli`, `llama-quantize`, `llama-perplexity`, `llama-export-lora` and all
  required `libggml*`/Vulkan libraries. Documented run style is Termux with
  `export LD_LIBRARY_PATH=.` — that is exactly what our child-process environment sets,
  so Termux is not required.
- Documented flags used by the builder were taken from the upstream README (quick start,
  custom LoRA, instruction tuning, checkpointing, resume). Adapters are GGUF and are
  loaded for inference with `llama-cli -m base.gguf --lora tuned_adapter.gguf`.
- Upstream performance figures (their benchmark table): Qwen3-0.6B Q8_0 on Adreno 830 ≈
  6 tok/s training, 2 epochs ≈ 30–40 min; Qwen3-1.7B Q8_0, 8 epochs ≈ 1.5–2 h.
  Mobile caveats they list: 4B OOMs on most phones, keep the app foregrounded, Mali
  G715 works but is slow, `-c 64` for tight memory.
- License: top-level README says **Apache-2.0**; `releases/android/README.md` says
  **MIT**. This is an upstream inconsistency — verify before shipping the binary; the
  UI only states both and links the project.

### 4.2 llama.cpp first-party training — removed

- `examples/finetune` and `examples/train-text-from-scratch` were deleted in
  [PR #8669](https://github.com/ggml-org/llama.cpp/pull/8669) (Jan 2024).
- Verified on the shipped binaries with an ASCII scan: `libllamacpp-engine.so`
  contains `adapter from "finetune" example is no longer supported`; the only
  `llama-finetune` string is a config-file section name. No training symbols/flags
  (`--num-epochs`, `--lora-rank`, `ggml_opt`) are present in the shipped engine.
- Consequence: the existing engines cannot be used for training; a separate binary is
  mandatory.

### 4.3 "amx-train" — not found

Searches for a project named `amx-train` only returned Intel AMX documentation,
KTransformers' AMX/AVX CPU pages and an unrelated `amv-train` package. There is no
public `amx-train` repository we can cite. AMX is an x86 server instruction set
(Sapphire Rapids and later) that is irrelevant to arm64 Android; llama.cpp's AMX work is
inference-oriented. Recommendation: drop this item unless a concrete link is supplied.

### 4.4 Feasibility verdict

Feasible without Termux **if** the user installs the qvac arm64 archive: our app already
executes native child processes from app-private storage and targets SDK 28, and the
runner/env/flags are in place. Not feasible to bundle the trainer in this repository
without changing the APK strategy (180 MB, arm64-only, conflicting ABI coverage) and
without a build pipeline for the fork. Therefore the honest design is:
real runner + real dataset/GGUF math + explicit "install backend" step.

---

## 5. Verification performed (no Gradle, per instructions)

1. **Offline Kotlin compile** of every new file plus the two existing files they depend
   on (`data/Models.kt`, `data/SystemMonitor.kt`) using the cached Kotlin 2.2.10
   compiler, Compose 1.12.1/Material3 1.4.0 jars and `android.jar` (API 37):

   ```
   kotlinc -jvm-target 17 -Xplugin=kotlin-compose-compiler-plugin-embeddable-2.2.10.jar \
     -classpath android.jar:compose... finetune/*.kt data/Models.kt data/SystemMonitor.kt \
     ui/FineTuneScreen.kt
   → 76 classes, no errors, no warnings
   ```

   This is a type/IR check, not the Lead's Gradle build; the final `assembleDebug` still
   belongs to the Lead.
2. **JVM smoke tests** (29 assertions, all passing) over the pure-Kotlin pieces:
   log parser (`iter N: loss X`, `epoch N/M`, `step N/M`, scientific notation, adapter
   save lines, noise rejection, log levels), config validation/clamping/LR formatting,
   estimator math, GGUF metadata round-trip (including the array-typed
   `attention.head_count_kv`) and dataset inspection (Chat JSONL count, plain text,
   malformed JSON detection). The dataset test used a test-only `org.json` shim because
   `android.jar`'s `org.json` methods are stubs on the JVM.
3. **Real-model GGUF check**: `GgufTrainingProbe.read()` against a 7.6 GB local GGUF
   returned `qwen35 / 64 layers / embedding 5120 / ff 17408 / heads 24 / kv 4 /
   ctx 262144` in ~1.3 s, matching the app's existing `Gguf.read()` architecture.
4. **Binary capability scan** on `app/src/main/jniLibs/*/libllamacpp-engine.so` and
   `libllama*.so` (proof that no trainer is bundled).
5. **Upstream research** as cited above; no runtime test on a device was possible here
   (no build allowed), so device behavior is unverified — see risks.

---

## 6. Risks / known limitations

- **No foreground service**: training dies if the app process is killed in the
  background. The screen says so ("训练期间请保持应用在前台"). A foreground service is
  the natural next step but requires a manifest change (shared file, not ours).
- **SIGTERM stop**: `Process.destroy()` is SIGTERM; qvac may not flush a final adapter.
  Periodic checkpoints are passed via `--checkpoint-save-dir`, and the UI says
  "已停止（检查点可能已保存）". Do not promise a final adapter on stop.
- **arm64-v8a only** for the qvac backend: x86_64 emulators (MuMu/AVD) cannot run it;
  the probe rejects mismatched ELF machines with a readable reason. On armeabi-v7a-only
  devices the tab is hidden entirely by `experimentalTabs`.
- **Diagnostic probe cost**: probing executes `--help` and `--version` (bounded to
  2.5–3 s each) when a binary exists. It runs off the main thread and is guarded by a
  single in-flight job.
- **Log/progress parsing is heuristic**: the qvac fork's exact iteration output was not
  observable here. The parser accepts the original llama.cpp `iter N: loss X` shape,
  generic `step N ... loss X`, epoch lines and `N/M steps`; when it cannot find a value
  it keeps the previous one and never invents one. The raw line is always shown.
- **Adapter path detection** is by file existence (`adapter-lora.gguf`) or a parsed
  "saved … to …" line; if the backend uses another name it will show
  "训练完成（未发现适配器文件）" — check `train.log`/`run.json`.
- **`FineTuneHolder` keeps state for the whole process**; there is no "reset" UI. The
  controller exposes `release()` if the host ever needs to tear it down.
- The qvac zip is ~180 MB; importing copies the extracted pack into app storage, so
  budget ~400 MB free during import.
- `java.util.zip` does not materialise symlinks: if the upstream archive ships
  `libfoo.so -> libfoo.so.0` links, import produces small text files instead of
  libraries. If the trainer then fails to load (`library not found` in the log), repack
  the extracted tree with real files (or `adb push` it) and import again.
- First launch probes with `--help`/`--version`, which can take a few seconds on slow
  storage; the backend card shows "检查中…" meanwhile.

---

## 7. Licenses / attribution

- llama.cpp — MIT. `qvac-fabric-llm-finetune` — Apache-2.0 per its main README; its
  Android release README says MIT; treat as unresolved and verify before distribution.
- LoRA — Hu et al., 2021 ("LoRA: Low-Rank Adaptation of Large Language Models").
- The screen footer states these notices. The pre-existing
  **Attribution-NonCommercial 4.0** notices for `local-dream` and `nightmare-mobile`
  live in `SettingsScreen.kt` and were **not modified**; nothing in this feature uses
  those components. If the Lead adds a license section for this feature, keep those
  notices as they are.

---

## 8. Suggested follow-ups (in order)

1. Wire the tab (§2), build, then run on an arm64 device with Qwen3-0.6B Q8_0 +
   `sample-chat.jsonl` to validate arg dialect detection end-to-end.
2. Capture the qvac fork's real stdout during a short run; tighten
   `FineTuneLogParser` regexes if its wording differs (only the parser changes).
3. Add a foreground service (manifest + notification) so long runs survive screen-off;
   route the same `FineTuneController` events into it.
4. Add `llama-export-lora` / adapter-merge convenience and a "use adapter" hand-off into
   `AppSettings`/RunScreen (both are shared files, so Lead-owned).
5. If a bundled trainer ever becomes policy, ship `libllamafinetune.so` in `jniLibs`
   per ABI and let `FineTuneBackend` find it in `nativeLibraryDir` (already probed).
