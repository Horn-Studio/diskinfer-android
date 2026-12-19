# Builds the importable "optional backend" zips from the raw payloads.
#
#   pwsh -File tools/optional-backends/make-packages.ps1            # both packages
#   pwsh -File tools/optional-backends/make-packages.ps1 -Only finetune
#
# Output: tools/optional-backends/out/<kind>-<name>-<version>.zip
# The zips contain engine.json + payload and are imported in the app via
# Settings -> 可选引擎 -> 导入可选引擎 (or by sharing the file with the app).

param(
    [ValidateSet('all', 'finetune', 'creation')]
    [string]$Only = 'all',
    [switch]$NoSha256
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

$base = Split-Path -Parent $MyInvocation.MyCommand.Path
$outDir = Join-Path $base 'out'
New-Item -ItemType Directory -Force -Path $outDir | Out-Null

function Get-Sha256([string]$path) {
    $sha = [System.Security.Cryptography.SHA256]::Create()
    try {
        $stream = [System.IO.File]::OpenRead($path)
        try { return ([System.BitConverter]::ToString($sha.ComputeHash($stream)) -replace '-', '').ToLowerInvariant() }
        finally { $stream.Dispose() }
    } finally { $sha.Dispose() }
}

function New-ZipFromDirectory([string]$sourceDir, [string]$zipPath) {
    if (Test-Path $zipPath) { Remove-Item -Force $zipPath }
    [System.IO.Compression.ZipFile]::CreateFromDirectory(
        $sourceDir,
        $zipPath,
        [System.IO.Compression.CompressionLevel]::Optimal,
        $false
    )
}

function Invoke-FinetunePackage {
    $dir = Join-Path $base 'finetune'
    $payload = Join-Path $dir 'payload\qvac-arm64-v1.0.zip'
    if (!(Test-Path $payload)) { throw "finetune payload missing: $payload" }
    $stage = Join-Path $env:TEMP ('diskinfer-finetune-' + [guid]::NewGuid().ToString('N'))
    try {
        New-Item -ItemType Directory -Force -Path $stage | Out-Null
        Expand-Archive -Path $payload -DestinationPath $stage -Force
        $metaPath = Join-Path $stage 'engine.json'
        Copy-Item -Force (Join-Path $dir 'engine.json') $metaPath
        $meta = Get-Content $metaPath -Raw | ConvertFrom-Json
        if (!$NoSha256 -and $meta.entry) {
            $entry = Join-Path $stage $meta.entry
            if (!(Test-Path $entry)) { throw "engine.json entry not found: $($meta.entry)" }
            $meta | Add-Member -NotePropertyName sha256 -NotePropertyValue (Get-Sha256 $entry) -Force
            $meta | ConvertTo-Json | Set-Content -Encoding UTF8 $metaPath
        }
        $slug = ($meta.name -replace '[^\w.-]', '-')
        $target = Join-Path $outDir ("finetune-{0}-{1}.zip" -f $meta.version, 'qvac-arm64')
        New-ZipFromDirectory $stage $target
        Write-Host ("finetune package -> {0} ({1:N1} MiB)" -f $target, ((Get-Item $target).Length / 1MB))
    } finally {
        Remove-Item -Recurse -Force $stage -ErrorAction SilentlyContinue
    }
}

function Invoke-CreationPackage {
    $dir = Join-Path $base 'creation'
    $payloadDir = Join-Path $dir 'payload'
    foreach ($sub in 'runtime_libs', 'dit') {
        if (!(Test-Path (Join-Path $payloadDir $sub))) { throw "creation payload missing: $payloadDir\$sub" }
    }
    $stage = Join-Path $env:TEMP ('diskinfer-creation-' + [guid]::NewGuid().ToString('N'))
    try {
        New-Item -ItemType Directory -Force -Path (Join-Path $stage 'dit'), (Join-Path $stage 'runtime_libs') | Out-Null
        Copy-Item -Force (Join-Path $dir 'engine.json') (Join-Path $stage 'engine.json')
        # QNN runtime + FastRPC skels live in runtime_libs/ (the engine uses it as
        # LD_LIBRARY_PATH / ADSP_LIBRARY_PATH).
        Copy-Item -Force (Join-Path $payloadDir 'runtime_libs\*') (Join-Path $stage 'runtime_libs')
        # Only the DiT library itself goes to dit/ (passed as --lib_dir); its
        # ggml-HTP companions stay next to the QNN runtime, matching the layout
        # CreationStore used to produce from assets.
        Copy-Item -Force (Join-Path $payloadDir 'dit\libdit_engine.so') (Join-Path $stage 'dit\libdit_engine.so')
        Get-ChildItem (Join-Path $payloadDir 'dit') -File | Where-Object { $_.Name -ne 'libdit_engine.so' } | ForEach-Object {
            Copy-Item -Force $_.FullName (Join-Path $stage 'runtime_libs')
        }
        $meta = Get-Content (Join-Path $stage 'engine.json') -Raw | ConvertFrom-Json
        if (!$NoSha256 -and $meta.entry) {
            $entry = Join-Path $stage $meta.entry
            if (!(Test-Path $entry)) { throw "engine.json entry not found: $($meta.entry)" }
            $meta | Add-Member -NotePropertyName sha256 -NotePropertyValue (Get-Sha256 $entry) -Force
            $meta | ConvertTo-Json | Set-Content -Encoding UTF8 (Join-Path $stage 'engine.json')
        }
        $target = Join-Path $outDir ("creation-{0}-localdream-arm64.zip" -f $meta.version)
        New-ZipFromDirectory $stage $target
        Write-Host ("creation package -> {0} ({1:N1} MiB)" -f $target, ((Get-Item $target).Length / 1MB))
    } finally {
        Remove-Item -Recurse -Force $stage -ErrorAction SilentlyContinue
    }
}

if ($Only -eq 'all' -or $Only -eq 'finetune') { Invoke-FinetunePackage }
if ($Only -eq 'all' -or $Only -eq 'creation') { Invoke-CreationPackage }
