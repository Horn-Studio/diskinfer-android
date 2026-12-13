# Diskinfer · WinUI 3 前端脚手架

最小可编译、可运行的 WinUI 3（Windows App SDK）桌面应用骨架：unpackaged、x64、Release。
后续在此工程内接入「Python 后端子进程 + HTTP 调用」。

## 1. 已验证环境

| 项 | 值 |
|---|---|
| 操作系统 | Windows 11 Build 26100 (x64) |
| .NET SDK | **8.0.428**，用户级安装在 `C:\Users\Horn.Studio\.dotnet` |
| dotnet 可执行文件（绝对路径） | `C:\Users\Horn.Studio\.dotnet\dotnet.exe` |
| Microsoft.WindowsAppSDK | **1.7.260224002**（1.7 stable servicing，支持 .NET 8） |
| Microsoft.Windows.SDK.BuildTools | **10.0.26100.7705** |
| 传递依赖（锁定后自动还原） | Microsoft.Windows.SDK.BuildTools.MSIX 1.7.20250829.1、Microsoft.Web.WebView2 1.0.2903.40 |

构建**不需要** Visual Studio / VS workload / 系统 Windows SDK：`dotnet build` 会自动用 NuGet 里的
`Microsoft.Windows.SDK.BuildTools` / `...BuildTools.MSIX` 工具链（见第 4 节说明）。

## 2. 构建 / 运行

```powershell
# 构建（在 F:\Diskinfer\windows-app\winui 目录下）
$dotnet = "$env:USERPROFILE\.dotnet\dotnet.exe"
& $dotnet build -c Release

# 运行
& "F:\Diskinfer\windows-app\winui\bin\x64\Release\net8.0-windows10.0.19041.0\win-x64\Diskinfer.exe"
```

实测结果：

- `dotnet build -c Release` → 退出码 **0**，0 警告 0 错误（clean build 约 7.6 秒）。
- 产物目录 `bin\x64\Release\net8.0-windows10.0.19041.0\win-x64\`：
  `Diskinfer.exe`（约 276 KB）+ 约 96 MB 自包含 Windows App SDK 运行时（共 133 个文件，
  含 `Microsoft.UI.Xaml.dll`、`Microsoft.WindowsAppRuntime.dll`、`resources.pri`）。
- 启动后进程存活、窗口标题 `Diskinfer`、XAML 正常渲染（深蓝渐变背景 + 居中标题）。

### 可选：完全自包含发布（目标机没装 .NET 8 运行时）

```powershell
& $dotnet publish -c Release -r win-x64 --self-contained true
# 输出：bin\x64\Release\net8.0-windows10.0.19041.0\win-x64\publish\（约 166 MB，含 coreclr.dll）
```

已实测：退出码 0，publish 目录内 exe 可直接运行。

## 3. 工程结构

```
winui/
├─ Diskinfer.csproj      # TFM/自包含/unpackaged/x64 配置 + NuGet 版本锁定
├─ app.manifest          # PerMonitorV2 DPI 感知
├─ App.xaml / .cs        # Application 入口，OnLaunched 里创建 MainWindow
├─ MainWindow.xaml / .cs # 深蓝渐变 + 居中 “Diskinfer” 文本
└─ README.md
```

## 4. 关键构建配置（踩坑记录）

- `TargetFramework=net8.0-windows10.0.19041.0`、`UseWinUI=true`：WinUI 3。
- `WindowsPackageType=None`：**unpackaged**，直接双击 exe 启动，不需要 MSIX 安装、开发者模式或包身份。
- `WindowsAppSDKSelfContained=true`：Windows App SDK 运行时随输出目录分发，目标机**无需安装
  Windows App Runtime**。
- `EnableMsixTooling=true`：**必须**。`dotnet build`（非 VS）时若为 false，会走 VS 专用的
  `Microsoft.Build.Packaging.Pri.Tasks.dll`，在没有 VS UWP workload 的机器上报
  `MSB4062: ExpandPriContent task could not be loaded`；设为 true 后改用 NuGet 的
  Microsoft.Windows.SDK.BuildTools.MSIX 工具链（微软 Windows App SDK release notes 官方建议）。
  应用仍保持 unpackaged（`WindowsPackageType=None`），构建不会产出 MSIX。
- `Platforms=x64` + `Platform=x64` + `PlatformTarget=x64` + `RuntimeIdentifier=win-x64`：
  保证不带 `-p:Platform=x64` 时也统一输出到 `bin\x64\Release\...\win-x64`。

## 5. NuGet 版本锁定建议

- **Microsoft.WindowsAppSDK 固定 1.7.260224002**：1.7 是当前支持 .NET 8 的 stable servicing 线；
  2.x 需要更新的 .NET，现阶段不升级。
- **Microsoft.Windows.SDK.BuildTools 固定 10.0.26100.7705**：显式 pin，避免只还原传递依赖的最低
  版本（10.0.22621.756）。
- 建议后续在 csproj 加 `<RestorePackagesWithLockFile>true</RestorePackagesWithLockFile>` 并提交
  `packages.lock.json`，保证 CI/其他机器可复现。
- 升级 WinAppSDK 时同步升级 BuildTools 到同一 26100+ 版本线。

## 6. 运行时依赖

- Windows 10 1809+（本机 Windows 11 26100 实测）。
- framework-dependent 构建（当前默认）：需要 **.NET 8 Runtime（Microsoft.NETCore.App 8.0.x）**；
  本机 `C:\Program Files\dotnet\shared\Microsoft.NETCore.App\8.0.14` 满足。
- Windows App Runtime：**不需要**（`WindowsAppSDKSelfContained=true`）。
- VC++ Redistributable：**不需要**。用 dumpbin 检查了 `Microsoft.ui.xaml.dll`、
  `Microsoft.WindowsAppRuntime.dll` 等原生组件，只依赖系统自带 UCRT，未发现 `vcruntime140.dll` /
  `msvcp140.dll` 导入。
- WebView2 Runtime：当前空壳未使用 WebView2，不需要；将来若改用 WebView2 渲染，
  Windows 11 通常内置 Evergreen Runtime（Win10 需单独安装）。

## 7. 接入 Python 后端（下一步）的注意点

- unpackaged 应用没有包身份限制：`System.Diagnostics.Process.Start` 启动 Python 子进程、
  `HttpClient` 调本机 HTTP 均无需特殊声明。
- 建议在 `MainWindow.Closed`（或 App 退出流程）中 kill 后端子进程，避免孤儿进程。
- 日志建议写 `%LOCALAPPDATA%\Diskinfer\logs`。
