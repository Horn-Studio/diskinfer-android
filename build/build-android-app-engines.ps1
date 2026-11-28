#requires -Version 5.1
<#
Build the two engines embedded in the diskinfer Android app.

  pwsh -File build/build-android-app-engines.ps1 -Mode all `
      -UpstreamSource H:\src\llama.cpp -OutputRoot build\out\app-engines

Outputs:
  build/out/app-engines/<abi>/libdiskinfer-engine.so
  build/out/app-engines/<abi>/libllamacpp-engine.so

The diskinfer engine is llama-diskui from src/llama.cpp-fork. The stock engine
is llama-server from a clean upstream checkout. Both are static Android ELF
executables renamed to .so so Android extracts them into nativeLibraryDir.
This script does not create a Termux/TUI release zip.
#>
param(
    [ValidateSet('diskinfer','llamacpp','all')]
    [string]$Mode = 'all',
    [string[]]$Abi = @('arm64-v8a','armeabi-v7a','x86_64'),
    [string]$Ndk = $(if ($env:ANDROID_NDK_HOME) { $env:ANDROID_NDK_HOME } elseif (Test-Path 'C:\dev\android-ndk-r27c') { 'C:\dev\android-ndk-r27c' } else { '' }),
    [string]$UpstreamSource = '',
    [string]$ForkSource = '',
    [string]$OutputRoot = '',
    [int]$Jobs = 0,
    [switch]$Clean
)

$ErrorActionPreference = 'Stop'
$Here = Split-Path -Parent $MyInvocation.MyCommand.Path
$Root = Split-Path -Parent $Here
if (-not $ForkSource) { $ForkSource = Join-Path $Root 'src/llama.cpp-fork' }
if (-not $OutputRoot) { $OutputRoot = Join-Path $Root 'build/out/app-engines' }
$Abi = @($Abi | ForEach-Object { $_ -split ',' } | ForEach-Object { $_.Trim() } | Where-Object { $_ })

if (-not $Ndk -or -not (Test-Path $Ndk)) { throw "Android NDK not found. Pass -Ndk <path> or set ANDROID_NDK_HOME." }
$toolchain = Join-Path $Ndk 'build/cmake/android.toolchain.cmake'
if (-not (Test-Path $toolchain)) { throw "Not an Android NDK: $Ndk" }
$cmake = Get-Command cmake -ErrorAction SilentlyContinue
if (-not $cmake) { throw 'cmake not found in PATH' }
$ninja = Get-Command ninja -ErrorAction SilentlyContinue
if (-not $ninja) {
    $cand = Join-Path $env:LOCALAPPDATA 'Programs/Python/Python313/Scripts/ninja.exe'
    if (Test-Path $cand) { $ninja = Get-Item $cand } else { throw 'ninja not found in PATH' }
}
$strip = Get-ChildItem (Join-Path $Ndk 'toolchains/llvm/prebuilt') -Directory |
    ForEach-Object { Join-Path $_.FullName 'bin/llvm-strip.exe' } |
    Where-Object { Test-Path $_ } | Select-Object -First 1
if ($Jobs -le 0) { $Jobs = [Math]::Max(1, [Environment]::ProcessorCount - 2) }

function Build-One([string]$Kind, [string]$Source, [string]$Target, [string]$OutName, [string]$AbiName) {
    if (-not (Test-Path (Join-Path $Source 'CMakeLists.txt'))) { throw "Source not found for ${Kind}: $Source" }
    switch ($AbiName) {
        'arm64-v8a'   { $cflags = '-D_FILE_OFFSET_BITS=64 -D_LARGEFILE_SOURCE' }
        'x86_64'      { $cflags = '-D_FILE_OFFSET_BITS=64 -D_LARGEFILE_SOURCE' }
        'armeabi-v7a' { $cflags = '-D_FILE_OFFSET_BITS=64 -D_LARGEFILE_SOURCE -mfpu=neon-vfpv4 -mfloat-abi=softfp' }
        default { throw "Unsupported ABI: $AbiName" }
    }
    $build = Join-Path $OutputRoot "build-$Kind-$AbiName"
    if ($Clean -and (Test-Path $build)) { Remove-Item $build -Recurse -Force }
    Write-Host "=== $Kind / $AbiName ===" -ForegroundColor Cyan
    & $cmake.Source -S $Source -B $build -G Ninja `
        "-DCMAKE_MAKE_PROGRAM=$($ninja.Source)" `
        "-DCMAKE_TOOLCHAIN_FILE=$toolchain" `
        "-DANDROID_ABI=$AbiName" `
        '-DANDROID_PLATFORM=android-24' `
        '-DANDROID_STL=c++_static' `
        "-DCMAKE_C_FLAGS=$cflags" `
        "-DCMAKE_CXX_FLAGS=$cflags" `
        '-DCMAKE_EXE_LINKER_FLAGS=-static' `
        '-DBUILD_SHARED_LIBS=OFF' `
        '-DCMAKE_BUILD_TYPE=Release' `
        '-DLLAMA_BUILD_TESTS=OFF' `
        '-DLLAMA_BUILD_EXAMPLES=ON' `
        '-DLLAMA_BUILD_SERVER=ON' `
        '-DLLAMA_BUILD_UI=OFF' `
        '-DLLAMA_USE_PREBUILT_UI=OFF' `
        '-DLLAMA_CURL=OFF' `
        '-DLLAMA_OPENSSL=OFF' `
        '-DGGML_OPENMP=OFF' `
        '-DGGML_NATIVE=OFF' `
        '-DGGML_LLAMAFILE=OFF'
    if ($LASTEXITCODE -ne 0) { throw "CMake configure failed: $Kind / $AbiName" }
    & $cmake.Source --build $build --target $Target -- -j $Jobs
    if ($LASTEXITCODE -ne 0) { throw "Build failed: $Kind / $AbiName" }
    $bin = Join-Path $build "bin/$Target"
    if (-not (Test-Path $bin)) { $bin = Join-Path $build "bin/$Target.exe" }
    if (-not (Test-Path $bin)) { throw "Missing build output: $bin" }
    $outDir = Join-Path $OutputRoot $AbiName
    New-Item -ItemType Directory -Force $outDir | Out-Null
    $dst = Join-Path $outDir $OutName
    Copy-Item $bin $dst -Force
    if ($strip) { & $strip --strip-all $dst | Out-Null }
    Write-Host ("  {0,-28} {1,8} MB" -f $OutName, ((Get-Item $dst).Length / 1MB))
}

if ($Mode -in @('diskinfer','all')) {
    foreach ($a in $Abi) { Build-One 'diskinfer' $ForkSource 'llama-diskui' 'libdiskinfer-engine.so' $a }
}
if ($Mode -in @('llamacpp','all')) {
    if (-not $UpstreamSource) { throw 'Pass -UpstreamSource <clean llama.cpp checkout> for the stock engine.' }
    foreach ($a in $Abi) { Build-One 'llamacpp' $UpstreamSource 'llama-server' 'libllamacpp-engine.so' $a }
}
Write-Host "Done: $OutputRoot" -ForegroundColor Green
