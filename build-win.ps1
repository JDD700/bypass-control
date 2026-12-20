# Windows manual build pipeline for Bypass Control (mirrors build-manual.sh).
# Uses $env:JAVA_HOME and $env:ANDROID_SDK_ROOT (or $env:ANDROID_HOME), falling
# back to ./tools/jdk and ./tools/android-sdk. Fetches Shizuku 12.2.0 jars from
# Maven Central into ./tools/shizuku/ on first run if missing.
# Pass -Install to install onto a connected device via ADB after building.
param(
    [switch]$Install
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

$root = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $root

# Read versionCode / versionName from app/build.gradle (single source of truth)
$gradle = [System.IO.File]::ReadAllText("$root\app\build.gradle")
$vc = [regex]::Match($gradle, "versionCode\s+(\d+)").Groups[1].Value
$vn = [regex]::Match($gradle, "versionName\s+'([^']+)'").Groups[1].Value
if (-not $vc -or -not $vn) { throw "Could not read versionCode/versionName from app/build.gradle" }

$JDK = if ($env:JAVA_HOME) { $env:JAVA_HOME } else { "$root\tools\jdk" }
$SDK = if ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } elseif ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$root\tools\android-sdk" }
$BT   = "$SDK\build-tools\34.0.0"
$AJAR = "$SDK\platforms\android-34\android.jar"
$ADB  = "$SDK\platform-tools\adb.exe"
if (-not (Test-Path "$JDK\bin\javac.exe")) { throw "JDK not found at $JDK - set JAVA_HOME" }
if (-not (Test-Path $AJAR)) { throw "Android platform 34 not found at $SDK - set ANDROID_SDK_ROOT" }
$env:JAVA_HOME = $JDK
$env:PATH = "$JDK\bin;$env:PATH"

# Fetch Shizuku 12.2.0 libraries from Maven Central if missing
$SZ = "$root\tools\shizuku"
$szJars = @("$SZ\shizuku-api.jar", "$SZ\shizuku-provider.jar", "$SZ\shizuku-aidl.jar")
if (($szJars | Where-Object { -not (Test-Path $_) }).Count -gt 0) {
    Write-Host "Fetching Shizuku 12.2.0 libraries from Maven Central..."
    New-Item -ItemType Directory -Force -Path "$SZ\dl" | Out-Null
    foreach ($art in @("api", "provider", "aidl")) {
        $aar = "$SZ\dl\$art.aar"
        $url = "https://repo1.maven.org/maven2/dev/rikka/shizuku/$art/12.2.0/$art-12.2.0.aar"
        Invoke-WebRequest -Uri $url -OutFile $aar -UseBasicParsing
        $extract = "$SZ\dl\$art-x"
        if (Test-Path $extract) { Remove-Item -Recurse -Force $extract }
        [System.IO.Compression.ZipFile]::ExtractToDirectory($aar, $extract)
        Copy-Item -Force "$extract\classes.jar" "$SZ\shizuku-$art.jar"
    }
}

$build = "$root\build\manual"
if (Test-Path $build) { Remove-Item -Recurse -Force $build }
New-Item -ItemType Directory -Force -Path "$build\classes", "$build\dex", "$build\gen" | Out-Null

if (-not (Test-Path "$root\debug.keystore")) {
    & "$JDK\bin\keytool.exe" -genkeypair -keystore "$root\debug.keystore" -alias androiddebugkey `
      -storepass android -keypass android -keyalg RSA -keysize 2048 -validity 10000 `
      -dname "CN=Android Debug,O=Android,C=US"
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
}

$manifestText = [System.IO.File]::ReadAllText("$root\app\src\main\AndroidManifest.xml")
$manifestOut = $manifestText.Replace(
    '<manifest xmlns:android="http://schemas.android.com/apk/res/android">',
    '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.pooh.passcontrol">'
)
[System.IO.File]::WriteAllText("$build\AndroidManifest.xml", $manifestOut, (New-Object System.Text.UTF8Encoding($false)))

& "$BT\aapt2.exe" compile --dir "$root\app\src\main\res" -o "$build\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

& "$BT\aapt2.exe" link -o "$build\unsigned.apk" -I $AJAR --manifest "$build\AndroidManifest.xml" `
  "$build\res.zip" --java "$build\gen" `
  --min-sdk-version 22 --target-sdk-version 22 --version-code $vc --version-name $vn
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

$cp = (@($AJAR) + $szJars) -join ';'
$javaFiles = @(Get-ChildItem "$root\app\src\main\java\com\pooh\passcontrol\*.java" | Select-Object -ExpandProperty FullName) +
             @(Get-ChildItem "$build\gen" -Recurse -Filter "*.java" | Select-Object -ExpandProperty FullName)
& "$JDK\bin\javac.exe" -encoding UTF-8 -cp $cp -d "$build\classes" @javaFiles
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

& "$JDK\bin\jar.exe" cf "$build\classes.jar" -C "$build\classes" .
if ($LASTEXITCODE -ne 0) { throw "jar failed" }

& "$BT\d8.bat" --release --min-api 22 --lib $AJAR --output "$build\dex" "$build\classes.jar" @szJars
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

$apkZip = [System.IO.Compression.ZipFile]::Open("$build\unsigned.apk", [System.IO.Compression.ZipArchiveMode]::Update)
try {
    $existing = $apkZip.GetEntry("classes.dex")
    if ($existing) { $existing.Delete() }
    [void][System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($apkZip, "$build\dex\classes.dex", "classes.dex", [System.IO.Compression.CompressionLevel]::Optimal)
} finally {
    $apkZip.Dispose()
}

& "$BT\zipalign.exe" -f -p 4 "$build\unsigned.apk" "$build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

$outApk = "$root\BypassControl-v$vn.apk"
& "$BT\apksigner.bat" sign --ks "$root\debug.keystore" --ks-pass pass:android --ks-key-alias androiddebugkey `
  --key-pass pass:android --out $outApk "$build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed" }

& "$BT\apksigner.bat" verify $outApk
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }

$hash = (Get-FileHash $outApk -Algorithm SHA256).Hash.ToLower()
Write-Host "Built: $outApk (vc$vc, SHA-256 $hash)"

if ($Install) {
    & $ADB start-server
    Start-Sleep -Seconds 2
    & $ADB install -r --bypass-low-target-sdk-block $outApk
    if ($LASTEXITCODE -ne 0) { throw "adb install failed" }
}
