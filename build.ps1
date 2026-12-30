$ErrorActionPreference = "Stop"
$root = $PSScriptRoot

# 工具链定位：优先环境变量，其次兼容本地 C:\work\carinstaller 布局
$tools = $env:CARLINK_TOOLS
if (-not $tools -and (Test-Path "C:\work\carinstaller")) { $tools = "C:\work\carinstaller" }
if (-not $tools -and $env:ANDROID_HOME) { $tools = $env:ANDROID_HOME }

$jdk = $env:JAVA_HOME
if (-not $jdk -or -not (Test-Path (Join-Path $jdk "bin\javac.exe"))) {
    $jd = Get-ChildItem "$tools\jdk-*" -Directory -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($jd) { $jdk = $jd.FullName }
}
if (-not $jdk -or -not (Test-Path (Join-Path $jdk "bin\javac.exe"))) { throw "未找到 JDK，请设置 JAVA_HOME" }

$bt = $env:ANDROID_BUILD_TOOLS
if (-not $bt -or -not (Test-Path (Join-Path $bt "aapt2.exe"))) {
    $cands = @("$tools\android-14", "$tools\build-tools\34.0.0", "$tools\build-tools\33.0.2")
    $bt = $cands | Where-Object { Test-Path (Join-Path $_ "aapt2.exe") } | Select-Object -First 1
}
if (-not $bt) { throw "未找到 Android build-tools（需要 aapt2/d8/zipalign/apksigner），请设置 ANDROID_BUILD_TOOLS" }

$jar = $env:ANDROID_JAR
if (-not $jar -or -not (Test-Path $jar)) {
    $cands = @("$tools\android-13\android.jar", "$tools\platforms\android-33\android.jar")
    $jar = $cands | Where-Object { Test-Path $_ } | Select-Object -First 1
}
if (-not $jar) { throw "未找到 android.jar（android-33），请设置 ANDROID_JAR" }

$env:JAVA_HOME = $jdk
$env:PATH = "$jdk\bin;$env:PATH"

Remove-Item "$root\classes","$root\dex" -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path "$root\classes","$root\dex" | Out-Null

Write-Host "== 1. javac =="
# HiddenApiBypass 需要 sun.misc.Unsafe / VMRuntime，单独用 -source/-target 8 编译（stub 只参与编译，不打进 APK）
$stubOut = "$root\stub_classes"
Remove-Item $stubOut -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path $stubOut | Out-Null
& "$jdk\bin\javac.exe" -encoding UTF-8 -nowarn -d $stubOut "$root\stubs\dalvik\system\VMRuntime.java"
if ($LASTEXITCODE -ne 0) { throw "javac stub failed" }
$hidden = Get-ChildItem "$root\src\org" -Filter *.java -Recurse | ForEach-Object { $_.FullName }
& "$jdk\bin\javac.exe" -encoding UTF-8 -source 8 -target 8 -nowarn -classpath "$jar;$stubOut" -d "$root\classes" $hidden
if ($LASTEXITCODE -ne 0) { throw "javac hiddenapibypass failed" }
$srcs = Get-ChildItem "$root\src" -Filter *.java -Recurse | Where-Object { $_.FullName -notlike "*\src\org\*" } | ForEach-Object { $_.FullName }
& "$jdk\bin\javac.exe" -encoding UTF-8 --release 8 -classpath "$jar;$root\classes" -d "$root\classes" $srcs
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

Write-Host "== 2. d8 =="
$clsJar = "$root\classes.jar"
Remove-Item $clsJar -Force -ErrorAction SilentlyContinue
& "$jdk\bin\jar.exe" cf $clsJar -C "$root\classes" .
if ($LASTEXITCODE -ne 0) { throw "jar failed" }
& "$bt\d8.bat" --release --min-api 26 --lib $jar --output "$root\dex" $clsJar
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

Write-Host "== 3. aapt2 =="
Remove-Item "$root\unsigned.apk","$root\res.zip" -Force -ErrorAction SilentlyContinue
& "$bt\aapt2.exe" compile --dir "$root\res" -o "$root\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }
& "$bt\aapt2.exe" link -o "$root\unsigned.apk" -I $jar --manifest "$root\AndroidManifest.xml" -A "$root\assets" --min-sdk-version 26 --target-sdk-version 33 "$root\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

Write-Host "== 4. add dex =="
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$root\unsigned.apk", "Update")
$dex = "$root\dex\classes.dex"
$entry = $zip.CreateEntry("classes.dex", [System.IO.Compression.CompressionLevel]::Optimal)
$in = [System.IO.File]::OpenRead($dex)
$out = $entry.Open()
$in.CopyTo($out)
$out.Dispose(); $in.Dispose()

Write-Host "== 4a. add native libs (libspake2.so) =="
foreach ($abi in @("arm64-v8a", "armeabi-v7a")) {
    $so = "$root\libs\$abi\libspake2.so"
    if (-not (Test-Path $so)) { throw "missing $so" }
    $nEntry = $zip.CreateEntry("lib/$abi/libspake2.so", [System.IO.Compression.CompressionLevel]::Optimal)
    $ni = [System.IO.File]::OpenRead($so)
    $no = $nEntry.Open()
    $ni.CopyTo($no)
    $no.Dispose(); $ni.Dispose()
}
$zip.Dispose()

Write-Host "== 4b. normalize asset paths =="
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$root\unsigned.apk", "Update")
$bad = @($zip.Entries | Where-Object { $_.FullName.Contains('\') } | ForEach-Object { $_.FullName })
foreach ($bn in $bad) {
    $e = $zip.GetEntry($bn)
    $ms = New-Object System.IO.MemoryStream
    $es = $e.Open(); $es.CopyTo($ms); $es.Close()
    $e.Delete()
    $ne = $zip.CreateEntry($bn.Replace('\', '/'), [System.IO.Compression.CompressionLevel]::Optimal)
    $os2 = $ne.Open(); $ms.Position = 0; $ms.CopyTo($os2); $os2.Close(); $ms.Close()
}
$zip.Dispose()

Write-Host "== 5. zipalign =="
Remove-Item "$root\aligned.apk" -Force -ErrorAction SilentlyContinue
& "$bt\zipalign.exe" -f -p 4 "$root\unsigned.apk" "$root\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

Write-Host "== 6. sign =="
$ks = "$root\ks.jks"
if (-not (Test-Path $ks)) {
    Write-Host "未找到 ks.jks，生成新的本地签名证书（仅用于自用测试；发布请替换为你自己的证书）"
    & "$jdk\bin\keytool.exe" -genkeypair -keystore $ks -alias carlink -keyalg RSA -keysize 2048 -validity 10000 `
        -storepass android -keypass android -dname "CN=CarLink, OU=Android, O=nibajun, C=CN"
    if ($LASTEXITCODE -ne 0) { throw "生成签名证书失败" }
}
$outApk = "$root\carlink-release.apk"
Remove-Item $outApk -Force -ErrorAction SilentlyContinue
& "$bt\apksigner.bat" sign --ks $ks --ks-pass pass:android --key-pass pass:android --out $outApk "$root\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "sign failed" }
Write-Host ("OK: " + $outApk + "  " + [math]::Round((Get-Item $outApk).Length/1KB,1) + "KB")