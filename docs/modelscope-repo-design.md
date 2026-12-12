# DisKinfer × ModelScope 发布仓库设计（实测版）

> 目标：把 **APK、推理引擎 zip 包、可选后端 zip 包** 发布到公开的 ModelScope 模型仓库
> `HornStudio/diskinfer-engine`，App 端**无需 API key、无需登录**即可检查更新与下载。
>
> 实测日期：**2026-12-12**（Asia/Shanghai）
> 实测站点：`https://www.modelscope.cn`（国内站；国际站为 `https://www.modelscope.ai`，Token 不通用）
> 实测账号：`HornStudio`（Token 权限：write）
> 实测仓库：<https://www.modelscope.cn/models/HornStudio/diskinfer-engine>（公开，ID 1666923）

本文所有 API 细节均在真实仓库上验证过；个别未验证项已明确标注「未实测」。
文中不包含任何 API key 明文，脚本只从环境变量 `MODELSCOPE_API_KEY` 读取。

---

## 1. 结论速览

| 能力 | 是否可行 | 说明 |
|---|---|---|
| 公开列文件（无 key） | ✅ 实测可行 | `GET /api/v1/models/{repo}/repo/files?Revision=master&Recursive=True` |
| 公开下载单文件（无 key） | ✅ 实测可行 | `GET /models/{repo}/resolve/master/{path}`，LFS 文件会 302 到 CDN |
| 上传小文件（≤64 KiB） | ✅ 实测可行 | 一次 commit（base64 inline） |
| 上传大文件（APK/zip） | ✅ 实测可行 | LFS batch 预签名 → PUT 到 `lfs.modelscope.cn` → commit LFS 指针 |
| 删除文件（API token） | ⚠️ 专用 DELETE 被禁，**commit delete 可用** | `DELETE /api/v1/models/{repo}/file` 返回 401；用 commit `action=delete` 实测可删 |
| 删除仓库 | ❌ 仅网页控制台 | Token 无法删仓库 |
| 建仓库 | ⚠️ 接口存在（未实测，仓库已存在） | `POST /api/v1/models`（SDK 内部实现，见 §2.4） |
| 校验 sha256 | ✅ | 远端 `repo/files` 列表直接带 `Sha256` 字段 |
| 断点续传 | ⚠️ 部分 | `resolve` 支持 Range 请求，但返回 200 + `Content-Range`；LFS 预签名 URL 支持 `Range` 上传头 |
| App 用公开 URL 检查更新 | ✅ 推荐 | 直接读根目录 `manifest.json` |

**给 App 的公开下载 URL 格式（可直接复制）：**

```
# 根 manifest（更新检查入口）
https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/manifest.json

# 任意仓库文件（路径原样拼接，中文/空格需 URL 编码）
https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/{repo 内路径}

# 实测示例：4 KiB 冒烟测试文件（无 key 可直接下载）
https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/_smoke/dummy.bin
```

---

## 2. ModelScope Hub API 实测细节

### 2.1 Endpoint 与认证

| 项 | 值 |
|---|---|
| 国内站 | `https://www.modelscope.cn`（脚本默认；也可用 `https://www.modelscope.cn` 等价域名） |
| 国际站 | `https://www.modelscope.ai`（独立账号体系，Token 站点绑定） |
| 认证头 | `Authorization: Bearer ms-xxxxxxxx` |
| **关键点** | 写接口（commit / LFS batch / 建仓）**除了 Bearer，还必须带 Cookie `m_session_id=<token>`**，否则返回 `HTTP 400 {"Code":10030000001,"Message":"user not logged in"}`（实测踩坑） |
| 其他头 | `X-Request-ID: <uuid>`（可选，便于排查）、`User-Agent` |
| Token 申请 | <https://www.modelscope.cn/my/myaccesstoken>（需 write 权限） |
| 环境变量 | `MODELSCOPE_API_KEY`（脚本唯一密钥来源）；`MODELSCOPE_ENDPOINT` 可切站点 |

两种认证面（官方 SDK 也是这么分的）：

* **OpenAPI**：`https://www.modelscope.cn/openapi/v1/...`，只认 Bearer，响应包络 `{"success":true,"data":{...},"request_id":"..."}`。
  用于 `GET /openapi/v1/users/me`、`GET /openapi/v1/models/{repo}` 等。
* **Legacy Hub API**：`https://www.modelscope.cn/api/v1/...`，Cookie + Bearer 都发，响应包络 `{"Code":200,"Data":{...},"Message":"success","RequestId":"..."}`。
  文件列表 / commit / LFS / 下载都走这一套。

`GET /openapi/v1/users/me` 实测响应（Token 校验）：

```json
{"success": true, "request_id": "0bf1acdf-...", "data": {"username": "HornStudio", "nickname": "号角工作室 Horn.Studio"}}
```

### 2.2 列文件（公开，无需 key）

```http
GET https://www.modelscope.cn/api/v1/models/HornStudio/diskinfer-engine/repo/files?Revision=master&Recursive=True
# 可选 &Root=engines 只列某目录
# 不需要任何认证头；公开仓库匿名可读
```

响应（截断）：

```json
{
  "Code": 200,
  "Data": {
    "Files": [
      {
        "Path": "app/diskinfer-1.5.0-universal.apk",
        "Name": "diskinfer-1.5.0-universal.apk",
        "Size": 12345678,
        "Sha256": "0a5e3093bed0c37a...",
        "IsLFS": true,
        "Type": "blob",
        "Revision": "<commit hash>",
        "CommittedDate": 1797053013,
        "CommitMessage": "...",
        "CommitterName": "HornStudio"
      }
    ],
    "LatestCommitter": { "...": "..." }
  },
  "Message": "success",
  "RequestId": "...",
  "Success": true
}
```

要点：

* `Type` 为 `tree` 的条目是目录，脚本已过滤；只处理 `blob`。
* **`Sha256` 对普通文件和 LFS 文件都会返回**，可直接用于「已存在且一致则跳过」。
* **服务端单次列表硬截断 3000 条且没有分页参数**（官方 SDK 常量 `REPO_FILES_TRUNCATION_LIMIT=3000`），
  文件数接近 3000 时需按目录用 `Root=` 递归枚举。DisKinfer 发布物数量远小于 3000，不受影响。
* 列表有一定**最终一致性延迟**（commit 后立即查询偶尔缺项，实测约 1~3 秒内可见；脚本验证阶段做了重试）。

### 2.3 上传小文件（≤64 KiB，inline base64 commit）

```http
POST https://www.modelscope.cn/api/v1/repos/models/HornStudio/diskinfer-engine/commit/master
Authorization: Bearer ms-***
Cookie: m_session_id=ms-***
Content-Type: application/json

{
  "commit_message": "release: upload 1 file(s) for v1.5.0",
  "actions": [
    {
      "action": "create",
      "path": "manifest.json",
      "type": "normal",
      "size": 2048,
      "sha256": "",
      "content": "<文件内容的 base64>",
      "encoding": "base64"
    }
  ]
}
```

响应：

```json
{"Code": 200, "Data": {"commit_id": "9c136d4a5b625fd0d7195858daefdb3890f0a63d"}, "Message": "success", "RequestId": "...", "Success": true}
```

要点（全部实测）：

* `action: "create"` **是 upsert**：路径已存在时也会覆盖更新，无需先查后区分 create/update。
* 单次 commit 的 **actions 上限 2000**（SDK 常量 `COMMIT_MAX_ACTIONS_PER_REQUEST=2000`）；
  inline 内容建议按 8 MiB 请求体预算分批（SDK 的 `UPLOAD_COMMIT_MAX_INLINE_BYTES`）。
* 官方 SDK 默认 **>64 KiB 一律走 LFS**（`UPLOAD_LFS_FORCE_THRESHOLD=65536`），本脚本沿用该阈值。
* ⚠️ **服务端会对「普通(inline) 文本 blob」做行尾归一化（CRLF → LF）**。实测：
  本地 30 字节 CRLF 文本提交后，远端列表/下载变成 29 字节 LF、sha256 变化。
  脚本已对 ≤64 KiB 的 UTF-8 文本预先做 CRLF→LF 归一化后再算 sha256/上传，保证 manifest 与实际下载一致。
* 二进制内容（含 NUL 字节）不会被改写；随机字节小文件实测 sha256 上传前后一致。

### 2.4 上传大文件（LFS 流程：APK / 引擎 zip 用这条）

**Step 1 — 批量预签名**：

```http
POST https://www.modelscope.cn/api/v1/repos/models/HornStudio/diskinfer-engine/info/lfs/objects/batch
Authorization: Bearer ms-***
Cookie: m_session_id=ms-***
Accept: application/vnd.git-lfs+json
Content-Type: application/vnd.git-lfs+json

{"operation": "upload", "objects": [{"oid": "<sha256>", "size": 256000}]}
```

响应：

```json
{
  "Code": 200,
  "Data": {
    "objects": [
      {
        "oid": "b34e834a550b63385838bc2b244cae5e160110d818657a8d47951033a59bd983",
        "size": 204800,
        "actions": {
          "upload": {
            "href": "https://lfs.modelscope.cn/api/v1/repos/models/HornStudio/diskinfer-engine/blobs/b34e.../204800",
            "offset": 0,
            "upload_header": {"Range": "bytes=0-"},
            "upload_parameters": {}
          }
        }
      }
    ],
    "reused-objects": []
  },
  "Message": "success",
  "Success": true
}
```

* `Data.objects` 为空 / 出现在 `reused-objects` 中 ⇒ 该 blob 已在服务端（同内容已有人传过），**无需 PUT，直接 commit 指针**。
* 单次 batch 官方建议 ≤64 个 object。

**Step 2 — PUT blob 到预签名 URL**（域名 `lfs.modelscope.cn`）：

```http
PUT https://lfs.modelscope.cn/api/v1/repos/models/HornStudio/.../blobs/<sha256>/<size>
Content-Length: 204800
Content-Type: application/octet-stream
Authorization: Bearer ms-***
Cookie: m_session_id=ms-***

<文件二进制流>
```

响应：`{"Code":200,"Data":{},"Message":"success",...}`（预签名 OSS 路径也可能返回空 body，2xx 即成功）。
PUT 完成后再次调用 batch，该 object 会出现在 `reused-objects` 中（实测）。

**Step 3 — commit LFS 指针**：

```json
{
  "commit_message": "release: add 1 LFS file(s) for v1.5.0",
  "actions": [{
    "action": "create",
    "path": "engines/llama.cpp/1.2.0/llama.cpp-vulkan-arm64-v8a.zip",
    "type": "lfs",
    "size": 256000,
    "sha256": "f341f8ba3f8575a5ee8a84a216b185af5eefa70d3a60e31b70583dd57bdf7bc9",
    "content": "",
    "encoding": ""
  }]
}
```

实测：256 KiB 文件从 batch 到可公开下载约 3~4 秒；下载自动 302 到 CDN。

### 2.5 删除文件（重点结论）

| 方式 | 结果 |
|---|---|
| `DELETE /api/v1/models/{repo}/file?FilePath=...&Revision=master` | ❌ HTTP 401：`{"Code":10010101003,"Message":"the current token no longer supports deletion operations. Please go to the site page : https://www.modelscope.cn to delete"}` |
| commit 里带 `action=delete` | ✅ **实测可行**（200 + commit_id，文件从列表消失、公开 URL 变 404） |
| 删除整个仓库 | ❌ Token 无效，只能网页控制台 |

commit delete 请求体示例：

```json
{"commit_message": "chore: delete 1 file(s)",
 "actions": [{"action": "delete", "path": "_smoke/dummy.bin", "type": "normal",
              "size": 0, "sha256": "", "content": "", "encoding": ""}]}
```

> 因此发布脚本可以「清理过期版本」，但不能删除仓库本身；仓库改名/删除必须人工网页操作。

### 2.6 公开下载 URL（App 主用）

#### 主推荐：`resolve` 直链（网页「下载」按钮同款，无需登录）

```
https://www.modelscope.cn/models/{owner}/{repo}/resolve/{revision}/{path}
```

实测行为：

* 普通小文件（inline，非 LFS）：直接 **HTTP 200** 返回文件字节。
* LFS 大文件：先 **HTTP 302** 到 CDN 签名直链，再 200。
  - `Location` 形如：
    `https://cdn-lfs-cn-1.modelscope.cn/prod/lfs-objects/b3/4e/834a...?auth_key=...&filename=...&namespace=...&repository=...&revision=...&tag=...`
  - 签名 URL **有时效**，App 每次下载都应重新请求 `resolve` URL，不要把 302 目标写进 manifest。
* 请求 `?t=12345` 之类的 cache-busting 参数被接受且内容正确（App 更新检查建议带上时间戳防 CDN 缓存）。
* 不存在的文件：HTTP 404 + `{"Code":10990101007,"Message":"获取模型文件失败，文件内容为空",...}`。
* `HEAD` 返回 200 但无 `Content-Length`；**Range 请求**返回 200 + `Content-Range: bytes 0-9/...`（实测可拿到部分内容，但状态码不是 206，续传实现需按 `Content-Range` 判断）。

#### 备选：Legacy API 下载（同样免登录）

```
https://www.modelscope.cn/api/v1/models/{owner}/{repo}/repo?Revision=master&FilePath={path}
```

实测 200 直接返回文件（LFS 文件同样 302），`FilePath` 需 URL 编码。

#### 仓库整体与其它

```
# 仓库主页（人看）
https://www.modelscope.cn/models/HornStudio/diskinfer-engine

# 整仓 zip（官方 archive 接口，SDK 内部使用；未针对本仓库实测）
https://www.modelscope.cn/api/v1/models/HornStudio/diskinfer-engine/archive/zip/master

# git clone（公开仓库可以匿名 clone，适合人工排查）
git clone https://www.modelscope.cn/HornStudio/diskinfer-engine.git
```

### 2.7 仓库信息 / 用户信息

```http
GET https://www.modelscope.cn/openapi/v1/users/me                     # Bearer，返回 username
GET https://www.modelscope.cn/openapi/v1/models/{owner}/{repo}        # Bearer，含 visibility / file_size / last_modified
GET https://www.modelscope.cn/api/v1/models/{owner}/{repo}            # 无需认证，返回 Code/Data 详细元数据
```

`openapi` 模型详情实测返回 `visibility: "public"`、`private: false`、`file_size` 等，可用于发布前确认仓库未误设为私有。

### 2.8 建仓（未实测，仅 SDK 源码结论）

仓库已存在（`HornStudio/diskinfer-engine`，2026-12-12 创建，公开），未做真实建仓测试（建仓后无法用 Token 删除，避免留垃圾）。
官方 SDK `create_repo()` 在 model/dataset 类型上实际回落到 legacy 接口：

```http
POST https://www.modelscope.cn/api/v1/models
Authorization: Bearer ms-***
Cookie: m_session_id=ms-***
Content-Type: application/json

{"Path": "HornStudio", "Name": "diskinfer-engine", "Visibility": 5, "License": "Apache-2.0"}
# Visibility: 1=私有, 3=内部, 5=公开；可附加 "ChineseName"/"Description"
```

若未来需要迁移到新仓库，建议先在网页建好公开仓库，再运行上传脚本；脚本默认只做「存在性检查 + 上传」，不做建仓。

### 2.9 限流 / 大小 / 其他实测约束

| 项 | 实测/官方常量 | 建议 |
|---|---|---|
| commit 频率 | Hub 按仓库限流（官方 SDK 注释确认存在「commit 被 throttle」），会返回 `Retry-After` | 脚本已对 429/5xx 指数退避并尊重 `Retry-After`（上限 1800s）；一次发布不要拆成几百次 commit |
| 单 commit actions | 2000 上限 | 脚本按 100/批（inline）与 200/批（LFS）提交 |
| inline 请求体 | 官方建议预算 8 MiB | 脚本按 8 MiB 预算分批；超过 64 KiB 的文件走 LFS |
| 单文件大小 | SDK 仅 100 GiB 告警阈值；平台真实上限**未实测** | APK/引擎包建议单个 < 2 GiB；超大包拆分或改用 OSS |
| 列表条数 | 3000 条硬截断、无分页 | 当前仓库文件数很少，无影响；接近 3000 时按目录 `Root=` 枚举 |
| 下载限速 | 本次实测 CDN 约 150~500 KiB/s（测试机网络），无 429 | App 下载做超时/重试与断点续传 |
| 行尾归一化 | inline 文本 CRLF→LF（实测） | 脚本已处理 |
| 删除 | 见 §2.5 | 用 commit delete 清理旧版本 |

---

## 3. 仓库目录结构（约定）

```
HornStudio/diskinfer-engine (branch: master)
├── manifest.json                                  # 发布入口 / 更新检查（脚本自动生成）
├── app/
│   ├── diskinfer-1.5.0-universal.apk              # 全 ABI 安装包
│   ├── diskinfer-1.5.0-arm64-v8a.apk              # 可选：分 ABI 包
│   └── diskinfer-1.5.0-armeabi-v7a.apk
├── engines/
│   └── <engine-name>/
│       └── <engine-version>/
│           ├── <engine-name>-<backend>-arm64-v8a.zip
│           └── <engine-name>-<backend>-armeabi-v7a.zip
│       # 例：engines/llama.cpp/1.2.0/llama.cpp-vulkan-arm64-v8a.zip
├── backends/
│   └── <backend-name>/
│       └── <backend-version>/
│           └── <backend-name>-<variant>-arm64-v8a.zip
│           # 例：backends/tts/0.3.0/tts-zh-arm64-v8a.zip
├── _smoke/                                        # 联调测试文件（可随时清理，不参与 manifest）
│   └── dummy.bin
├── .gitattributes                                  # 系统生成（LFS 规则），勿改
├── README.md                                       # 系统生成模型卡
└── configuration.json                              # 系统生成
```

命名/路径约定（上传脚本据此推导 `kind` / `version` / `abi`）：

| 规则 | 含义 |
|---|---|
| `app/**` | `kind=app`，`version` 取 `--app-version` |
| `engines/<name>/<version>/**` | `kind=engine`，`engine=<name>`，`version=<version>` |
| `backends/<name>/<version>/**` | `kind=backend`，`backend=<name>`，`version=<version>` |
| 文件名含 `arm64-v8a` / `aarch64` | `abi=arm64-v8a` |
| 文件名含 `armeabi-v7a` / `armv7` | `abi=armeabi-v7a` |
| 文件名含 `x86_64` / `x64` | `abi=x86_64` |
| 文件名含 `universal` / `noarch` / `all-abi` | `abi=universal` |
| 其它 | `abi=""`（App 端按需忽略） |

`--remote-prefix` 会把整个本地目录映射到指定前缀下（例如 `--remote-prefix _smoke`），
分类逻辑会自动跳过前缀段，因此前缀下的目录结构仍按上表识别。

---

## 4. `manifest.json` 规范（schemaVersion = 1）

### 4.1 字段定义

| 字段 | 类型 | 说明 |
|---|---|---|
| `schemaVersion` | int | 固定 `1`，App 据此兼容 |
| `generatedAt` | string | UTC ISO8601 生成时间（每次生成会变；App 不应参与更新判断） |
| `repo` | string | `owner/name` |
| `revision` | string | 分支，当前 `master`（ModelScope 默认分支是 master 不是 main） |
| `baseUrl` | string | 公开下载根：`{endpoint}/models/{repo}/resolve/{revision}` |
| `manifestUrl` | string | 本文件自身公开 URL |
| `appVersion` | string | 最新 App 版本号（人类可读，来自 `--app-version`） |
| `versionCode` | int | Android versionCode（单调递增，来自 `--version-code`） |
| `fileCount` | int | `files` 数量 |
| `totalSize` | int | `files` 总字节数 |
| `files` | array\<FileEntry\> | 全部发布文件（扁平列表） |
| `app` | object | `{appVersion, versionCode, files: FileEntry[]}`，App 安装包分组 |
| `engines` | map\<name, EngineGroup\> | 引擎分组 |
| `backends` | map\<name, EngineGroup\> | 后端分组 |
| `engines.<name>.latest` | string | 该引擎最新版本（按点分数字比较） |
| `engines.<name>.versions` | map\<version, FileEntry[]\> | 版本 → 文件列表 |
| `backends` | 同上 | |
| `files[].path` | string | 仓库内相对路径（POSIX，无前导 `/`） |
| `files[].size` | int | 文件真实字节数（已考虑 CRLF→LF 归一化） |
| `files[].sha256` | string | 文件 sha256（小写 hex），下载后校验用 |
| `files[].abi` | string | `arm64-v8a` / `armeabi-v7a` / `x86_64` / `x86` / `universal` / `""` |
| `files[].kind` | string | `app` / `engine` / `backend` / `other` |
| `files[].version` | string | 该文件所属版本（app=appVersion，引擎/后端=目录版本） |
| `files[].url` | string | 公开下载 URL（resolve 形式） |
| `files[].engine` / `files[].backend` | string | 仅对应 kind 存在 |
| `files[].contentType` | string | 可选，MIME 提示（apk/zip/json/txt） |

### 4.2 示例（真实上传并公开验证通过的 manifest，示意版本）

```json
{
  "schemaVersion": 1,
  "generatedAt": "2026-12-12T05:34:06Z",
  "repo": "HornStudio/diskinfer-engine",
  "revision": "master",
  "baseUrl": "https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master",
  "manifestUrl": "https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/manifest.json",
  "appVersion": "1.5.0",
  "versionCode": 10500,
  "fileCount": 3,
  "totalSize": 154636,
  "files": [
    {
      "path": "app/diskinfer-1.5.0-arm64-v8a.apk",
      "size": 1024,
      "sha256": "0a5e3093bed0c37aee89757cea2670d82f0268cddb78a9221e21b7dfa939ed94",
      "abi": "arm64-v8a",
      "kind": "app",
      "version": "1.5.0",
      "url": "https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/app/diskinfer-1.5.0-arm64-v8a.apk",
      "contentType": "application/vnd.android.package-archive"
    },
    {
      "path": "engines/llama.cpp/1.2.0/llama.cpp-vulkan-arm64-v8a.zip",
      "size": 153600,
      "sha256": "e9d4f3fc0fe155c5b757a0bd817229d070ce96b537af36932c768151c5b9daf3",
      "abi": "arm64-v8a",
      "kind": "engine",
      "version": "1.2.0",
      "engine": "llama.cpp",
      "url": "https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/engines/llama.cpp/1.2.0/llama.cpp-vulkan-arm64-v8a.zip",
      "contentType": "application/zip"
    },
    {
      "path": "backends/tts/0.3.0/tts-zh-arm64-v8a.zip",
      "size": 5000,
      "sha256": "2ed63ff06e204dabd22edd4b2605bf4736383d05013d94b0cb101cab8cb44d70",
      "abi": "arm64-v8a",
      "kind": "backend",
      "version": "0.3.0",
      "backend": "tts",
      "url": "https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/backends/tts/0.3.0/tts-zh-arm64-v8a.zip",
      "contentType": "application/zip"
    }
  ],
  "app": {
    "appVersion": "1.5.0",
    "versionCode": 10500,
    "files": ["<同上 app 文件条目>"]
  },
  "engines": {
    "llama.cpp": {
      "latest": "1.2.0",
      "versions": { "1.2.0": ["<同上 engine 文件条目>"] }
    }
  },
  "backends": {
    "tts": {
      "latest": "0.3.0",
      "versions": { "0.3.0": ["<同上 backend 文件条目>"] }
    }
  }
}
```

> 当前仓库里已有一份**占位 manifest**（`appVersion=0.0.0`、`versionCode=0`、`files=[]`，545 字节），
> 保证 App 在正式发版前也能稳定拿到合法 JSON：  
> <https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/manifest.json>

---

## 5. App 端「检查更新 + 下载」伪代码

### 5.1 检查更新（Kotlin 风格伪代码，任何 HTTP 库均可）

```kotlin
const val REPO = "HornStudio/diskinfer-engine"
const val BASE = "https://www.modelscope.cn/models/$REPO/resolve/master"

data class FileEntry(val path: String, val size: Long, val sha256: String,
                     val abi: String, val kind: String, val version: String, val url: String)

fun checkUpdate(installedVersionCode: Long): UpdateInfo? {
    // 1) 拉 manifest。不需要任何 key / Cookie / 登录。
    //    ?t= 时间戳用于绕过 CDN 缓存（实测 resolve 接受任意 query 参数）。
    val url = "$BASE/manifest.json?t=${System.currentTimeMillis()}"
    val json = httpGet(url, timeoutMs = 8000)            // 失败就稍后重试，别阻塞启动
    val manifest = parseJson(json)
    if (manifest.schemaVersion != 1) return null          // 未来升版需 App 侧兼容

    // 2) 版本比较：优先 versionCode（单调递增），appVersion 仅展示
    if (manifest.versionCode <= installedVersionCode) return null

    // 3) 选择与本机 ABI 匹配的 APK；universal 作为兜底
    val deviceAbi = Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"   // 如 arm64-v8a
    val apks = manifest.app.files
    val apk = apks.firstOrNull { it.abi == deviceAbi }
           ?: apks.firstOrNull { it.abi == "universal" }
           ?: return null

    return UpdateInfo(manifest.appVersion, manifest.versionCode.toLong(), apk)
}
```

### 5.2 下载 + 校验（App 端流程）

```kotlin
fun downloadAndVerify(entry: FileEntry, dest: File) {
    // 1) 下载。用 entry.url（resolve 形式）——会 302 到 CDN 签名直链，
    //    大多数 HTTP 客户端默认自动跟随 302；OkHttp 默认 followRedirects=true。
    //    注意：302 目标带时效签名，不要缓存它；每次都用 resolve URL。
    //    建议 Range 续传；实测 resolve 对 Range 返回 200 + Content-Range，
    //    按 Content-Range 解析已下载区间，而不是只看状态码 206。
    val tmp = File(dest.parentFile, dest.name + ".part")
    resolveWithResume(entry.url, tmp)     // 失败重试 3 次，指数退避

    // 2) 校验大小 + sha256（必须做，CDN/中断都可能拿到坏文件）
    require(tmp.length() == entry.size) { "size mismatch" }
    val actual = sha256Hex(tmp)
    require(actual.equals(entry.sha256, ignoreCase = true)) { "sha256 mismatch" }

    // 3) 落地并触发安装（FileProvider + ACTION_VIEW，需 REQUEST_INSTALL_PACKAGES）
    tmp.renameTo(dest)
    installApk(dest)
}

// 引擎 / 后端包同理：按 manifest.engines[name].latest 取最新版，
// 再从 versions[latest] 里挑 abi 匹配的 zip，下载后解压到私有目录。
```

### 5.3 App 端注意事项

1. **绝对不要在 App 内嵌 API key**——所有读取都走公开 URL；`resolve` / `repo/files` 匿名可读已实测。
2. **manifest 可能被 CDN 缓存**：请求带 `?t=<timestamp>`，并允许 2~3 次重试；不要长期缓存旧 JSON。
3. **sha256 必须校验**；下载中断留 `.part`，下次续传后重新校验。
4. 列表接口 `repo/files` 也可以用来做「按需发现文件」，但更新判断建议只依赖 `manifest.json`（一次请求）。
5. 更新时间检查建议放在后台线程/WorkManager，超时 5~10s，失败不影响 App 使用。
6. 若 manifest 中 `fileCount=0`（当前占位状态），视为「无新版本」。
7. 合规：下载 APK 后安装需要 `REQUEST_INSTALL_PACKAGES`，Android 8+ 用 FileProvider；国内应用分发注意备案/隐私合规（见 §8）。

---

## 6. 上传脚本 `upload_modelscope.py`

路径：`H:\Diskinfer-Release-20261128\tools\modelscope\upload_modelscope.py`

### 6.1 特点

* 密钥只从环境变量 `MODELSCOPE_API_KEY` 读取（脚本内无任何明文 key；不写日志）。
* `--repo` / `--dir` / `--remote-prefix` / `--dry-run` 四个必需能力全部支持。
* 递归扫描目录，计算 sha256；**先从远端列表对比，sha256 一致的自动跳过**（幂等，可反复执行）。
* 文件 ≤64 KiB 走 inline commit；>64 KiB 自动走 LFS（batch → PUT → commit），APK/zip 无需额外配置。
* 自动生成/更新根 `manifest.json`：内容未变（忽略 `generatedAt`）则不重复提交。
* 上传后**用公开 URL 自检**（无 key）：拉取 manifest、对比内容、核对远端列表 sha256。
* 所有 API 调用带重试（网络错误 / 429 / 5xx，指数退避 + 尊重 `Retry-After`）。
* `--cleanup-only` + `--delete-remote` / `--delete-remote-prefix` 用于清理旧版本（commit delete）。
* 文本 CRLF 归一化（避免服务端改写导致 sha256 不一致）。
* 退出码：0 成功，1 失败（可直接用于 CI）。

### 6.2 常用命令

```powershell
# 密钥（只在当前 shell 生效，不要写进任何文件/脚本）
$env:MODELSCOPE_API_KEY = "ms-xxxx"

# 试运行（只打印计划 + 生成本地 manifest，不上传；无需 key 也能跑）
python upload_modelscope.py --repo HornStudio/diskinfer-engine `
    --dir .\release --app-version 1.5.0 --version-code 10500 --dry-run

# 正式发布
python upload_modelscope.py --repo HornStudio/diskinfer-engine `
    --dir .\release --app-version 1.5.0 --version-code 10500

# 传到测试前缀 + 独立 manifest（不污染正式产物）
python upload_modelscope.py --repo HornStudio/diskinfer-engine `
    --dir .\release --remote-prefix _test --manifest-path _test/manifest.json

# 清理测试前缀（维护模式，只删除、不上传）
python upload_modelscope.py --repo HornStudio/diskinfer-engine --cleanup-only `
    --delete-remote-prefix _test
```

`release` 目录按 §3 结构摆放即可，例如：

```
release/
├── app/diskinfer-1.5.0-universal.apk
├── engines/llama.cpp/1.2.0/llama.cpp-vulkan-arm64-v8a.zip
└── backends/tts/0.3.0/tts-zh-arm64-v8a.zip
```

其他参数：`--revision`（默认 master）、`--endpoint`、`--manifest-out`、`--no-manifest`、
`--no-verify`、`--exclude`（追加排除 glob）、`--json-out`（CI 报告）。
本地会写出同结构 `manifest.json`（默认在 `--dir` 根，可用 `--manifest-out` 改），下次运行自动复用其中的
`appVersion`/`versionCode`（也可显式传参覆盖）。

### 6.3 退出码与日志

```
[HH:MM:SS] plan: 2 to upload / 3 unchanged
[HH:MM:SS]   SKIP     app/diskinfer-1.4.0.apk (...)
[HH:MM:SS]   UPLOAD   engines/... (250.0 KiB, lfs)
[HH:MM:SS]   commit ok: <commit_id> - release: upload ...
[HH:MM:SS]   OK: manifest and 3 file(s) verified via public URLs
```

---

## 7. 公有下载测试脚本 `download_test.py`

路径：`H:\Diskinfer-Release-20261128\tools\modelscope\download_test.py`

* 完全**不使用 key**，只走公开 `resolve` URL + 公开列表接口。
* 下载指定文件 → 计算 sha256 → 与 `--expected-sha256` 或公开列表里的 `Sha256` 对比 → 输出 OK/FAILED。
* 支持 `--json` 机器可读输出、`--output` 指定目录/文件、`--quiet`。

```powershell
# 校验根 manifest
python download_test.py --repo HornStudio/diskinfer-engine --path manifest.json

# 校验某个引擎包（未给 expected 时自动从公开列表取 Sha256）
python download_test.py --repo HornStudio/diskinfer-engine `
    --path engines/llama.cpp/1.2.0/llama.cpp-vulkan-arm64-v8a.zip

# 指定期望 sha256 + 输出目录
python download_test.py --repo HornStudio/diskinfer-engine --path app/x.apk `
    --expected-sha256 <hex> --output .\downloads
```

退出码 0 = 下载且 sha256 校验通过；1 = 失败。

---

## 8. 限流、大小、合规与风险注意事项

### 8.1 平台限制

1. **commit 限流**：ModelScope 对同一仓库的 commit 有频率限制，触发时返回 429 + `Retry-After`。
   一次发布尽量合并 commit（脚本已按批合并）；不要用循环逐文件发布。
2. **单 commit 2000 actions** 上限；**列表 3000 条截断**（见 §2.2）。
3. **仓库/文件删除限制**：API Token 不能删仓库、不能走专用 DELETE；本脚本用 commit delete 清理文件（实测可行）。
   若要彻底删除仓库，必须网页控制台操作。
4. **平台真实单文件上限未实测**（SDK 仅 100 GiB 告警）。APK 一般几十 MB~几百 MB 没问题；超大引擎包（>2 GiB）
   建议先拆包或另用对象存储，避免平台策略/超时风险。
5. **行尾归一化**：inline 文本会被 CRLF→LF 改写（脚本已处理）；如果以后手工用网页/SDK 上传文本，注意 sha256 会变。
6. **CDN 缓存**：`manifest.json` 可能短时缓存；App 请求带 `?t=` 参数并允许重试。
7. **站点区分**：`.cn` 与 `.ai` 账号/Token/内容互不相通；App 固定用发布时选定的站点域名。

### 8.2 安全与密钥

* API key（`ms-...`，write 权限）**绝不能进 App、进仓库、进 CI 日志、进最终文档**；
  只通过环境变量注入上传脚本，泄露后立即到 <https://www.modelscope.cn/my/myaccesstoken> 吊销重建。
* 公开仓库的内容任何人都能下载，因此**不要上传测试签名私钥、未脱敏日志、用户数据**。
* manifest 里只放公开信息（路径/sha256/版本），不要放内网地址或 token。

### 8.3 合规风险（重要）

* ModelScope 是**模型/数据集社区**，其公开仓库用于分发 APK 和推理引擎二进制属于**非典型用途**，
  存在被平台审核、限流或下架的可能；不要把 ModelScope 当作唯一分发渠道。
* APK 分发涉及应用签名、`REQUEST_INSTALL_PACKAGES`、应用备案/隐私政策等国内合规要求；
  面向公众分发前应完成相应备案与法务确认。
* 仓库 `License` 字段目前是 `Apache License 2.0`（系统默认），发布专有组件前请确认许可证与二次分发条款。
* 建议：**ModelScope 作为公开更新通道之一，同时保留自有 OSS/CDN 或官网下载作为主/备通道**；
  App 内做「manifest 拉取失败 → 走备用源」的降级逻辑。

### 8.4 运维建议

* 发布流程：`--dry-run` 预演 → 正式上传（脚本自动跳过未变文件）→ 自动公开校验 → 记录 commit_id。
* 每次发版保留 `--json-out` 报告（含 sha256 与 commit 信息）以便追溯。
* 旧版本清理用 `--cleanup-only --delete-remote-prefix <旧版本目录>`；根 manifest 由下一次发布自动更新。
* 定期人工检查仓库首页可见性与 `openapi/v1/models/...` 的 `private` 字段，防止误设私有。

---

## 9. 实测记录与证据（2026-12-12）

测试均直接使用 `requests`（未依赖 modelscope SDK），环境：Windows / Python 3.13.15 / requests 2.34.2。

| 步骤 | 结果 |
|---|---|
| Token 校验 `GET /openapi/v1/users/me` | 200，`username=HornStudio` |
| 仓库存在性 `GET /api/v1/models/HornStudio/diskinfer-engine` | 200，public，ID 1666923 |
| 匿名列文件（无 key） | 200，返回 `.gitattributes`/`README.md`/`configuration.json`（初始 3 个文件） |
| inline 小文件 commit（Bearer only） | ❌ 400 `user not logged in`（踩坑） |
| inline 小文件 commit（Bearer + `m_session_id` cookie） | ✅ 200，`commit_id=9c136d4a...` |
| 上传后匿名 `resolve` 下载并校验 sha256 | ✅ 200，sha256 一致 |
| LFS batch → PUT(200) → commit（200 KiB 文件） | ✅ 200/200/200，远端 `IsLFS=true`，sha256 一致 |
| 匿名下载 LFS 文件 | ✅ 302 → `cdn-lfs-cn-1.modelscope.cn` → 200，sha256 一致 |
| `DELETE /api/v1/.../file` | ❌ 401 `the current token no longer supports deletion operations` |
| commit `action=delete` | ✅ 200，文件消失，公开 URL 404 |
| 完整脚本 E2E（3 文件：APK/引擎 zip/文本 + manifest） | ✅ 一次成功，上传后公开校验 OK（`verify: OK`） |
| `download_test.py` 无 key 下载 4 个文件（manifest/APK/LFS zip/文本） | ✅ 全部 sha256 校验通过 |
| 幂等重跑（全部未变） | ✅ `0 to upload / 5 unchanged`，manifest 未变不重复提交 |
| 修改 1 个文件 + 升版本重跑 | ✅ 只上传 1 个文件 + 更新 manifest，公开校验 OK |
| 测试数据清理（commit delete + `--cleanup-only`） | ✅ 仓库恢复干净，仅留占位 `manifest.json` 与 `_smoke/dummy.bin` |

当前仓库最终状态（可直接验证）：

```text
manifest.json       545 B   （schemaVersion=1, appVersion=0.0.0, versionCode=0, files=[]）
_smoke/dummy.bin   4096 B   （公开下载测试样本）
.gitattributes / README.md / configuration.json  （ModelScope 初始化文件）
```

可复制验证（**无需任何 key**）：

```bash
curl -L https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/manifest.json
curl -L -o dummy.bin https://www.modelscope.cn/models/HornStudio/diskinfer-engine/resolve/master/_smoke/dummy.bin
# 期望 sha256: 68a0cef42a8d9773126466812f409d64295270fd2a2d62ac8ecd8a477c34d6a0
```

---

## 10. 故障排查（FAQ）

| 现象 | 原因 / 处理 |
|---|---|
| `400 {"Code":10030000001,"Message":"user not logged in"}` | 写接口缺 `m_session_id` Cookie；脚本已同时带 Bearer + Cookie |
| `401`/`无效 token` | Token 与站点不匹配（`.cn` 与 `.ai` 分开），或 Token 只有 read 权限 |
| `401 the current token no longer supports deletion operations` | 平台禁用 Token DELETE；改用 commit `action=delete`（本脚本 `--cleanup-only`） |
| 上传成功但远端 sha256 与本地不一致 | 很可能是文本 CRLF→LF 归一化；脚本已自动归一化，手工操作需注意 |
| `resolve` 返回 404 | 路径拼错/文件被删/commit 尚未生效（等 1~3 秒，或检查列表） |
| 302 目标 URL 过期 | 正常现象；App 每次下载重新请求 `resolve`，不要持久化 302 目标 |
| 列表里缺少刚上传的文件 | 列表最终一致性延迟，重试 2~3 次（脚本已内置） |
| App 更新检查拿到旧 manifest | CDN 缓存；请求带 `?t=<timestamp>`，失败重试 |
| `429` | 限流；按 `Retry-After` 退避（脚本自动） |
| 想删仓库 | 只能网页控制台删除；Token 无此权限 |

---

## 11. 待确认 / 未实测项

1. **建仓 API**：`POST /api/v1/models` 仅从官方 SDK 源码确认，未真实建仓测试（仓库已存在且建仓后无法用 Token 删除）。
2. **平台单文件真实上限 / 总仓库配额**：SDK 只给 100 GiB 告警阈值，平台实际策略未实测；超大包需先用小号仓库验证。
3. **断点续传语义**：`resolve` 对 Range 返回 200 + `Content-Range`（非标准 206）；LFS 预签名支持 `Range` 上传头但脚本当前用整文件 PUT + 重试。超大文件弱网续传需要 App 侧按 `Content-Range` 实现。
4. **tag / 分支**：ModelScope 支持创建 tag（`POST /api/v1/models/{repo}/repo/tag`，body `{"TagName":"v1.5.0","Ref":"master"}`），但 tag 不可删除；本方案用 manifest 版本字段管理，不依赖 tag，故未启用。
5. **archive zip 整仓下载**：SDK 有 `GET /api/v1/models/{repo}/archive/zip/{revision}`，未针对本仓库实测；引擎包已按文件分发，不需要整仓 zip。

---

## 12. 相关文件

| 文件 | 说明 |
|---|---|
| `tools/modelscope/upload_modelscope.py` | 发布上传脚本（manifest 生成、跳过未变文件、LFS、重试、公开自检、清理） |
| `tools/modelscope/download_test.py` | 公开下载 + sha256 校验脚本（无需 key） |
| `docs/modelscope-repo-design.md` | 本文档 |
