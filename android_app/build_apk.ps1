$ErrorActionPreference = "Stop"

$jdkBin = "C:\Program Files\Java\jdk-23\bin"
$env:JAVA_HOME = "C:\Program Files\Java\jdk-23"
$env:PATH = "$jdkBin;$env:PATH"

$sdk = "C:\Users\sumir\AppData\Local\Android\Sdk"
$bt = "$sdk\build-tools\34.0.0"
$androidJar = "$sdk\platforms\android-34\android.jar"

$appDir = "D:\Projects\fpv_viewer\android_app"
$buildDir = "$appDir\build"
$genDir = "$buildDir\gen"
$clsDir = "$buildDir\classes"
$dexDir = "$buildDir\dex"
$outApk = "D:\Projects\fpv_viewer\drone-detector-v2.0-flyspark.apk"

if (Test-Path $buildDir) { Remove-Item -Recurse -Force $buildDir }
New-Item -ItemType Directory -Force -Path $genDir, $clsDir, $dexDir | Out-Null

Write-Host "[1/6] Compiling resources with aapt2..."
$compiledRes = "$buildDir\res.zip"
& "$bt\aapt2.exe" compile --dir "$appDir\res" -o $compiledRes
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

Write-Host "[2/6] Linking resources & generating R.java..."
$unsignedApk = "$buildDir\unsigned.apk"
& "$bt\aapt2.exe" link `
    -o $unsignedApk `
    -I $androidJar `
    --manifest "$appDir\AndroidManifest.xml" `
    --java $genDir `
    --auto-add-overlay `
    $compiledRes
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "[3/6] Compiling Java sources..."
$sources = @()
$sources += Get-ChildItem -Recurse -Path "$appDir\src" -Filter "*.java" | ForEach-Object { $_.FullName }
$sources += Get-ChildItem -Recurse -Path $genDir -Filter "*.java" | ForEach-Object { $_.FullName }

& "$jdkBin\javac.exe" `
    -encoding UTF-8 `
    -source 8 -target 8 `
    -bootclasspath "$androidJar;$bt\core-lambda-stubs.jar" `
    -cp $androidJar `
    -d $clsDir `
    $sources
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "[4/6] Stripping JDK 23 MethodParameters & converting to classes.dex with d8..."
$toolsDir = "$buildDir\tools"
New-Item -ItemType Directory -Force -Path $toolsDir | Out-Null
& "$jdkBin\javac.exe" -d $toolsDir "$appDir\tools\StripMethodParams.java"
if ($LASTEXITCODE -ne 0) { throw "StripMethodParams compile failed" }
$classFiles = Get-ChildItem -Recurse -Path $clsDir -Filter "*.class" | ForEach-Object { $_.FullName }
& "$jdkBin\java.exe" -cp $toolsDir StripMethodParams $classFiles
if ($LASTEXITCODE -ne 0) { throw "StripMethodParams failed" }
& "$jdkBin\java.exe" -cp "$bt\lib\d8.jar" com.android.tools.r8.D8 `
    --min-api 24 `
    --lib $androidJar `
    --output $dexDir `
    $classFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "[5/6] Packaging classes.dex & zipaligning..."
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open($unsignedApk, [System.IO.Compression.ZipArchiveMode]::Update)
try {
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$dexDir\classes.dex", "classes.dex", [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
} finally {
    $zip.Dispose()
}

$alignedApk = "$buildDir\aligned.apk"
& "$bt\zipalign.exe" -f -p 4 $unsignedApk $alignedApk
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

Write-Host "[6/6] Signing APK..."
$keystore = "$appDir\debug.keystore"
if (-not (Test-Path $keystore)) {
    & "$jdkBin\keytool.exe" -genkeypair `
        -v -keystore $keystore -storepass android -alias androiddebugkey -keypass android `
        -keyalg RSA -keysize 2048 -validity 10000 `
        -dname "CN=Android Debug,O=FPVViewer,C=US"
    if ($LASTEXITCODE -ne 0) { throw "keytool failed" }
}

if (Test-Path $outApk) { Remove-Item -Force $outApk }
& "$jdkBin\java.exe" -jar "$bt\lib\apksigner.jar" sign `
    --ks $keystore --ks-pass pass:android --key-pass pass:android --ks-key-alias androiddebugkey `
    --out $outApk `
    $alignedApk
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }

Write-Host "=== Verifying APK signature ==="
& "$jdkBin\java.exe" -jar "$bt\lib\apksigner.jar" verify --verbose $outApk
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }

$info = Get-Item $outApk
Write-Host ("DONE! Built APK: {0} ({1:N0} bytes)" -f $info.FullName, $info.Length)
