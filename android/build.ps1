$ErrorActionPreference = "Stop"
if (-not $env:JAVA_HOME) { throw "Set JAVA_HOME to JDK 17" }
if (-not $env:ANDROID_SDK_ROOT) { throw "Set ANDROID_SDK_ROOT" }
if (-not $env:CAMOVERLAY_KEYSTORE -or -not $env:CAMOVERLAY_KS_PASS) { throw "Set CAMOVERLAY_KEYSTORE and CAMOVERLAY_KS_PASS" }
$javac = "$env:JAVA_HOME\bin\javac.exe"
$sdk = $env:ANDROID_SDK_ROOT
$bt = "$sdk\build-tools\34.0.0"
$keyAlias = if ($env:CAMOVERLAY_KEY_ALIAS) { $env:CAMOVERLAY_KEY_ALIAS } else { "camoverlay-intercom" }
$androidJar = "$sdk\platforms\android-34\android.jar"
$aapt2 = "$bt\aapt2.exe"
$aapt = "$bt\aapt.exe"
$d8 = "$bt\d8.bat"
$zipalign = "$bt\zipalign.exe"
$apksigner = "$bt\apksigner.bat"

Write-Host "build-tools: $bt"
Write-Host "android.jar: $androidJar"

$app = $PSScriptRoot
$out = "$app\build"
if (Test-Path $out) { Remove-Item -Recurse -Force $out }
New-Item -ItemType Directory -Force -Path "$out\classes" | Out-Null
$zxing = $env:CAMOVERLAY_TV_ZXING_JAR
if (-not $zxing) {
    $zxing = "$out\zxing-core-3.3.0.jar"
    Invoke-WebRequest "https://repo.maven.apache.org/maven2/com/google/zxing/core/3.3.0/core-3.3.0.jar" -OutFile $zxing
}
if ((Get-FileHash -Algorithm SHA256 $zxing).Hash -ne "bba7724e02a997cec38213af77133ee8e24b0d5cf5fa7ecbc16a4fa93f11ee0d") {
    throw "Unexpected ZXing Core 3.3.0 SHA-256"
}

# 1. compile java
$src = Get-ChildItem "$app\src" -Recurse -Filter *.java | ForEach-Object { $_.FullName }
& $javac -encoding UTF-8 --release 8 -classpath "$androidJar;$zxing" -d "$out\classes" $src
if ($LASTEXITCODE -ne 0) { throw "javac failed" }
Write-Host "javac OK"

# 2. dex
$classFiles = Get-ChildItem "$out\classes" -Recurse -Filter *.class | ForEach-Object { $_.FullName }
& $d8 --release --min-api 17 --lib $androidJar --output $out $classFiles $zxing
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }
Write-Host "d8 OK -> $out\classes.dex"

# 3a. compile resources (launcher icons + TV banner)
& $aapt2 compile --dir "$app\res" -o "$out\res.flata"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }
Write-Host "aapt2 compile OK"

# 3b. link manifest + resources into base apk
& $aapt2 link -o "$out\base.apk" -I $androidJar "$out\res.flata" --manifest "$app\AndroidManifest.xml" -A "$app\assets" --min-sdk-version 17 --target-sdk-version 30
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }
Write-Host "aapt2 link OK"

# 4. add classes.dex into apk
Copy-Item "$out\classes.dex" "$out\classes.dex.tmp" -Force
Push-Location $out
& $aapt add "base.apk" "classes.dex" | Out-Null
Pop-Location
if ($LASTEXITCODE -ne 0) { throw "aapt add failed" }
Write-Host "aapt add classes.dex OK"

# 5. zipalign
& $zipalign -f 4 "$out\base.apk" "$out\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

# 6. sign (release key; generate your own with keytool, see README)
& $apksigner sign --ks $env:CAMOVERLAY_KEYSTORE --ks-pass env:CAMOVERLAY_KS_PASS --ks-key-alias $keyAlias --min-sdk-version 17 --out "$out\camoverlay.apk" "$out\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }
Write-Host "APK signed -> $out\camoverlay.apk"
& $apksigner verify --print-certs "$out\camoverlay.apk" | Select-Object -First 2
Write-Host ("SIZE: " + (Get-Item "$out\camoverlay.apk").Length + " bytes")
