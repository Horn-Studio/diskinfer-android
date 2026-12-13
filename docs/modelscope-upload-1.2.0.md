# diskinfer 1.2.0 × ModelScope 发布记录（实测）

> 站点：`https://www.modelscope.cn`（国内站）　仓库：`HornStudio/diskinfer-engine`　分支：`master`
> 发布时间：**2026-12-13 12:31（Asia/Shanghai，完整版 1.2.0 补齐后的定稿）**
> 本次内容：**主 App 1.2.0（versionCode 9，PLE 词表多设备拆分）+ 完整版 APK 1.2.0（versionCode 9，clean 构建、含集群 PLE 词表拆分开关）**；
> 旧主包 1.1.1（`app-legacy`）与旧完整版 1.1.1（`app-full-legacy`）保留可下载；engines / backends 不动。
> 结果：**21 个文件 + 根 `manifest.json` 上传成功，公开 URL 匿名下载 + sha256 校验通过**（不需要 API key）。
> 本文不含任何 API key 明文；密钥只通过环境变量 `MODELSCOPE_API_KEY` 注入。

## 0. 关键 URL（可直接复制）

```
# 更新检查入口（App 读取，公开）—— appVersion=1.2.0 / versionCode=9
https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/manifest.json
sha256 = 4ad9bdbe4f59eca58d532c7fca2cc2e723c66df8d76151148c87fde7a5e4fad8  (21,040 B)

# 主 App APK 1.2.0（kind="app"，自动更新目标）
https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/app/diskinfer-1.2.0.apk
sha256 = 2cb38424fcd74960abc7cabf6e514e5aadd362d7c5c31ca52c6c8182d0349369  (34,338,213 B, 1.2.0 / versionCode 9)

# 完整版 APK 1.2.0（kind="app-full"，手动分发，不参与自动更新）
https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/app/diskinfer-full-1.2.0.apk
sha256 = d18fafa41c8ae5a2be3d69b0fb8fec15816834f12c8facbfefd15681fe926405  (86,490,529 B, 1.2.0 / versionCode 9)

# 旧 1.1.1 主包（kind="app-legacy"，保留可下载，不参与更新）
https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/app/diskinfer-1.1.1.apk
sha256 = 4fd48f1418a81bb77aa5cc7d47f7d4ddb06abc0e0939aead93bbe8a04e6480ed  (34,993,129 B, 1.1.1 / versionCode 8)

# 旧 1.1.1 完整版（kind="app-full-legacy"，保留可下载，不参与更新）
https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/app/diskinfer-full-1.1.1.apk
sha256 = 468866d229ceedd55e8aa3da938efc726fd223bdd4bc40f319076148d34152fc  (86,703,613 B, 1.1.1 / versionCode 8)
```

- 仓库页：<https://www.modelscope.cn/models/HornStudio/diskinfer-engine>
- `aapt` 复核：主包与完整版均为 `versionCode=9 / versionName=1.2.0`，均覆盖 `arm64-v8a`、`armeabi-v7a`、`x86_64`；旧 1.1.1 两个包为 `versionCode=8 / versionName=1.1.1`。
- **manifest 新 sha256**：`4ad9bdbe4f59eca58d532c7fca2cc2e723c66df8d76151148c87fde7a5e4fad8`（21,040 B，21 条）
- **commit**：主 App LFS `5445d65b74a1f12e8cc6affa8a660197acff0874`；完整版 LFS `9f7a1de815e8040de957973132c9a0651fbb2479`；最终 manifest `15691e157dab82abee53dc0c6667034fb90b780d`
- 被取代的中间 manifest commit：`d4385fed…`（12:15，仅主 App 1.2.0 + full 1.1.1）

## 1. 本次变更

| 项 | 处理 | 远端路径 | 大小 | sha256 | 版本 |
|---|---|---|---|---|---|
| 主 App 1.2.0 | 上传（LFS） | `app/diskinfer-1.2.0.apk` | 34,338,213 B（32.75 MiB） | `2cb38424fcd74960abc7cabf6e514e5aadd362d7c5c31ca52c6c8182d0349369` | 1.2.0 / 9 |
| 完整版 1.2.0 | 上传（LFS） | `app/diskinfer-full-1.2.0.apk` | 86,490,529 B（82.48 MiB） | `d18fafa41c8ae5a2be3d69b0fb8fec15816834f12c8facbfefd15681fe926405` | 1.2.0 / 9 |
| 旧主包 1.1.1 | 未动（保留） | `app/diskinfer-1.1.1.apk` | 34,993,129 B（33.37 MiB） | `4fd48f1418a81bb77aa5cc7d47f7d4ddb06abc0e0939aead93bbe8a04e6480ed` | 1.1.1 / 8 |
| 旧完整版 1.1.1 | 未动（保留，标 legacy） | `app/diskinfer-full-1.1.1.apk` | 86,703,613 B（82.68 MiB） | `468866d229ceedd55e8aa3da938efc726fd223bdd4bc40f319076148d34152fc` | 1.1.1 / 8 |
| 推理引擎包 ×13 | 未动 | `engines/<name>/1.1.1/*.zip` | — | 与 1.1.1 发布时一致 | engine 目录版本 1.1.1 |
| 可选后端包 ×4 | 未动 | `backends/<name>/1.0.0/*.zip` | — | 与 1.1.1 发布时一致 | 1.0.0 |

上传计划实测：主包轮 `plan: 1 to upload / 19 unchanged`；完整版轮 `plan: 1 to upload / 20 unchanged` —— 每轮只有新增 APK 需要上传，其余文件 sha256 未变自动跳过。

## 2. manifest.json 结构与 schema 兼容性

顶层摘要：

```json
{
  "schemaVersion": 1,
  "generatedAt": "2026-12-13T04:31:32Z",
  "repo": "HornStudio/diskinfer-engine",
  "revision": "master",
  "baseUrl": "https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master",
  "manifestUrl": "https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/manifest.json",
  "appVersion": "1.2.0",
  "versionCode": 9,
  "fileCount": 21,
  "totalSize": 680114297,
  "app": { "appVersion": "1.2.0", "versionCode": 9, "files": [ 主包 1.2.0 一条 ] },
  "engines": { "<name>": { "latest": "1.1.1", "versions": { "1.1.1": [FileEntry, ...] } }, ... },
  "backends": { "<name>": { "latest": "1.0.0", "versions": { "1.0.0": [FileEntry, ...] } }, ... }
}
```

`files` 共 21 条：`app`×1 + `app-full`×1 + `app-full-legacy`×1 + `app-legacy`×1 + `engine`×13 + `backend`×4。

**混合版本 / schema 兼容性说明**：

1. **`schemaVersion` 仍为 `1`**；顶层 `appVersion`/`versionCode` 表示"最新主 App"，即 1.2.0 / 9（本次与完整版一致）。
2. 主 App 条目：`path=app/diskinfer-1.2.0.apk`、`kind="app"`、`version="1.2.0"`，并带 `appVersion="1.2.0"`、`versionCode=9` 字段。
3. 完整版条目：`path=app/diskinfer-full-1.2.0.apk`、`kind="app-full"`、`version="1.2.0"`，同样带 `appVersion/versionCode=9`，**不进入 `app.files`**。
4. 两个 1.1.1 旧包分别标 `app-legacy` / `app-full-legacy`，只用于可追溯/可下载，不参与任何自动更新。
5. **更新检查只读 `app.files`**：该数组只有 1.2.0 主包一条（`versionCode=9 > 8`），客户端只会被提示升级到 1.2.0；`app-full*` / `*-legacy` 永远不会被自动选中。
6. `kind` 在原有 `app` / `engine` / `backend` / `other` 基础上**增量**增加 `app-full`、`app-full-legacy`、`app-legacy`；不认识这些值的旧客户端只要按 `kind=="app"` 或 `app.files` 过滤即完全兼容。
7. `engines` / `backends` 分组结构与内容**完全未变**（latest=1.1.1 / 1.0.0），组件更新页读这两个分组不受影响。
8. 上传工具本身**未强制"完整版与主 App 同版本"**——原 `upload_modelscope.py` 不写死版本关系；本次由 `tools/modelscope/finalize_manifest_1.2.0.py` 后处理生成混合版本 manifest（工具本体未改动）。

## 3. 公开校验证据（不使用 API key）

`tools/modelscope/download_test.py`（无 key，仅公开 `resolve` URL + 公开列表接口）重新下载并计算 sha256：

| 远端路径（无 key 下载） | 大小 | 期望/实际 sha256 | 结果 |
|---|---|---|---|
| `manifest.json` | 21,040 B（20.55 KiB） | `4ad9bdbe4f59eca58d532c7fca2cc2e723c66df8d76151148c87fde7a5e4fad8` | ✅ 通过 |
| `app/diskinfer-full-1.2.0.apk` | 86,490,529 B（82.48 MiB） | `d18fafa41c8ae5a2be3d69b0fb8fec15816834f12c8facbfefd15681fe926405` | ✅ 通过 |
| `app/diskinfer-1.2.0.apk` | 34,338,213 B（32.75 MiB） | `2cb38424fcd74960abc7cabf6e514e5aadd362d7c5c31ca52c6c8182d0349369` | ✅ 通过 |
| `app/diskinfer-full-1.1.1.apk`（legacy） | 86,703,613 B（82.68 MiB） | `468866d229ceedd55e8aa3da938efc726fd223bdd4bc40f319076148d34152fc` | ✅ 通过 |

上传脚本自带的公开校验：`verify: OK (public, no API key)`（核对 manifest 内容 + 远端列表里 21 个文件的 `Sha256`）。

## 4. 如何重跑（幂等）

```powershell
# 1) 密钥只从环境变量注入，不要写进任何文件
$env:MODELSCOPE_API_KEY = "ms-你的token"

# 2) 暂存目录（与仓库结构一致，本机在 %TEMP%）
#    app/diskinfer-1.2.0.apk             <- H:\...\diskinfer-android\app\build\outputs\apk\release\app-release.apk
#    app/diskinfer-full-1.2.0.apk        <- F:\Diskinfer\android-client\dist\diskinfer-full-1.2.0.apk
#    app/diskinfer-1.1.1.apk             <- 旧主包（保留为 app-legacy）
#    app/diskinfer-full-1.1.1.apk        <- 旧完整版（保留为 app-full-legacy）
#    engines\** 13 个 zip、backends\** 4 个 zip（与 1.1.1 发布一致）
$stage = Join-Path $env:TEMP "diskinfer-ms-1.1.1\stage"

# 3) 上传差异文件 + 生成混合版本 manifest + 公开校验
python H:\Diskinfer-Release-20261128\tools\modelscope\finalize_manifest_1.2.0.py
```

- 幂等：sha256 相同的文件自动跳过；manifest 内容未变（忽略 `generatedAt`）时不重复提交。
- 脚本内置保护：**只允许 `app/diskinfer-1.2.0.apk` 与 `app/diskinfer-full-1.2.0.apk` 作为新上传**，出现其它待上传文件会报错退出（确认要传别的文件时设 `ALLOW_EXTRA_UPLOADS=1`）。
- 以后若版本再升级：替换暂存目录里的 APK 并同步修改脚本顶部 `APP_VERSION` / `VERSION_CODE` / `MAIN_NEW` / `FULL_APK` / `FULL_VERSION` 常量，旧版本条目改标 `-legacy`。
- 想清理旧包：`upload_modelscope.py --cleanup-only --delete-remote app/diskinfer-1.1.1.apk`（或对应的 legacy 完整版），然后重跑本脚本刷新 manifest。

## 5. 注意事项与风险

- **混合版本语义**：仓库现有 1.2.0（主包 + 完整版，versionCode 9）和 1.1.1（两个 legacy 包，versionCode 8）。自动更新只走 `app.files` → 1.2.0 主包；完整版是手动分发产物，用户可自行下载安装。
- **不要**把 `app-full*` 或 `*-legacy` 放回 `app.files`，否则自动更新可能推错包。
- 两个 1.2.0 APK 仍是 **Android Debug 证书**（与此前一致），公开生产分发前应换 release keystore。
- ModelScope 非典型分发风险不变：平台审核/限流/下架风险，建议保留自有备用更新源；仓库可见性必须保持 public。
- CDN 缓存：App 拉 `manifest.json` 请带 `?t=<timestamp>` 并允许重试；LFS 大文件每次重新请求 `resolve` URL（302 签名有时效）。
- API key 全程只经环境变量传入，未写入仓库/日志/文档。

## 6. 相关文件

| 文件 | 说明 |
|---|---|
| `tools/modelscope/finalize_manifest_1.2.0.py` | 本次新增：1.2.0 差量上传 + 混合版本 manifest（app / app-full / app-full-legacy / app-legacy）+ 公开校验 |
| `tools/modelscope/upload_modelscope.py` | 通用上传脚本（未改动） |
| `tools/modelscope/download_test.py` | 无 key 公开下载 + sha256 校验（未改动） |
| `docs/modelscope-manifest-1.2.0.json` | 本次最终 manifest 的本地副本（与远端逐字节一致，sha256 `4ad9bdbe…`） |
| `docs/modelscope-manifest-1.1.1.json` | 已同步为最新远端 manifest（历史文件名沿用；1.1.1 时期内容见 `modelscope-upload-1.1.1.md` 与 ModelScope commit 历史） |
| `docs/modelscope-upload-1.1.1.md` | 1.1.1 时期发布记录（存档，顶部含 1.2.0 状态说明） |
| `docs/modelscope-repo-design.md` | ModelScope 发布方案与 API 实测细节 |
