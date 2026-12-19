# Optional backend packages (可选引擎包)

The APK no longer ships the native payload of the **微调 (fine-tune)** and
**画图 / 创造 (creation)** tabs. Those tabs are hidden on a fresh install and only
show up after the matching optional backend package has been imported:

* Settings → 可选引擎 → 导入可选引擎（zip）
* or share / open the zip with the DiscInfer app (`ACTION_SEND` / `ACTION_VIEW`).

Packages are installed to `filesDir/optional-backends/<kind>/<id>/` and can be
uninstalled from the same settings section (which hides the tab again).

| kind | tab | payload |
|------|-----|---------|
| `finetune` | 微调 | qvac `llama-finetune-lora` + shared libs |
| `creation` | 画图 / 创造 | QNN runtime (`libQnnHtp*.so`, `libQnnSystem.so`) + DiT engine (`libdit_engine.so`) |
| `inference` | — | reserved; inference engines keep using Settings → 导入引擎包 (`bin/<abi>/engine`) |

## Package layout

```
optional-backend.zip
├── engine.json
├── (finetune) llama-finetune-lora + lib*.so at the package root
└── (creation)
    ├── runtime_libs/   QNN runtime + FastRPC skels
    └── dit/            libdit_engine.so
```

`engine.json` fields (see `*/engine.json` templates here):

| field | required | meaning |
|-------|----------|---------|
| `name` | yes | display name |
| `kind` | yes | `finetune` \| `creation` \| `inference` |
| `version` | no | default `1.0.0`, shown as `已安装 vX` |
| `abi` | yes | `arm64-v8a`, comma separated list, or `universal` |
| `entry` | no | relative path of the main executable/payload |
| `description` | no | one-line description |
| `minAppVersion` | no | package refused when the app is older |
| `sha256` | no | hex digest of `entry` (or of `engine.json` when `entry` is empty) |
| `id` | no | `a-z0-9._-`; derived from `name` when omitted |

The installer validates the zip (no path traversal, entry/size caps), the
`engine.json` fields, the ABI against `Build.SUPPORTED_ABIS`, and finally the
optional sha256 digest before moving the payload into app-private storage.

## Building the packages

Raw payloads kept in this repo (outside `assets/`, so they are **not** part of the
APK anymore):

* `finetune/payload/qvac-arm64-v1.0.zip` — upstream
  [qvacfabrics release](https://github.com/tetherto/qvac-fabric/releases/download/v1.0/qvac-android-adreno-arm64-v1.0.zip)
* `creation/payload/runtime_libs/` + `creation/payload/dit/` — QNN SDK 2.51.0
  runtime and the Local Dream DiT engine

Build importable zips with:

```powershell
pwsh -File tools/optional-backends/make-packages.ps1
# -> tools/optional-backends/out/finetune-qvac-arm64-v1.0.0.zip
# -> tools/optional-backends/out/creation-localdream-arm64-v1.0.0.zip
```

Distribute the resulting zips (ModelScope / DiscInfer desktop). Users import them
once; no app update is needed when the payload changes.
