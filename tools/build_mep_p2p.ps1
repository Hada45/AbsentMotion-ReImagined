param(
    [string]$NdkDir = "B:\Android\Sdk\ndk\30.0.16248370"
)
$ErrorActionPreference = "Stop"
$env:PATH = "$env:USERPROFILE\.cargo\bin;$env:PATH"
$ndkBin = Join-Path $NdkDir "toolchains\llvm\prebuilt\windows-x86_64\bin"
$env:CC_aarch64_linux_android = Join-Path $ndkBin "aarch64-linux-android26-clang.cmd"
$env:AR_aarch64_linux_android = Join-Path $ndkBin "llvm-ar.exe"
$env:RANLIB_aarch64_linux_android = Join-Path $ndkBin "llvm-ranlib.exe"

$repoRoot = Split-Path -Parent $PSScriptRoot
Push-Location (Join-Path $repoRoot "native\mep_p2p")
try {
    cargo build --release --target aarch64-linux-android
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    $src = Join-Path (Get-Location) "target\aarch64-linux-android\release\libmep_p2p.so"
    $dstDir = Join-Path $repoRoot "android\src\main\jniLibs\arm64-v8a"
    New-Item -ItemType Directory -Force -Path $dstDir | Out-Null
    Copy-Item -Force $src (Join-Path $dstDir "libmep_p2p.so")
    $info = Get-Item (Join-Path $dstDir "libmep_p2p.so")
    Write-Output ("Built: " + $info.FullName + " (" + [Math]::Round($info.Length / 1MB, 2) + " MB)")
} finally {
    Pop-Location
}
