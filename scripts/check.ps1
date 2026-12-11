<#
.SYNOPSIS
    Полная проверка «Скачай» одной командой: тесты, ktlint, lint, сборка и, по желанию, запуск на эмуляторе.

.DESCRIPTION
    Без параметров: юнит-тесты, ktlint, Android lint, сравнение снимков экранов и debug-сборка.
    С -Emulator: дополнительно собирает x86_64-сборку (на ней движок скачивания работает и в эмуляторе),
    ставит её на запущенный эмулятор, открывает приложение и проверяет, что оно не упало.
    С -Instrumented: ещё и инструментальные тесты на эмуляторе (как в CI).

    JDK и Android SDK берутся из JAVA_HOME / ANDROID_HOME, а если их нет — из папки .tools рядом с проектом.

.EXAMPLE
    .\scripts\check.ps1
.EXAMPLE
    .\scripts\check.ps1 -Emulator -Instrumented
#>
param(
    [switch]$Emulator,
    [switch]$Instrumented
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

function Find-Tool([string]$current, [string]$pattern) {
    if ($current -and (Test-Path -LiteralPath $current)) { return $current }
    $found = Get-ChildItem -LiteralPath (Join-Path $root '.tools') -Directory -Filter $pattern -ErrorAction SilentlyContinue |
        Sort-Object Name -Descending | Select-Object -First 1
    if ($found) { return $found.FullName }
    return $null
}

$env:JAVA_HOME = Find-Tool $env:JAVA_HOME 'jdk-21*'
if (-not $env:JAVA_HOME) { throw 'Не найден JDK 21: укажите JAVA_HOME или положите JDK в .tools' }
$env:ANDROID_HOME = Find-Tool $env:ANDROID_HOME 'android-sdk'
if (-not $env:ANDROID_HOME) { throw 'Не найден Android SDK: укажите ANDROID_HOME или положите SDK в .tools\android-sdk' }
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$ndk = Join-Path $env:ANDROID_HOME 'ndk\28.2.13676358\source.properties'
if (-not (Test-Path -LiteralPath $ndk)) {
    throw "Нет NDK 28.2.13676358. Установите его: sdkmanager 'ndk;28.2.13676358'"
}

# Windows PowerShell 5.1 считает любую строку в stderr программы ошибкой, а adb и Gradle пишут туда обычный ход работы.
# Поэтому успех внешних программ проверяется только по коду выхода.
function Invoke-Gradle([string[]]$arguments) {
    Write-Host "`n> gradlew $($arguments -join ' ')" -ForegroundColor Cyan
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try { & (Join-Path $root 'gradlew.bat') --no-daemon @arguments } finally { $ErrorActionPreference = $previous }
    if ($LASTEXITCODE -ne 0) { throw "Gradle завершился с ошибкой ($LASTEXITCODE)" }
}

function Invoke-Adb {
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try { & $script:adb @args 2>&1 | ForEach-Object { "$_" } } finally { $ErrorActionPreference = $previous }
}

$started = Get-Date
Invoke-Gradle @('testDebugUnitTest', 'ktlintCheck', 'lintDebug', 'validateDebugScreenshotTest', 'assembleDebug')

if ($Emulator -or $Instrumented) {
    $script:adb = Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe'
    $device = Invoke-Adb devices | Select-String -Pattern '^(emulator-\d+)\s+device$' | Select-Object -First 1
    if (-not $device) { throw 'Запустите эмулятор x86_64 (Android 8 или новее) и повторите.' }
    $serial = $device.Matches[0].Groups[1].Value
    $env:ANDROID_SERIAL = $serial

    if ($Emulator) {
        Invoke-Gradle @('-PtestX86=true', 'assembleDebug')
        $apk = Join-Path $root 'app\build\outputs\apk\debug\app-debug.apk'
        Write-Host "`n> Установка на $serial" -ForegroundColor Cyan
        $installed = (Invoke-Adb install -r $apk) -join "`n"
        if ($installed -match 'INSTALL_FAILED_UPDATE_INCOMPATIBLE') {
            # На эмуляторе стоит сборка с другой подписью: её приходится удалить (вместе с данными эмулятора).
            Write-Host 'На эмуляторе сборка с другой подписью — удаляю её и ставлю заново.' -ForegroundColor Yellow
            Invoke-Adb uninstall ru.skachay.app | Out-Null
            $installed = (Invoke-Adb install $apk) -join "`n"
        }
        if ($installed -notmatch 'Success') { throw "Не удалось установить APK на эмулятор:`n$installed" }
        Invoke-Adb logcat -c
        Invoke-Adb shell am start -W -n ru.skachay.app/.MainActivity | Out-Host
        Start-Sleep -Seconds 5
        $appPid = "$(Invoke-Adb shell pidof ru.skachay.app)".Trim()
        $crash = Invoke-Adb logcat -d -b crash
        $folder = Join-Path $root 'app\build\check'
        New-Item -ItemType Directory -Force -Path $folder | Out-Null
        Invoke-Adb shell screencap -p /sdcard/skachay-check.png
        Invoke-Adb pull /sdcard/skachay-check.png (Join-Path $folder 'start.png') | Out-Null
        if (-not $appPid -or ($crash -match 'ru\.skachay\.app')) {
            $crash | Out-Host
            throw 'Приложение упало при запуске'
        }
        Write-Host "Приложение запущено (pid $appPid). Снимок экрана: app\build\check\start.png" -ForegroundColor Green
    }

    if ($Instrumented) {
        $classes = @(
            'ru.skachay.app.queue.DownloadQueueDatabaseTest',
            'ru.skachay.app.download.DownloadNotificationCountInstrumentedTest',
            'ru.skachay.app.DownloadQueueScrollStabilityTest',
            'ru.skachay.app.download.DownloadRuntimeInstrumentedTest',
            'ru.skachay.app.ScreenStateSurvivesRecreationTest',
            'ru.skachay.app.download.EngineFileInstrumentedTest'
        ) -join ','
        Invoke-Gradle @('connectedDebugAndroidTest', '-PtestX86=true', "-Pandroid.testInstrumentationRunnerArguments.class=$classes")
    }
}

$minutes = [math]::Round(((Get-Date) - $started).TotalMinutes, 1)
Write-Host "`nВсе проверки пройдены за $minutes мин." -ForegroundColor Green
