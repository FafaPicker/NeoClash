Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$CoreDir = Split-Path -Parent $ScriptDir
$RepoDir = Split-Path -Parent $CoreDir
$OutDir = Join-Path $RepoDir "app\libs"
$OutAar = Join-Path $OutDir "neoclash-core.aar"

$AndroidHome = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "C:\Tools\Android" }
$JavaHome = if ($env:JAVA_HOME) { $env:JAVA_HOME } else { "C:\Tools\Android\jdk\jdk-17.0.20+8" }
$NdkRoot = Join-Path $AndroidHome "ndk"
$NdkDir = Get-ChildItem -Path $NdkRoot -Directory | Sort-Object Name -Descending | Select-Object -First 1 -ExpandProperty FullName
if (-not $NdkDir) {
    throw "No Android NDK found under $NdkRoot"
}

$GoBin = Join-Path (go env GOPATH) "bin"
$env:ANDROID_HOME = $AndroidHome
$env:ANDROID_SDK_ROOT = $AndroidHome
$env:ANDROID_NDK_HOME = $NdkDir
$env:JAVA_HOME = $JavaHome
$env:PATH = "$JavaHome\bin;$GoBin;$env:PATH"

$CpuCount = [Environment]::ProcessorCount
$env:GOMAXPROCS = "$CpuCount"
$env:CGO_ENABLED = "1"
# Android 15/16 devices with 16KB page kernels require 0x4000 ELF LOAD alignment.
$env:CGO_LDFLAGS = "-O2 -s -w -Wl,-z,max-page-size=16384"
Write-Host "Building neoclash-core.aar using GOMAXPROCS=$CpuCount" -ForegroundColor Cyan

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

Push-Location $CoreDir
try {
    & gomobile bind `
        -v `
        -target=android/arm64 `
        -androidapi 34 `
        -tags "with_gvisor,cmfa,no_easytier,no_tailscale,no_zerotier" `
        -trimpath `
        -ldflags="-checklinkname=0 -s -w -buildid=" `
        -javapkg="com.neoclash.go" `
        -o $OutAar `
        ./neoclashcore

    if ($LASTEXITCODE -ne 0) {
        throw "gomobile bind failed with exit code $LASTEXITCODE"
    }
}
finally {
    Pop-Location
}

# Verify 16KB ELF LOAD alignment on the packaged arm64 shared library.
$ReadElf = Join-Path $NdkDir "toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-readelf.exe"
if (-not (Test-Path $ReadElf)) {
    throw "llvm-readelf.exe not found at $ReadElf"
}

$InspectDir = Join-Path $env:TEMP "neoclash-aar-check"
if (Test-Path $InspectDir) { Remove-Item -Recurse -Force $InspectDir }
Add-Type -AssemblyName System.IO.Compression.FileSystem
[System.IO.Compression.ZipFile]::ExtractToDirectory($OutAar, $InspectDir)

try {
    $SoFile = Join-Path $InspectDir "jni\arm64-v8a\libgojni.so"
    if (-not (Test-Path $SoFile)) {
        throw "Expected native library missing from AAR: $SoFile"
    }
    $ProgramHeaders = & $ReadElf -l $SoFile
    $LoadLines = $ProgramHeaders | Select-String "LOAD"
    if (-not $LoadLines) {
        throw "No ELF LOAD segments found in $SoFile"
    }
    foreach ($line in $LoadLines) {
        if ($line.Line -notmatch "0x4000\s*$") {
            throw "ELF LOAD segment is not 16KB-aligned (0x4000): $($line.Line)"
        }
    }
    Write-Host "Build succeeded & 16KB ELF alignment verified: $OutAar" -ForegroundColor Green
}
finally {
    if (Test-Path $InspectDir) { Remove-Item -Recurse -Force $InspectDir }
}
