# 一键构建 BRIS 脚夫端 Android 签名 Release APK，并归档到 BRISStore\artifacts\BrisCourierApp\<version>\
# 用法（在 BrisCourierApp 目录）： powershell -ExecutionPolicy Bypass -File scripts\build-android.ps1
$ErrorActionPreference = 'Stop'

$appRoot = Split-Path -Parent $PSScriptRoot          # ...\BRISStore\BrisCourierApp
$storeRoot = Split-Path -Parent $appRoot             # ...\BRISStore
Set-Location $appRoot

$env:JAVA_HOME = if ($env:JAVA_HOME) { $env:JAVA_HOME } else { 'D:\Android\openjdk\jdk-17.0.8.101-hotspot' }
$env:ANDROID_HOME = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { 'D:\Android\android-sdk' }
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$env:Path = "$env:JAVA_HOME\bin;$env:Path"

$gradleFile = Join-Path $appRoot 'android\app\build.gradle'
$m = Select-String -Path $gradleFile -Pattern 'versionName\s+"([^"]+)"' | Select-Object -First 1
if (-not $m) { throw '无法从 android\app\build.gradle 解析 versionName' }
$version = $m.Matches[0].Groups[1].Value

Write-Host "==> 同步 Capacitor 资源 (android)"
npx cap sync android | Out-Host

Write-Host "==> Gradle assembleRelease (version $version)"
Push-Location (Join-Path $appRoot 'android')
try {
    & .\gradlew.bat assembleRelease --console=plain
    if ($LASTEXITCODE -ne 0) { throw "gradlew 构建失败，退出码 $LASTEXITCODE" }
} finally { Pop-Location }

$apkSrc = Join-Path $appRoot 'android\app\build\outputs\apk\release\app-release.apk'
if (-not (Test-Path $apkSrc)) { throw "未找到构建产物：$apkSrc" }

$outDir = Join-Path $storeRoot "artifacts\BrisCourierApp\$version"
New-Item -ItemType Directory -Force -Path $outDir | Out-Null
$apkOut = Join-Path $outDir "BrisCourier-$version.apk"
Copy-Item -Force $apkSrc $apkOut

$apksigner = Join-Path $env:ANDROID_HOME 'build-tools\34.0.0\apksigner.bat'
if (Test-Path $apksigner) {
    Write-Host '==> 校验 APK 签名'
    $verifyOut = @(& $apksigner verify --print-certs $apkOut 2>&1)
    $verifyCode = $LASTEXITCODE
    $verifyOut | Select-Object -First 4 | ForEach-Object { Write-Host $_ }
    if ($verifyCode -ne 0) { throw "APK 签名校验失败`n$($verifyOut -join "`n")" }
}

$hash = (Get-FileHash -Algorithm SHA256 $apkOut).Hash
Write-Host "==> 产物：$apkOut"
Write-Host "==> 大小：$([math]::Round((Get-Item $apkOut).Length / 1MB, 2)) MB"
Write-Host "==> SHA256：$hash"