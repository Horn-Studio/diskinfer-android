# External modules

The source repository intentionally does **not** commit the Stable Diffusion / image-generation or LoRA fine-tuning backends and their large assets. A build made directly from this repository is therefore core-only.

The full `diskinfer` release APK still includes both modules. Their backend archives are also delivered separately under `module-packs/`:

- `creation-backend-arm64.zip`
- `finetune-backend-arm64-qvac-v1.0.zip`
- `external-modules-release.zip`

## Image generation — Local Dream

- Repository: <https://github.com/xororz/local-dream>
- License: CC BY-NC 4.0
- Platform: Android arm64, CPU / MNN / QNN backends depending on the model

The creation screen is a client-side port of Local Dream. The native core, QNN runtime, model catalog and model assets are release-only artifacts and are not committed to this repository. Keep the included `NOTICE.txt` and `LICENSE-local-dream.txt` with any redistribution.

## LoRA fine-tuning — qvac-fabric-llm-finetune

- Repository: <https://github.com/tether-ai-research/qvac-fabric-llm-finetune>
- Android release documentation: <https://github.com/tether-ai-research/qvac-fabric-llm-finetune/tree/main/releases/android>
- License: Apache-2.0 as stated by the upstream repository
- Platform: Android arm64, Vulkan (Adreno / Mali), Android 10+

The in-app fine-tuning screen and `qvac-arm64-v1.0.zip` are included in the full release but intentionally omitted from the source repository.

## Inference engine packs

The universal APK embeds only two inference engines:

- `diskinfer` — disk-streaming fork with cluster support
- `llama.cpp` — stock CPU inference server

Optional inference engines are distributed separately because they are large and platform-specific:

- `llamacpp-vulkan-engine.zip` — arm64-v8a + x86_64
- `llamacpp-npu-engine.zip` — arm64-v8a only, includes Hexagon runtime libraries
- `optional-engines-bundle.zip` — the two importable packs above plus checksums

CPU engine packs are available both as three-ABI packs and as one pack per ABI under `engine-packs/by-abi/`.

Import an engine pack from **Settings → Engine pack**. The installer accepts:

```text
engine.json
bin/<abi>/engine
bin/<abi>/*.so   (optional shared libraries)
```
