$ErrorActionPreference = 'Stop'
$proj = $PSScriptRoot
$Sdk = $env:ANDROID_HOME
if (-not $Sdk) { $Sdk = $env:ANDROID_SDK_ROOT }
if (-not $Sdk) { $Sdk = Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
if (-not (Test-Path $Sdk)) { throw "Android SDK not found. Set ANDROID_HOME or ANDROID_SDK_ROOT." }
$bt = Join-Path $Sdk 'build-tools\33.0.2'
$btNew = Join-Path $Sdk 'build-tools\35.0.0'
$androidJar = Join-Path $Sdk 'platforms\android-33\android.jar'
$apiJar = Join-Path $proj 'libs\api-82.jar'
$ks = Join-Path $env:USERPROFILE '.android\debug.keystore'
foreach ($p in @($bt, $btNew, $androidJar, $apiJar)) {
    if (-not (Test-Path $p)) { throw "missing $p" }
}
if (-not (Test-Path $ks)) {
    New-Item -ItemType Directory -Force (Split-Path $ks) | Out-Null
    & keytool -genkeypair -keystore $ks -storepass android -keypass android `
        -alias androiddebugkey -dname "CN=Android Debug,O=Android,C=US" `
        -keyalg RSA -keysize 2048 -validity 10000 | Out-Null
}
$ErrorActionPreference = 'Continue'

$gen = Join-Path $proj 'gen'
$classes = Join-Path $proj 'classes'
$dex = Join-Path $proj 'dex'
foreach ($d in @($gen, $classes, $dex)) {
    if (Test-Path $d) { Remove-Item -Recurse -Force $d }
    New-Item -ItemType Directory -Force $d | Out-Null
}

& (Join-Path $bt 'aapt.exe') package -f -m -J $gen -M (Join-Path $proj 'AndroidManifest.xml') -S (Join-Path $proj 'res') -I $androidJar
if ($LASTEXITCODE -ne 0) { throw 'aapt gen failed' }

$javaFiles = @(Get-ChildItem (Join-Path $proj 'src') -Recurse -Filter *.java | ForEach-Object { $_.FullName })
& javac -nowarn -encoding UTF-8 -source 8 -target 8 -bootclasspath $androidJar -cp $apiJar -d $classes @javaFiles
if ($LASTEXITCODE -ne 0) { throw 'javac failed' }

$classFiles = @(Get-ChildItem $classes -Recurse -Filter *.class | ForEach-Object { $_.FullName })
& java -cp (Join-Path $btNew 'lib\d8.jar') com.android.tools.r8.D8 --min-api 29 --lib $androidJar --output $dex @classFiles
if ($LASTEXITCODE -ne 0) { throw 'd8 failed' }

$unaligned = Join-Path $proj 'app.unaligned.apk'
if (Test-Path $unaligned) { Remove-Item $unaligned -Force }
& (Join-Path $bt 'aapt.exe') package -f -M (Join-Path $proj 'AndroidManifest.xml') -S (Join-Path $proj 'res') -A (Join-Path $proj 'assets') -I $androidJar -F $unaligned
if ($LASTEXITCODE -ne 0) { throw 'aapt package failed' }
Push-Location $dex
& (Join-Path $bt 'aapt.exe') add $unaligned classes.dex
Pop-Location
if ($LASTEXITCODE -ne 0) { throw 'aapt add failed' }

$aligned = Join-Path $proj 'app.apk'
& (Join-Path $bt 'zipalign.exe') -f 4 $unaligned $aligned
if ($LASTEXITCODE -ne 0) { throw 'zipalign failed' }
$signed = Join-Path $proj 'PanelTouch.apk'
if (Test-Path $signed) { Remove-Item $signed -Force }
& java -jar (Join-Path $btNew 'lib\apksigner.jar') sign --ks $ks --ks-pass pass:android --key-pass pass:android --out $signed $aligned
if ($LASTEXITCODE -ne 0) { throw 'apksigner failed' }
Get-Item $signed | Select-Object FullName, Length
