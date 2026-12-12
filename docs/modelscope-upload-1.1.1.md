# diskinfer 1.1.1 × ModelScope 发布记录（实测）

> 站点：`https://www.modelscope.cn`（国内站）　仓库：`HornStudio/diskinfer-engine`　分支：`master`
> 发布时间：**2026-12-13 03:31（Asia/Shanghai，i18n 定稿版；历次 12-12 16:38 / 17:02、12-13 02:41 / 03:06 / 03:31）**　执行：`tools/modelscope/upload_modelscope.py` + 少量 manifest 后处理
> 结果：**19 个发布文件 + 根 manifest.json 全部上传成功，公开 URL 匿名下载 + sha256 校验通过**（不需要 API key）。
> 本文不含任何 API key 明文；密钥只通过环境变量 `MODELSCOPE_API_KEY` 注入。

## 0. 关键 URL（可直接复制）

```
# 更新检查入口（App 读取，公开）
https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/manifest.json

# 主 App APK（自动更新目标，kind="app"）
https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/app/diskinfer-1.1.1.apk
sha256 = 4fd48f1418a81bb77aa5cc7d47f7d4ddb06abc0e0939aead93bbe8a04e6480ed  (34,993,129 B)

# 完整版 APK（手动分发，kind="app-full"，App 自动更新不会选它）
https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/app/diskinfer-full-1.1.1.apk
sha256 = 468866d229ceedd55e8aa3da938efc726fd223bdd4bc40f319076148d34152fc  (86,703,613 B)

# 任意仓库文件的公开下载 URL 形式
https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/{repo 内相对路径}
```

- 站点仓库页：<https://www.modelscope.cn/models/HornStudio/diskinfer-engine>
- 两个 APK 都是 `versionCode=8` / `versionName=1.1.1`，native-code 覆盖 `arm64-v8a`、`armeabi-v7a`、`x86_64`。
- 完整版 APK 体积变小（82.68 MiB）是**预期**的：可选后端（creation / finetune）已从 APK 中移出，改为本仓库 `backends/` 单独分发。

## 1. 上传清单

### 1.1 App 安装包（2 个）

| 本地源文件 | 远端路径 | 大小 | sha256 | manifest kind | versionName / versionCode |
|---|---|---|---|---|---|
| `H:\Diskinfer-Release-20261128\diskinfer-android\app\build\outputs\apk\release\app-release.apk` | `app/diskinfer-1.1.1.apk` | 33.37 MiB | `4fd48f1418a81bb77aa5cc7d47f7d4ddb06abc0e0939aead93bbe8a04e6480ed` | app | 1.1.1 / 8 |
| `F:\Diskinfer\android-client\app\build\outputs\apk\release\app-release.apk` | `app/diskinfer-full-1.1.1.apk` | 82.68 MiB | `468866d229ceedd55e8aa3da938efc726fd223bdd4bc40f319076148d34152fc` | app-full | 1.1.1 / 8 |

> 说明：
> - 两个 APK 文件名都不带 ABI 标记，因此 manifest 里 `abi` 为空字符串；APK 内部本身就是三 ABI（`native-code` 已核对）。
> - `kind` 由 manifest 后处理定制：主包 `app`、完整版 `app-full`（原因见 §2）。
> - 签名证书：两者均为 **Android Debug 证书**（`CN=Android Debug`，SHA-256 `90a8ce8e…36ed94`），正式公开发行前应换成团队 release keystore。

### 1.2 推理引擎包（13 个，`engines/<name>/1.1.1/`）

| 远端路径 | 大小 | sha256 | engine 分组 | abi | 包内 engine.json | 本地源（engine-packs 下） |
|---|---|---|---|---|---|---|
| `engines/diskinfer-llamacpp/1.1.1/diskinfer-llamacpp-engines-by-abi.zip` | 23.85 MiB | `2febc6139e074f148263809315f730b5e55e1ddafd130361a33ee5f685823446` | diskinfer-llamacpp | — | 新增 repo 元数据（name=diskinfer-llamacpp, version=1.1.1） | `engine-packs\by-abi\diskinfer-llamacpp-engines-by-abi.zip` |
| `engines/diskinfer-llamacpp/1.1.1/diskinfer-llamacpp-engines.zip` | 23.85 MiB | `431c24858cb33663c384127395a47175c1a1c62a78557f72abbc35e2f9c392e3` | diskinfer-llamacpp | — | 新增 repo 元数据（name=diskinfer-llamacpp, version=1.1.1） | `engine-packs\diskinfer-llamacpp-engines.zip` |
| `engines/diskinfer/1.1.1/diskinfer-arm64-v8a.zip` | 2.53 MiB | `0a3c071846c017bfd45cbfcf17a7ff7ef354a00108b1a2cacbd0b12ec5269237` | diskinfer | arm64-v8a | id=diskinfer-cpu-arm64-v8a, version=1.1.0 | `engine-packs\by-abi\diskinfer-arm64-v8a.zip` |
| `engines/diskinfer/1.1.1/diskinfer-armeabi-v7a.zip` | 2.32 MiB | `c8d3c578ffe98e42b8fc51ab0fcfe668463639f67f0e1e819e11ae34efe5d986` | diskinfer | armeabi-v7a | id=diskinfer-cpu-armeabi-v7a, version=1.1.0 | `engine-packs\by-abi\diskinfer-armeabi-v7a.zip` |
| `engines/diskinfer/1.1.1/diskinfer-engine.zip` | 7.54 MiB | `f0fc8f94664521aa9f1211d039a385b7575bca40aaf50c66187cef6b266362a6` | diskinfer | — | id=diskinfer-cpu, version=1.1.0 | `engine-packs\diskinfer-engine.zip` |
| `engines/diskinfer/1.1.1/diskinfer-x86_64.zip` | 2.69 MiB | `a21aa9f5b45aebbab73a12904d3500b4b60f0b206562857dcae0c14ba19c5cc7` | diskinfer | x86_64 | id=diskinfer-cpu-x86_64, version=1.1.0 | `engine-packs\by-abi\diskinfer-x86_64.zip` |
| `engines/llamacpp-npu/1.1.1/llamacpp-npu-engine.zip` | 15.10 MiB | `2333fb9c387510477527eb41385823d64a5c7b48160f435680b29212b79872c4` | llamacpp-npu | — | id=llamacpp-npu, version=b12360-hexagon | `engine-packs\llamacpp-npu-engine.zip` |
| `engines/llamacpp-vulkan/1.1.1/llamacpp-vulkan-engine.zip` | 30.31 MiB | `d7296429981c90523cc31c044100a98f026d881bc13536be2220dd70223e9a8f` | llamacpp-vulkan | — | id=llamacpp-vulkan, version=b12110-vulkan | `engine-packs\llamacpp-vulkan-engine.zip` |
| `engines/llamacpp/1.1.1/llamacpp-arm64-v8a.zip` | 5.52 MiB | `8560127c840d6cfe5dc4e31e9e176de2ae27a8ebe5bc3a2e3f26e93e3c3616f7` | llamacpp | arm64-v8a | id=llamacpp-cpu-arm64-v8a, version=1.1.0 | `engine-packs\by-abi\llamacpp-arm64-v8a.zip` |
| `engines/llamacpp/1.1.1/llamacpp-armeabi-v7a.zip` | 4.94 MiB | `cb3298d295b1243876e905c95e8d6ec7ddf47e557b042d8d6ffbebedd740f232` | llamacpp | armeabi-v7a | id=llamacpp-cpu-armeabi-v7a, version=1.1.0 | `engine-packs\by-abi\llamacpp-armeabi-v7a.zip` |
| `engines/llamacpp/1.1.1/llamacpp-engine.zip` | 16.35 MiB | `6302c09b88469104fda4a3fc2c7ca5f4fe952fc0e20540650ff494d052db70fa` | llamacpp | — | id=llamacpp-cpu, version=1.1.0 | `engine-packs\llamacpp-engine.zip` |
| `engines/llamacpp/1.1.1/llamacpp-x86_64.zip` | 5.89 MiB | `3801703eb1a123054775bee08c1750bbcb97be8feb85d250128e3d3a9501003d` | llamacpp | x86_64 | id=llamacpp-cpu-x86_64, version=1.1.0 | `engine-packs\by-abi\llamacpp-x86_64.zip` |
| `engines/optional-engines/1.1.1/optional-engines-bundle.zip` | 44.84 MiB | `0f3c2617ec4f7a24760ebc3bd5185fb432ecac2b9633554677cdcd9141ded306` | optional-engines | — | 新增 repo 元数据（name=optional-engines, version=1.1.1） | `engine-packs\optional-engines-bundle.zip` |

> 13 个 zip 的**原始内容未改动**：其中 10 个原包自带 App 侧 `engine.json`（`id` / `displayName` / `apiFlavor` / `binary`），直接原样上传；
> 3 个"合集包"（diskinfer-llamacpp-engines、diskinfer-llamacpp-engines-by-abi、optional-engines-bundle）内部没有 `engine.json`，
> 因此**新建了 zip 副本**并在根目录加入仓库元数据 `engine.json`（原 zip 未动，见 §3）。

### 1.3 可选后端包（4 个，`backends/<name>/1.0.0/`）

| 远端路径 | 大小 | sha256 | backend 分组 / kind | abi | engine.json 处理 | 本地源 |
|---|---|---|---|---|---|---|
| `backends/creation/1.0.0/creation-1.0.0-localdream-arm64.zip` | 92.16 MiB | `838ba2fb83d9bffc1caee65009e30055cd9b04ead876d329321bae1e45df5240` | creation | arm64-v8a | 自带 engine.json（未改动） | `F:\Diskinfer\android-client\tools\optional-backends\out\creation-1.0.0-localdream-arm64.zip` |
| `backends/creation/1.0.0/creation-backend-arm64.zip` | 94.53 MiB | `9122f0266c3975795eb49c6c0266e3f97668705fc10a46d8f272e92aea91ed02` | creation | arm64-v8a | 新建 zip 副本 + engine.json | `H:\Diskinfer-Release-20261128\module-packs\creation-backend-arm64.zip` |
| `backends/finetune/1.0.0/finetune-1.0.0-qvac-arm64.zip` | 22.55 MiB | `7f222dfbf13a792b3eb08dff72115966738360490a2a8d543bcf35c8d1429bfb` | finetune | arm64-v8a | 自带 engine.json（未改动） | `F:\Diskinfer\android-client\tools\optional-backends\out\finetune-1.0.0-qvac-arm64.zip` |
| `backends/finetune/1.0.0/finetune-backend-arm64-qvac-v1.0.zip` | 22.36 MiB | `0d29be0ab257d8be098df49731dd9bb3425ce2c3a1fef8191ebf160f7a2dc08e` | finetune | arm64-v8a | 新建 zip 副本 + engine.json | `H:\Diskinfer-Release-20261128\module-packs\finetune-backend-arm64-qvac-v1.0.zip` |

> 说明：
> - `backends/creation/1.0.0/creation-1.0.0-localdream-arm64.zip`、`backends/finetune/1.0.0/finetune-1.0.0-qvac-arm64.zip`
>   是 2026-12-12 新版客户端产线（`F:\Diskinfer\android-client\tools\optional-backends\out`）构建的**最终可选后端包**，自带
>   `engine.json`（`kind=creation` / `kind=finetune`，`abi=arm64-v8a`，`sha256` 记录 entry 文件哈希），可直接被 App 的
>   `OptionalBackendManager` 导入。
> - 另两个是本次发布第一轮按交付清单从 `module-packs` 上传的旧后端包（同样加了 `engine.json` 副本）。两者版本号都是 `1.0.0`，
>   因此会同时出现在 `manifest.backends.*.versions["1.0.0"]` 中；**新包是推荐使用的最终包**，旧包保留只为不破坏第一轮已公布的链接。
>   如需只保留新包，可按 §6.4 清理。

### 1.4 仓库根 manifest.json

| 项 | 值 |
|---|---|
| 远端路径 | `manifest.json` |
| 公开 URL | <https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/manifest.json> |
| 大小 | 19.57 KiB |
| sha256 | `1be175953102c08aad3d9b6c72a16a3b1b8a078af31c465fecf24e77e800ce4d` |
| 条目数 | 19（1 app + 1 app-full + 4 backend + 13 engine） |
| 本地副本 | `docs/modelscope-manifest-1.1.1.json`（与远端逐字节一致） |

## 2. manifest.json 摘要

```json
{
  "schemaVersion": 1,
  "generatedAt": "2026-12-12T19:31:40Z",
  "repo": "HornStudio/diskinfer-engine",
  "revision": "master",
  "baseUrl": "https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master",
  "manifestUrl": "https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/manifest.json",
  "appVersion": "1.1.1",
  "versionCode": 8,
  "fileCount": 19,
  "totalSize": 559285555,
  "app": { "appVersion": "1.1.1", "versionCode": 8, "files": [ 主 APK 一条 ] },
  "engines": { "<name>": { "latest": "1.1.1", "versions": { "1.1.1": [FileEntry, ...] } }, ... },
  "backends": { "<name>": { "latest": "1.0.0", "versions": { "1.0.0": [FileEntry, ...] } }, ... }
}
```

分组结构（`latest` + `versions`）：

| 分组 | name | latest | 文件数（versions 合计） |
|---|---|---|---|
| engines | `diskinfer` | `1.1.1` | 4 |
| engines | `diskinfer-llamacpp` | `1.1.1` | 2 |
| engines | `llamacpp` | `1.1.1` | 4 |
| engines | `llamacpp-npu` | `1.1.1` | 1 |
| engines | `llamacpp-vulkan` | `1.1.1` | 1 |
| engines | `optional-engines` | `1.1.1` | 1 |
| backends | `creation` | `1.0.0` | 2 |
| backends | `finetune` | `1.0.0` | 2 |

**`app` / `app-full` 语义（重要）**：App 的更新检查（`UpdateManager.checkApp`）只遍历 `manifest.app.files` 里的条目。
本次 manifest 后处理把**完整版 APK 的 kind 标成 `app-full` 并从 `app.files` 移除**，只保留主 APK，这样自动更新永远不会把完整版推给用户；
完整版仍存在于根 `files` 列表/仓库目录中（`kind="app-full"`，`app/diskinfer-full-1.1.1.apk`），可手动下载。
本地完整 manifest 见 `docs/modelscope-manifest-1.1.1.json`。

## 3. 新建 `engine.json` 副本说明

### 3.1 哪些包新建了副本

| 远端路径 | 原包是否已有 engine.json | 处理方式 | 原包 sha256（SHA256SUMS.txt 可核对） |
|---|---|---|---|
| `engines/diskinfer-llamacpp/1.1.1/diskinfer-llamacpp-engines.zip` | 无 | 新建 zip 副本，根目录加 `engine.json` | `a0f2eabc69d6a05f550747f80a5234e1ee0213a49d9409ebeb9c94f2de337023` |
| `engines/diskinfer-llamacpp/1.1.1/diskinfer-llamacpp-engines-by-abi.zip` | 无 | 新建 zip 副本，根目录加 `engine.json` | `afd393e04e2dae047a634ce7f9a3b51710228af79b94bdae6f8d9fdc6d9855dd` |
| `engines/optional-engines/1.1.1/optional-engines-bundle.zip` | 无 | 新建 zip 副本，根目录加 `engine.json` | `1e274f05b687afb5994b4231e22e2b0951b8f20e5770988f7e25096ac79dfbcd` |
| `backends/creation/1.0.0/creation-backend-arm64.zip` | 无 | 新建 zip 副本，根目录加 `engine.json` | `0f2c598b91e9d4e325880517d43a48c4530893aa0011aba683afba268628e8e6` |
| `backends/finetune/1.0.0/finetune-backend-arm64-qvac-v1.0.zip` | 无 | 新建 zip 副本，根目录加 `engine.json` | `2139c168bfdb37dbcf3fb893aff42ffee9433753bd0236f4a869602617b98422` |

> 约束：**没有修改任何原 zip**。临时副本全部放在 `%TEMP%\diskinfer-ms-1.1.1\stage`，
> 上传完成后临时目录可直接删除，不会污染 `H:\Diskinfer-Release-20261128` 与源码仓库。

### 3.2 字段规范与示例

字段：`name` / `kind` / `abi` / `version` / `entry` / `description` / `minAppVersion` / `sha256`
（与 App `OptionalBackendManager` 的可选包元数据一致；`kind`：`inference` / `creation` / `finetune`）。

`engines/optional-engines/1.1.1/optional-engines-bundle.zip` 内新增的 `engine.json`：

```json
{
  "name": "optional-engines",
  "kind": "inference",
  "abi": "",
  "version": "1.1.1",
  "entry": "",
  "description": "Bundle containing optional acceleration engine packs: llamacpp-vulkan-engine.zip (arm64-v8a + x86_64) and llamacpp-npu-engine.zip (arm64-v8a, Hexagon/OpenCL runtime libraries included). Import an inner zip from Settings -> Engine pack.",
  "minAppVersion": "1.1.1",
  "sha256": "1e274f05b687afb5994b4231e22e2b0951b8f20e5770988f7e25096ac79dfbcd"
}
```

各副本的 `version` 取仓库目录版本（engines=`1.1.1`，backends=`1.0.0`）；合集包的 `entry` 留空并在 `description` 里说明包含哪些子包；
`abi` 为合集统一置空（合集包含多个 ABI），`minAppVersion=1.1.1`。

### 3.3 `engine.json.sha256` 语义（避免误用）

- **本次新建的 5 个副本**：`sha256` 记录的是"加 `engine.json` 之前的原始发布包 sha256"，可直接和交付目录 `SHA256SUMS.txt` 对照；
  它不是上传后副本 zip 的哈希（zip 加入 `engine.json` 后哈希必然变化）。**上传后副本的 sha256 以 manifest 为准**。
- **新版可选后端包**（`F:…\optional-backends\out` 里那两个）：`sha256` 是包内 `entry` 文件的哈希，与 App
  `OptionalBackendManager` 的校验逻辑一致（实测 `sha256(entry)==engine.json.sha256` 成立）。
- 注意：合集包的 `engine.json` 里 `abi` 为空、`entry` 为空，若未来直接用 App 的可选包导入器导入合集 zip，会因 `abi` 为空/`sha256`
  语义不同而被拒；合集包的正确用法仍是**解压后导入里面的单个引擎 zip**（见各包 README.txt）。
- 10 个原包自带的 `engine.json` 是 App 引擎包 schema（`id`/`displayName`/`apiFlavor`/`binary`/`capabilities`），schema 与上面不同，未改动。

## 4. engines 命名映射约定

远端按"逻辑引擎"分组，同一引擎的多 ABI/合集文件放在同一 `<name>/1.1.1/` 下：

| 远端分组 | 包含文件 | 说明 |
|---|---|---|
| `diskinfer` | `diskinfer-engine.zip`（三 ABI 合并）+ `diskinfer-arm64-v8a.zip` / `diskinfer-armeabi-v7a.zip` / `diskinfer-x86_64.zip` | diskinfer CPU 引擎 |
| `llamacpp` | `llamacpp-engine.zip` + 三个单 ABI 包 | stock llama.cpp CPU 引擎 |
| `llamacpp-vulkan` | `llamacpp-vulkan-engine.zip` | Vulkan 加速（arm64-v8a + x86_64） |
| `llamacpp-npu` | `llamacpp-npu-engine.zip` | 骁龙 NPU（arm64-v8a，含 Hexagon/OpenCL 运行库） |
| `diskinfer-llamacpp` | `diskinfer-llamacpp-engines.zip`、`diskinfer-llamacpp-engines-by-abi.zip` | 两个引擎的合集包 |
| `optional-engines` | `optional-engines-bundle.zip` | Vulkan + NPU 合集 |

> 目录版本 `1.1.1` 是**本次发布版本**；包内 `engine.json.version` 是引擎自身上游/构建版本
> （CPU 引擎 `1.1.0`、Vulkan `b12110-vulkan`、NPU `b12360-hexagon`），两者含义不同，不要混淆。

## 5. 公开校验证据（不使用 API key）

`tools/modelscope/download_test.py`（无 key，仅公开 `resolve` URL + 公开列表接口）重新下载并计算 sha256：

| 远端路径（无 key 下载） | 大小 | 期望 sha256（manifest） | 实际下载 sha256 | 结果 |
|---|---|---|---|---|
| `manifest.json` | 19.57 KiB | `1be175953102c08aad3d9b6c72a16a3b1b8a078af31c465fecf24e77e800ce4d` | `1be175953102c08aad3d9b6c72a16a3b1b8a078af31c465fecf24e77e800ce4d` | ✅ 通过 |
| `app/diskinfer-1.1.1.apk` | 33.37 MiB | `4fd48f1418a81bb77aa5cc7d47f7d4ddb06abc0e0939aead93bbe8a04e6480ed` | `4fd48f1418a81bb77aa5cc7d47f7d4ddb06abc0e0939aead93bbe8a04e6480ed` | ✅ 通过 |
| `app/diskinfer-full-1.1.1.apk` | 82.68 MiB | `468866d229ceedd55e8aa3da938efc726fd223bdd4bc40f319076148d34152fc` | `468866d229ceedd55e8aa3da938efc726fd223bdd4bc40f319076148d34152fc` | ✅ 通过 |

上传脚本自带的公开校验：`verify: OK (public, no API key)`（核对 manifest 内容 + 远端列表里 19 个文件的 `Sha256`）。

关键提交（ModelScope commit id）：

| 步骤 | commit |
|---|---|
| 第一批 15 个引擎/后端 LFS 文件（15:17） | `d0cdfa6e6caa209f8851d75d4f3a87cfc5a4e50c` |
| 第一批 manifest（15 条） | `aea3aa22092a59690c74c50d886bbd6c37eb1548` |
| APK + 新可选后端包 4 个 LFS 文件（16:36） | `f9d16930b3652f37c934f63a9768bb589d5128fd` |
| 中间版 manifest（19 条，主 APK 旧快照） | `5e527e7cba341d0fbca5d067fe99e1cadbdd53a5` |
| 主 APK 快照 #1（16:38，已被覆盖作废） | `f5005f3280b3143a69eb1c23582eda7b18484bae` |
| manifest #1（16:38，19 条，app/app-full） | `8590107b02dd66adf1c0bbf6d43da95adf541a73` |
| 主 APK keep-alive 版（17:02，已被覆盖作废） | `11e8c049b8a40bd8f902cd54d4cfb730d549e331` |
| manifest #2（17:02，19 条，app/app-full，已被覆盖） | `dcff5261465184c3df94dcac8870489c2c5278c5` |
| 双 APK 版（12-13 02:41，组件更新 UI / 远程并行 Range / i18n，已被覆盖作废） | `f978de1db7dd39601a0455ef2743369db1048045` |
| manifest #3（12-13 02:41，19 条，app/app-full，已被覆盖） | `8766f1a5533ea4d76351b384d5dcc0b9d08c49bb` |
| 双 APK 定稿版（12-13 03:06，qwen4exp 强制内置引擎 / 组件更新只列可选引擎包，已被覆盖作废） | `9739bbc721a27d2dc4de1024385c8e47c4c7e442` |
| manifest #4（12-13 03:06，19 条，app/app-full，已被覆盖） | `ee0fc8bfbb18f1cea98f01fe58181c6dbe94e921` |
| **双 APK i18n 定稿版（12-13 03:31，Tr.f 动态文案模板，en/zh-TW 新增 52/75 条译文）** | `4b1b0ed1497ee2b8d6a5bf5507b36fe98a3d45cc` |
| **最终 manifest（12-13 03:31，19 条，app/app-full）** | `32c4b7611fee5779d09ff13c176accf89a5d42ee` |

> 说明：主 APK 先后有 6 个快照：`d685df46…`（12-12 16:34，中间版）、`de482fa3…`（16:35 重建）、`195541b4…`（16:59，keep-alive）、
> `08bd522b…`（12-13 02:35，组件更新 UI / 远程并行 Range / i18n）、`7a8694cb…`（12-13 03:03，qwen4exp 强制内置引擎 / 组件更新只列可选引擎包）、
> `4fd48f14…`（12-13 03:23，Tr.f 动态文案 i18n 定稿，**最终版**）；
> 完整版 APK 有 4 个：`505bb169…`（12-12）→ `93d09ab0…`（12-13 02:35）→ `6dc026be…`（12-13 03:03）→ `468866d2…`（12-13 03:24，**最终版**）。
> 仓库当前公开的只有 `4fd48f14…` 与 `468866d2…`，其余快照均已被覆盖作废，不要再用它们做分发/校验。

## 6. 如何重跑上传（幂等）

### 6.1 准备

```powershell
# 只从环境变量注入密钥，不要写进任何文件
$env:MODELSCOPE_API_KEY = "ms-你的token"          # https://www.modelscope.cn/my/myaccesstoken，需 write 权限
$stage = Join-Path $env:TEMP "diskinfer-ms-1.1.1\stage"
```

暂存目录（`%TEMP%`，按仓库结构摆放；脚本会递归扫描并按路径分类）：

```
%TEMP%\diskinfer-ms-1.1.1\stage\
├── app\
│   ├── diskinfer-1.1.1.apk              ← H:\Diskinfer-Release-20261128\diskinfer-android\app\build\outputs\apk\release\app-release.apk
│   └── diskinfer-full-1.1.1.apk         ← F:\Diskinfer\android-client\app\build\outputs\apk\release\app-release.apk
├── engines\<name>\1.1.1\*.zip          ← H:\Diskinfer-Release-20261128\engine-packs\（含 by-abi；3 个合集包用加好 engine.json 的副本）
└── backends\<name>\1.0.0\*.zip         ← module-packs 旧包（+engine.json 副本）与 optional-backends\out 新包（原样）
```

生成暂存目录用本次新增的辅助脚本 `tools/modelscope/stage_release_1.1.1.py`（发布专用，路径按本机 H:/F: 硬编码；
环境变量 `WITH_APKS=0` 可只准备引擎/后端，`=1`（默认）连 APK 一起复制）。`manifest.json` 由上传工具自动生成在 stage 根目录并排除在扫描外。

### 6.2 试运行 + 正式上传

```powershell
$tool = "H:\Diskinfer-Release-20261128\tools\modelscope\upload_modelscope.py"

# 1) 先看清单（不上传）
python $tool --repo HornStudio/diskinfer-engine --dir $stage --app-version 1.1.1 --version-code 8 --dry-run

# 2) 正式上传（sha256 相同的文件自动跳过，可反复重跑；结束时自动公开自检）
python $tool --repo HornStudio/diskinfer-engine --dir $stage --app-version 1.1.1 --version-code 8
```

### 6.3 必须的 manifest 后处理（`app-full`）

直接用原工具生成的 manifest 会把两个 APK 都标成 `kind="app"` 并都放进 `app.files`（自动更新可能选中完整版）。
本次发布用辅助脚本 `tools/modelscope/finalize_manifest_app_full.py` 在**工具跑完之后**重建并覆盖 `manifest.json`
（`upload_modelscope.py` 本身未改动）；核心逻辑：

```python
# tools/modelscope/finalize_manifest_app_full.py 核心逻辑（发布专用）
import importlib.util, json, os, sys
spec = importlib.util.spec_from_file_location(
    "upload_modelscope", r"H:\Diskinfer-Release-20261128\tools\modelscope\upload_modelscope.py")
um = importlib.util.module_from_spec(spec); spec.loader.exec_module(um)

client = um.ModelScopeClient(um.DEFAULT_ENDPOINT, "HornStudio/diskinfer-engine", "master",
                             os.environ["MODELSCOPE_API_KEY"])
stage = os.path.join(os.environ["TEMP"], "diskinfer-ms-1.1.1", "stage")
files = um.collect_local_files(stage, "", um.DEFAULT_EXCLUDES, um.DEFAULT_IGNORE_DIRS,
                               os.path.join(stage, "manifest.json"))
# 1) 先按常规流程上传差异文件（复用 um.build_plan / um.upload_lfs_files 等）
# 2) 生成 manifest，并把完整版改成 app-full、从 app.files 移除：
man = um.build_manifest(client, files, "1.1.1", 8, "manifest.json")
for e in man["files"]:
    if e["path"] == "app/diskinfer-full-1.1.1.apk":
        e["kind"] = "app-full"
man["app"]["files"] = [e for e in man["files"] if e["kind"] == "app"]
# 3) 写盘 + 上传 + 公开校验（um.upload_manifest / um.verify_public）
```

> 也就是说：**只跑 §6.2 会把 `app-full` 语义还原成普通 `app`**。若只是补传引擎/后端文件、不动 APK，可以只跑 §6.2，
> 但最终 manifest 需要有 `app-full` 时必须再执行 §6.3（`tools/modelscope/finalize_manifest_app_full.py` 会同时完成差量上传与
> manifest 定制，并写 `%TEMP%\diskinfer-ms-1.1.1\finalize-report.json`、`manifest-final.json`）。

### 6.4 清理 / 维护

```powershell
# 例：删除旧的两份 module-packs 后端包（先同步从暂存目录移除，再重跑 §6.3 刷新 manifest）
python $tool --repo HornStudio/diskinfer-engine --dir $stage --cleanup-only `
    --delete-remote backends/creation/1.0.0/creation-backend-arm64.zip `
    --delete-remote backends/finetune/1.0.0/finetune-backend-arm64-qvac-v1.0.zip

# 清理测试文件（历史遗留，不属于 1.1.1 发布物）
python $tool --repo HornStudio/diskinfer-engine --dir $stage --cleanup-only --delete-remote _smoke/dummy.bin
```

> 注意：删除用 commit `delete` 动作（专用 DELETE 接口对 API token 返回 401）。删仓库只能网页控制台。

## 7. 注意事项与风险

### 7.1 ModelScope 非典型分发风险（最重要）

1. **平台定位风险**：ModelScope 是模型/数据集社区，用它公开分发 **APK 与推理/后端二进制属于非典型用途**，存在被平台审核、
   限流或下架的可能。**不要把 ModelScope 当作唯一分发渠道**，App 端应保留自有 OSS/CDN/官网等备用更新源与降级逻辑。
2. **仓库可见性**必须保持 public（private 后匿名下载立即失效）。发布后建议人工检查仓库页与 `openapi/v1/models/...` 的 `private` 字段。
3. **License 默认值**：仓库 License 是系统默认 Apache-2.0。`creation` 后端包含 Local Dream（**CC BY-NC 4.0**，非商用）与
   Qualcomm QNN 运行库，公开再分发前需确认许可证条款；仓库 License 与组件许可证不一致，建议在模型卡/README 里单独声明。
4. **APK 签名**：当前两个 APK 仍使用 **Android Debug 证书**（同一证书，可覆盖升级），不适合作为公开生产发行身份；
   正式对公众分发前应换 release keystore（换签名后老用户需卸载重装）。
5. **合规**：国内公开分发 App 涉及备案、隐私政策、`REQUEST_INSTALL_PACKAGES` 等要求，上线前需自行确认。
6. **地域/站点**：`.cn` 与 `.ai` 是两套账号与内容；本 manifest 里的 URL 全部绑定 `www.modelscope.cn`。

### 7.2 密钥与安全

- API key 只经环境变量 `MODELSCOPE_API_KEY` 传入，本次全程未写入任何文件/日志/文档；泄露后应立即在
  <https://www.modelscope.cn/my/myaccesstoken> 吊销重建。
- 公开仓库的内容任何人都能下载：不要上传测试签名私钥、未脱敏日志、用户数据。

### 7.3 版本与内容一致性

- `versionCode=8` / `versionName=1.1.1` 与最终 APK 的实际值一致（已用 `aapt dump badging` 核对）。
- `app/diskinfer-full-1.1.1.apk` 的 `kind` 是 `app-full`，**不要**把它加回 `app.files`，否则自动更新可能推完整版。
- manifest 的 `abi` 由**文件名**推导：两个 APK 文件名无 ABI 标记 → `abi=""`（App 更新检查对空 abi 兜底选中 `kind=="app"` 的条目）；
  `diskinfer-engine.zip` 等三 ABI 合并包同样为 `abi=""`；单 ABI 包为 `arm64-v8a` / `armeabi-v7a` / `x86_64`。
- 目录版本（`1.1.1` / `1.0.0`）与包内 `engine.json.version` 语义不同（见 §3.3、§4）。
- `manifest.backends.*.versions["1.0.0"]` 目前各有 2 个文件（新旧包并存），推荐新包；清理见 §6.4。

### 7.4 平台运维限制（实测）

- **CDN 缓存**：`manifest.json` 可能短时缓存，App 请求务必带 `?t=<timestamp>` 并允许重试。
- **LFS 下载**：`resolve` 对大文件先 302 到 CDN 签名直链，签名 URL 有时效，**每次下载都重新请求 resolve URL**，不要持久化 302 目标。
- **列表截断**：`repo/files` 单次最多返回 3000 条且无分页（当前仓库仅 24 个 blob，无影响）。
- **删除/改名**：API token 不能删仓库、专用 DELETE 接口被禁用；文件删除只能用 commit `delete`（见 §6.4）。
- **限流**：commit 有频率限制（429/Retry-After），上传脚本已做指数退避；一次发布尽量合并 commit。
- **行尾归一化**：inline 小文本 blob 会被服务端 CRLF→LF 改写（本次发布物均为二进制/LFS 或已由脚本归一化，不受影响）。

## 8. 本次未上传 / 不包含

- `module-packs/external-modules-release.zip`（旧后端合集，已被 `backends/` 单独分发的两个新包取代）
- 源码包（`diskinfer-android-source.zip`、`diskinfer-full-release-source.zip`）、`diskinfer-universal.apk`、`diskinfer-universal-core-only.apk`
- `sd-prototype/`、`verify-*/` 截图与测试日志、docs 文档等非发布物
- 仓库里历史遗留的 `_smoke/dummy.bin`（联调样本，未列入 manifest，可按 §6.4 清理）

## 9. 相关文件

| 文件 | 说明 |
|---|---|
| `tools/modelscope/upload_modelscope.py` | 上传脚本（扫描/sha256 去重/LFS/manifest/公开自检/清理） |
| `tools/modelscope/download_test.py` | 无 key 公开下载 + sha256 校验脚本 |
| `tools/modelscope/stage_release_1.1.1.py` | 本次新增：按仓库结构生成 `%TEMP%` 暂存目录（APK 可选、合集包加 engine.json 副本） |
| `tools/modelscope/finalize_manifest_app_full.py` | 本次新增：差量上传 + 定制 `app`/`app-full` manifest + 上传 + 公开校验 |
| `docs/modelscope-manifest-1.1.1.json` | 本次最终 manifest.json 的本地副本（与远端逐字节一致） |
| `docs/modelscope-repo-design.md` | ModelScope 发布方案与 API 实测细节 |
| `docs/modelscope-upload-1.1.1.md` | 本文 |
| `SHA256SUMS.txt` | 原始发布包 sha256（可与 §3.1 对照） |
