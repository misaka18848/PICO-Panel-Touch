param([switch]$Pack, [switch]$Clean)

# Build panel_touch: Zygisk injector + in-process payload + adb CLI.
#
#   zygisk/arm64-v8a.so            Zygisk injector (com.picoxr.xrshell only)
#   system/lib64/libpanelhook.so   in-process payload (loaded from /system/lib64)
#   bin/ptctl                      adb control CLI
#
# Nothing here touches a device.
$ErrorActionPreference = 'Stop'

$Root = $PSScriptRoot
$Sdk = $env:ANDROID_SDK_ROOT
if (-not $Sdk) { $Sdk = $env:ANDROID_HOME }
if (-not $Sdk) { $Sdk = Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
if (-not (Test-Path $Sdk)) { throw "Android SDK not found. Set ANDROID_SDK_ROOT or ANDROID_HOME." }

$Ndk = Join-Path $Sdk 'ndk\26.1.10909125'
if (-not (Test-Path $Ndk)) { $Ndk = Join-Path $Sdk 'ndk\28.0.13004108' }
$CmakeCandidates = @(
    (Join-Path $Sdk 'cmake\3.22.1\bin\cmake.exe'),
    (Join-Path $Sdk 'cmake\3.31.6\bin\cmake.exe')
)
$Cmake = $CmakeCandidates | Where-Object { Test-Path $_ } | Select-Object -First 1
$Ninja = if ($Cmake) { Join-Path (Split-Path $Cmake) 'ninja.exe' } else { $null }
if (-not $Cmake) { throw "cmake not found under $Sdk\cmake" }
$Toolchain = Join-Path $Ndk 'build\cmake\android.toolchain.cmake'
foreach ($p in @($Ndk, $Cmake, $Ninja, $Toolchain)) {
    if (-not (Test-Path $p)) { throw "missing tool: $p" }
}

function Build-CMake([string]$src, [string]$build, [string]$abi = 'arm64-v8a', [string]$outName = '') {
    if ($Clean -and (Test-Path $build)) { Remove-Item -Recurse -Force $build }
    $extra = @()
    if ($outName -ne '') { $extra += "-DZYGISK_OUTPUT_NAME=$outName" }
    & $Cmake -S $src -B $build -G Ninja "-DCMAKE_MAKE_PROGRAM=$Ninja" `
        "-DCMAKE_TOOLCHAIN_FILE=$Toolchain" "-DANDROID_ABI=$abi" `
        -DANDROID_PLATFORM=android-29 -DCMAKE_BUILD_TYPE=Release @extra | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "cmake configure failed: $src" }
    & $Cmake --build $build
    if ($LASTEXITCODE -ne 0) { throw "cmake build failed: $src" }
}

Write-Host '== 1/4 zygisk injector (arm64) =='
Build-CMake (Join-Path $Root 'jni') (Join-Path $Root 'jni/build-arm64') 'arm64-v8a' 'arm64-v8a'
New-Item -ItemType Directory -Force -Path (Join-Path $Root 'zygisk') | Out-Null
Copy-Item (Join-Path $Root 'jni/build-arm64/arm64-v8a.so') (Join-Path $Root 'zygisk/arm64-v8a.so') -Force

Write-Host '== 2/4 payload (arm64) =='
Build-CMake (Join-Path $Root 'payload') (Join-Path $Root 'payload/build-arm64') 'arm64-v8a'
New-Item -ItemType Directory -Force -Path (Join-Path $Root 'system/lib64') | Out-Null
Copy-Item (Join-Path $Root 'payload/build-arm64/libpanelhook.so') (Join-Path $Root 'system/lib64/libpanelhook.so') -Force

Write-Host '== 3/4 ptctl (arm64) =='
$cc = Join-Path $Ndk 'toolchains/llvm/prebuilt/windows-x86_64/bin/clang.exe'
New-Item -ItemType Directory -Force -Path (Join-Path $Root 'bin') | Out-Null
& $cc --target=aarch64-linux-android29 -O2 -fPIE -pie -Wall -Wextra `
    -o (Join-Path $Root 'bin/ptctl') (Join-Path $Root 'tools/ptctl.c') -llog
if ($LASTEXITCODE -ne 0) { throw 'ptctl build failed' }

Write-Host '== 4/4 symbols check =='
$ndkDump = Join-Path $Ndk 'toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-nm.exe'
& $ndkDump -D --defined-only (Join-Path $Root 'payload/build-arm64/libpanelhook.so') |
    Select-String -Pattern 'panelhook_main' | ForEach-Object { "   " + $_.Line.Trim() }

Get-ChildItem (Join-Path $Root 'zygisk'), (Join-Path $Root 'system/lib64'), (Join-Path $Root 'bin') |
    ForEach-Object { "   {0,-28} {1,8} bytes" -f $_.Name, $_.Length }

if (-not $Pack) { return }

Write-Host '== zip =='
$Dist = Join-Path $Root 'dist'
New-Item -ItemType Directory -Force -Path $Dist | Out-Null
$Zip = Join-Path $Dist 'panel_touch_v0.1.0.zip'
$Zip = [IO.Path]::GetFullPath($Zip)
if (Test-Path $Zip) { Remove-Item $Zip -Force }
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$fs = [IO.File]::Open($Zip, 'Create')
$ar = New-Object IO.Compression.ZipArchive($fs, [IO.Compression.ZipArchiveMode]::Create)
$files = @(
    'module.prop',
    'post-fs-data.sh',
    'zygisk/arm64-v8a.so',
    'system/lib64/libpanelhook.so',
    'bin/ptctl',
    'bin/pt'
)
foreach ($rel in $files) {
    $src = Join-Path $Root $rel
    if (-not (Test-Path $src)) { throw "missing $rel" }
    [IO.Compression.ZipFileExtensions]::CreateEntryFromFile($ar, $src, $rel, 0) | Out-Null
    Write-Host "   $rel"
}
$ar.Dispose(); $fs.Close()
Write-Host ("packed: {0} ({1} bytes)" -f $Zip, (Get-Item $Zip).Length)
