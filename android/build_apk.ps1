param(
  [string]$SdkRoot = $env:ANDROID_SDK_ROOT,
  [string]$JavaHome = $env:JAVA_HOME,
  [string]$BuildToolsVer = "36.0.0",
  [string]$PlatformVer = "android-35",
  [string]$Keystore = "",
  [string]$OutApk = "C4-QDL-Bridge-v1.0.0.apk"
)

$ErrorActionPreference = "Stop"
if (-not $SdkRoot) { $SdkRoot = Join-Path $env:LOCALAPPDATA "Android\Sdk" }
if (-not (Test-Path $SdkRoot)) { throw "Android SDK not found at $SdkRoot; pass -SdkRoot or set ANDROID_SDK_ROOT" }
$javac = if ($JavaHome) { Join-Path $JavaHome "bin\javac.exe" } else { (Get-Command javac -ErrorAction Stop).Source }
$keytool = if ($JavaHome) { Join-Path $JavaHome "bin\keytool.exe" } else { (Get-Command keytool -ErrorAction Stop).Source }

$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$build = Join-Path $root "build"
$bt = Join-Path $SdkRoot "build-tools\$BuildToolsVer"
$androidJar = Join-Path $SdkRoot "platforms\$PlatformVer\android.jar"
if (-not (Test-Path $androidJar)) { throw "Missing $androidJar; install Android SDK platform $PlatformVer or pass -PlatformVer" }

Remove-Item -Recurse -Force "$build\classes", "$build\dex", "$build\res_flat" -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force "$build\classes", "$build\dex", "$build\res_flat" | Out-Null

Write-Host "1. Compiling resources with aapt2..."
& "$bt\aapt2.exe" compile --dir "$root\res" -o "$build\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

& "$bt\aapt2.exe" link -o "$build\base.apk" -I $androidJar `
  --manifest "$root\AndroidManifest.xml" `
  --min-sdk-version 33 --target-sdk-version 35 `
  --java "$build\gen" `
  "$build\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "2. Compiling Java -> DEX..."
& $javac -encoding UTF-8 -source 11 -target 11 -cp $androidJar -d "$build\classes" `
  "$root\src\com\suburbazine\fastbootfix\GptEditor.java" `
  "$root\src\com\suburbazine\fastbootfix\QdlEngine.java" `
  "$root\src\com\suburbazine\fastbootfix\MainActivity.java"
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

$classFiles = Get-ChildItem -Recurse "$build\classes" -Filter *.class | ForEach-Object { $_.FullName }
& "$bt\d8.bat" --min-api 33 --lib $androidJar --output "$build\dex" @classFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "3. Assembling and aligning APK..."
$pyPack = @"
import zipfile, os, glob
build = r"$build"
with zipfile.ZipFile(os.path.join(build, "base.apk"), "r") as zin, zipfile.ZipFile(os.path.join(build, "unaligned.apk"), "w") as zout:
    for item in zin.infolist():
        zout.writestr(item, zin.read(item.filename))
    for dex in glob.glob(os.path.join(build, "dex", "*.dex")):
        zout.write(dex, os.path.basename(dex), compress_type=zipfile.ZIP_DEFLATED)
"@
$pyPack | python -
if ($LASTEXITCODE -ne 0) { throw "APK assembly failed" }

& "$bt\zipalign.exe" -f 4 "$build\unaligned.apk" "$build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

$ks = if ($Keystore) { $Keystore } else { "$build\debug.keystore" }
if (-not (Test-Path $ks)) {
  & $keytool -genkeypair -v -keystore $ks -storepass android -alias c4qdlbridge -keypass android -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=C4QDLBridge,O=Local,C=US"
  if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
}

$finalApk = Join-Path $build $OutApk
& "$bt\apksigner.bat" sign --ks $ks --ks-pass pass:android --key-pass pass:android --out $finalApk "$build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }

& "$bt\apksigner.bat" verify --print-certs $finalApk
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }

Write-Host ("Built signed APK: {0} ({1:N1} KB)" -f $finalApk, ((Get-Item $finalApk).Length / 1KB))
