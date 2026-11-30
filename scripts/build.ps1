param(
    [string[]]$Tasks = @(':core:check', ':app:assembleDebug', ':app:lintDebug'),
    [string]$GradleHome = '',
    [string]$AndroidSdk = '',
    [string]$GradleUserHome = ''
)

$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
if ([string]::IsNullOrWhiteSpace($GradleUserHome)) {
    $GradleUserHome = Join-Path $projectRoot 'analysis\gradle-user-home'
}
$temporaryDirectory = Join-Path $projectRoot 'analysis\tmp'
$androidUserDirectory = Join-Path $projectRoot 'analysis\android-user-home'
@($GradleUserHome, $temporaryDirectory, $androidUserDirectory) | ForEach-Object {
    New-Item -ItemType Directory -Path $_ -Force | Out-Null
}
if ([string]::IsNullOrWhiteSpace($GradleHome)) {
    $gradleCache = Join-Path $env:USERPROFILE '.gradle\wrapper\dists\gradle-9.6.0-bin'
    $cachedDistribution = Get-ChildItem -LiteralPath $gradleCache -Directory -ErrorAction SilentlyContinue |
        ForEach-Object { Join-Path $_.FullName 'gradle-9.6.0' } |
        Where-Object { Test-Path -LiteralPath (Join-Path $_ 'lib\gradle-gradle-cli-main-9.6.0.jar') } |
        Select-Object -First 1
    if (-not $cachedDistribution) { throw '请使用 -GradleHome 指定 Gradle 9.6.0 的安装目录。' }
    $GradleHome = $cachedDistribution
}
$launcher = Join-Path $GradleHome 'lib\gradle-gradle-cli-main-9.6.0.jar'
if (-not (Test-Path -LiteralPath $launcher)) { throw '找不到 Gradle 9.6.0 启动文件。' }
if ([string]::IsNullOrWhiteSpace($AndroidSdk)) {
    $projectSdk = Join-Path $projectRoot 'analysis\android-sdk'
    $AndroidSdk = if (Test-Path -LiteralPath $projectSdk) { $projectSdk }
        elseif ($env:ANDROID_HOME) { $env:ANDROID_HOME }
        elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT }
        else { '' }
}
if ([string]::IsNullOrWhiteSpace($AndroidSdk) -or -not (Test-Path -LiteralPath $AndroidSdk)) {
    throw '请使用 -AndroidSdk 指定包含 Android SDK Platform 37.1 的 SDK 目录。'
}
$javaCommand = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin\java.exe' }
    else { (Get-Command java -ErrorAction Stop).Source }
$previousAndroidHome = $env:ANDROID_HOME
$previousAndroidSdkRoot = $env:ANDROID_SDK_ROOT
$previousGradleUserHome = $env:GRADLE_USER_HOME
$previousAndroidUserHome = $env:ANDROID_USER_HOME
$previousTemp = $env:TEMP
$previousTmp = $env:TMP
Push-Location -LiteralPath $projectRoot
try {
    $env:ANDROID_HOME = $AndroidSdk
    $env:ANDROID_SDK_ROOT = $AndroidSdk
    $env:GRADLE_USER_HOME = $GradleUserHome
    $env:ANDROID_USER_HOME = $androidUserDirectory
    $env:TEMP = $temporaryDirectory
    $env:TMP = $temporaryDirectory
    & $javaCommand -classpath $launcher org.gradle.launcher.GradleMain @Tasks
    if ($LASTEXITCODE -ne 0) { throw "Gradle 执行失败，退出码为 $LASTEXITCODE。" }
} finally {
    $env:ANDROID_HOME = $previousAndroidHome
    $env:ANDROID_SDK_ROOT = $previousAndroidSdkRoot
    $env:GRADLE_USER_HOME = $previousGradleUserHome
    $env:ANDROID_USER_HOME = $previousAndroidUserHome
    $env:TEMP = $previousTemp
    $env:TMP = $previousTmp
    Pop-Location
}
