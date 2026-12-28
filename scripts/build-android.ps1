# 一键构建 BRIS 脚夫端 Android 签名 Release APK，归档到 BRISStore\artifacts\BrisCourierApp\<version>\
# 构建成功后可自动把 APK + 版本信息发布到 BrisApp 模块（POST <站点>/brisapp/api/release），支持同时发多个站点。
# 用法（在 BrisCourierApp 目录）：
#   powershell -ExecutionPolicy Bypass -File scripts\build-android.ps1
#   powershell -ExecutionPolicy Bypass -File scripts\build-android.ps1 -PublishUrl "https://a.example.com;https://b.example.com" -PublishToken <token>
# 也支持环境变量 BRISAPP_PUBLISH_URL（多个用 ; 分隔）/ BRISAPP_PUBLISH_TOKEN，或 scripts\publish.local.json（已 gitignore，支持 urls 数组）。
# 加 -NoPublish 可只构建归档，不自动发布。
param(
    [string]$PublishUrl = '',
    [string]$PublishToken = '',
    [string]$NotesFile = '',
    [switch]$NoPublish
)

$ErrorActionPreference = 'Stop'

$appRoot = Split-Path -Parent $PSScriptRoot          # ...\BRISStore\BrisCourierApp
$storeRoot = Split-Path -Parent $appRoot             # ...\BRISStore
Set-Location $appRoot

$env:JAVA_HOME = if ($env:JAVA_HOME) { $env:JAVA_HOME } else { 'D:\Android\openjdk\jdk-17.0.8.101-hotspot' }
$env:ANDROID_HOME = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { 'D:\Android\android-sdk' }
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$env:Path = "$env:JAVA_HOME\bin;$env:Path"

$gradleFile = Join-Path $appRoot 'android\app\build.gradle'
$gradleText = Get-Content $gradleFile -Raw -Encoding UTF8
$m = [regex]::Match($gradleText, 'versionName\s+"([^"]+)"')
if (-not $m.Success) { throw '无法从 android\app\build.gradle 解析 versionName' }
$version = $m.Groups[1].Value
$codeMatch = [regex]::Match($gradleText, 'versionCode\s+(\d+)')
$versionCode = if ($codeMatch.Success) { [int]$codeMatch.Groups[1].Value } else { 0 }

Write-Host "==> 同步 Capacitor 资源 (android)"
npx cap sync android | Out-Host

Write-Host "==> Gradle assembleRelease (version $version / code $versionCode)"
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
$sizeBytes = (Get-Item $apkOut).Length
Write-Host "==> 产物：$apkOut"
Write-Host "==> 大小：$([math]::Round($sizeBytes / 1MB, 2)) MB"
Write-Host "==> SHA256：$hash"

# ---------- 自动发布到 BrisApp ----------
if ($NoPublish) {
    Write-Host '==> 已指定 -NoPublish，跳过 BrisApp 自动发布'
    return
}

$localConfig = Join-Path $PSScriptRoot 'publish.local.json'
$rawUrls = @()
if ((-not $PublishUrl -or -not $PublishToken) -and (Test-Path $localConfig)) {
    try {
        $cfg = Get-Content $localConfig -Raw -Encoding UTF8 | ConvertFrom-Json
        if (-not $PublishUrl) {
            if ($cfg.urls) { $rawUrls = @($cfg.urls | ForEach-Object { [string]$_ }) }
            elseif ($cfg.url) { $rawUrls = @([string]$cfg.url) }
        }
        if (-not $PublishToken -and $cfg.token) { $PublishToken = [string]$cfg.token }
    } catch {
        Write-Warning "读取 $localConfig 失败：$($_.Exception.Message)"
    }
}
if ($PublishUrl) { $rawUrls = @($PublishUrl -split '[;,\s]+' | Where-Object { $_ }) }
elseif (-not $rawUrls) { $rawUrls = @(([string]$env:BRISAPP_PUBLISH_URL) -split '[;,\s]+' | Where-Object { $_ }) }
if (-not $PublishToken) { $PublishToken = [string]$env:BRISAPP_PUBLISH_TOKEN }

$publishUrls = @()
foreach ($u in $rawUrls) {
    $u = $u.Trim().TrimEnd('/')
    if (-not $u) { continue }
    if ($u -match '^https?://[^/]+$') { $u = "$u/brisapp/api/release" }
    elseif ($u -match '^https?://[^/]+/brisapp$') { $u = "$u/api/release" }
    if ($publishUrls -notcontains $u) { $publishUrls += $u }
}

if ($publishUrls.Count -eq 0 -or -not $PublishToken) {
    Write-Warning '未配置 BrisApp 发布地址或令牌，已跳过自动发布（APK 已归档）。'
    Write-Warning '配置方式：设置 BRISAPP_PUBLISH_URL / BRISAPP_PUBLISH_TOKEN 环境变量，或创建 scripts\publish.local.json（{"urls":["https://站点/brisapp/api/release"],"token":"..."}）'
    return
}

if (-not $NotesFile) {
    $candidate = Join-Path $appRoot "release-notes\$version.txt"
    if (Test-Path $candidate) { $NotesFile = $candidate }
}

$curlExe = (Get-Command curl.exe -ErrorAction SilentlyContinue).Source
if (-not $curlExe) { throw '自动发布需要 curl.exe，但系统中未找到' }

$releasedAt = Get-Date -Format 'yyyy-MM-dd'
$formArgs = @(
    '-F', 'platform=android',
    '-F', "version=$version",
    '-F', "versionCode=$versionCode",
    '-F', 'minAndroid=5.1',
    '-F', "releasedAt=$releasedAt",
    '-F', "file=@$apkOut;filename=BrisCourier-$version.apk"
)
if ($NotesFile -and (Test-Path $NotesFile)) {
    $formArgs += @('-F', "notes=<$NotesFile")
} else {
    $formArgs += @('-F', 'notes=')
}

$failures = @()
foreach ($targetUrl in $publishUrls) {
    $tmpOut = [IO.Path]::GetTempFileName()
    try {
        $curlArgs = @(
            '-sS', '-o', $tmpOut, '-w', '%{http_code}',
            '--max-time', '240',
            '-X', 'POST', $targetUrl,
            '-H', "Authorization: Bearer $PublishToken"
        ) + $formArgs
        $httpCode = & $curlExe @curlArgs
        $curlExit = $LASTEXITCODE
        $body = if (Test-Path $tmpOut) { Get-Content $tmpOut -Raw -Encoding UTF8 } else { '' }
        if ($curlExit -ne 0 -or ($httpCode -notmatch '^2\d\d$')) {
            $failures += "${targetUrl}：HTTP $httpCode，curl=$curlExit，$body"
            Write-Warning "==> BrisApp 自动发布失败：$targetUrl（HTTP $httpCode）"
            continue
        }
        $resp = $body | ConvertFrom-Json
        if (-not $resp.ok -or [string]$resp.version -ne $version) {
            $failures += "${targetUrl}：返回异常 $body"
            Write-Warning "==> BrisApp 自动发布返回异常：$targetUrl"
            continue
        }
        Write-Host "==> BrisApp 自动发布成功：$targetUrl v$version（versionCode $versionCode）"
        Write-Host "==> 下载地址：$($resp.downloadUrl)"
    } finally {
        Remove-Item -LiteralPath $tmpOut -Force -ErrorAction SilentlyContinue
    }
}
if ($failures.Count -gt 0) {
    throw "BrisApp 自动发布部分失败：`n - $($failures -join "`n - ")"
}