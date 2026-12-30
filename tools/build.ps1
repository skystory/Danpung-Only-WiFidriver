<#
.SYNOPSIS
  패키지 만들기: (버전 올리기) → 시험 → 빌드 → dist 폴더에 설치 파일 저장

.EXAMPLE
  build.bat                    # 지금 버전으로 빌드
  build.bat -Version 1.2.3     # 버전 파일과 WORKLOG.md 에 새 버전을 적고 빌드
  build.bat -SkipTests         # 시험을 건너뛰고 빌드

.NOTES
  git 과 GitHub 는 건드리지 않는다. 올리기는 release.bat 이 한다.
#>
[CmdletBinding()]
param(
    [string]$Version,
    [switch]$SkipTests
)

. (Join-Path $PSScriptRoot "common.ps1")

$IsWindowsPc = [System.IO.Path]::DirectorySeparatorChar -eq '\'
$MinimumJavaVersion = 17

# ------------------------------------------------------------- 빌드 도구 찾기
function Find-JavaHome {
    $javaHomeCandidates = @($env:JAVA_HOME, "C:\Program Files\Android\Android Studio\jbr") | Where-Object { $_ }
    foreach ($javaHomeCandidate in $javaHomeCandidates) {
        $releaseInfoFile = Join-Path $javaHomeCandidate "release"
        if (-not (Test-Path -LiteralPath $releaseInfoFile)) { continue }
        $majorVersion = Get-FirstMatch (Read-Utf8File $releaseInfoFile) 'JAVA_VERSION="(\d+)'
        if ($majorVersion -and [int]$majorVersion -ge $MinimumJavaVersion) { return $javaHomeCandidate }
    }
    Stop-Script "JDK $MinimumJavaVersion 이상을 찾지 못했습니다. Android Studio 를 설치하거나 환경 변수 JAVA_HOME 을 지정해 주세요"
}

function Find-AndroidSdk {
    $sdkCandidates = @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT)
    if ($env:LOCALAPPDATA) { $sdkCandidates += Join-Path $env:LOCALAPPDATA "Android\Sdk" }
    $sdkDirectory = $sdkCandidates | Where-Object { $_ -and (Test-Path -LiteralPath $_) } | Select-Object -First 1
    if (-not $sdkDirectory) {
        Stop-Script ("Android SDK 를 찾지 못했습니다. Android Studio → Settings → Android SDK 의 경로를 확인한 뒤`n" +
                     "  환경 변수 ANDROID_HOME 에 넣고 다시 실행해 주세요")
    }
    return $sdkDirectory
}

function Find-Python {
    foreach ($pythonCommand in @("py", "python", "python3")) {
        if (-not (Get-Command $pythonCommand -ErrorAction SilentlyContinue)) { continue }
        # 윈도우의 python 은 설치 전에는 스토어를 여는 빈 껍데기일 수 있어 실제로 실행해 본다
        $pythonMajor = & $pythonCommand -c "import sys; print(sys.version_info[0])" 2>$null
        if ($LASTEXITCODE -eq 0 -and "$pythonMajor".Trim() -eq "3") { return $pythonCommand }
    }
    Stop-Script "Python 3 이 필요합니다. 설치한 뒤 창을 새로 열어 주세요: winget install Python.Python.3.13"
}

# 한글 경로에서는 안드로이드 빌드 도구가 실패하므로, 빌드하는 동안만 빈 드라이브 문자로 연결한다
function Connect-BuildDrive {
    if (-not $IsWindowsPc -or $ProjectDir -notmatch '[^\x00-\x7F]') {
        return [pscustomobject]@{ Path = $ProjectDir; Drive = "" }
    }
    $usedDriveLetters = (Get-PSDrive -PSProvider FileSystem).Name
    $freeDriveLetter = "STUVWXYZMNOPQR".ToCharArray() | ForEach-Object { "$_" } |
        Where-Object { $usedDriveLetters -notcontains $_ } | Select-Object -First 1
    if (-not $freeDriveLetter) { Stop-Script "빌드용으로 연결할 빈 드라이브 문자가 없습니다" }
    & subst "${freeDriveLetter}:" (Split-Path $ProjectDir -Parent) | Out-Null
    if ($LASTEXITCODE -ne 0) { Stop-Script "드라이브 ${freeDriveLetter}: 연결에 실패했습니다" }
    Write-Note "한글 경로라 ${freeDriveLetter}: 로 연결해서 빌드합니다"
    return [pscustomobject]@{ Path = "${freeDriveLetter}:\$(Split-Path $ProjectDir -Leaf)"; Drive = "${freeDriveLetter}:" }
}

# ------------------------------------------------------------- 빌드 방식별 처리
# local.properties 는 PC 마다 다르다. 적힌 SDK 경로가 이 PC 에 없으면 다시 쓴다
function Update-LocalProperties([string]$SdkDirectory) {
    $localPropertiesFile = Join-Path $ProjectDir "local.properties"
    if (Test-Path -LiteralPath $localPropertiesFile) {
        $writtenSdkPath = Get-FirstMatch (Read-Utf8File $localPropertiesFile) '(?m)^\s*sdk\.dir\s*=\s*(.+?)\s*$'
        $writtenSdkPath = $writtenSdkPath -replace '\\\\', '\' -replace '\\:', ':'
        if ($writtenSdkPath -and (Test-Path -LiteralPath $writtenSdkPath)) { return }
    }
    $escapedSdkPath = $SdkDirectory.Replace('\', '\\').Replace(':', '\:')
    Write-Utf8File $localPropertiesFile "sdk.dir=$escapedSdkPath`n"
    Write-Note "local.properties: $SdkDirectory"
}

function Invoke-GradleBuild([string]$BuildDirectory) {
    Update-LocalProperties (Find-AndroidSdk)
    $gradleTasks = @($Project.build.tasks)
    if (-not $SkipTests) { $gradleTasks = @($Project.build.testTasks) + $gradleTasks }
    $gradleWrapper = if ($IsWindowsPc) { "gradlew.bat" } else { "gradlew" }
    Push-Location $BuildDirectory
    try { & (Join-Path $BuildDirectory $gradleWrapper) @gradleTasks | Out-Host } finally { Pop-Location }
    return $LASTEXITCODE
}

function Copy-GradleOutput {
    $releaseFile = @(Get-ReleaseFiles $projectVersion)[0]
    $builtApkFile = Get-ProjectPath $Project.build.output
    if (-not (Test-Path -LiteralPath $builtApkFile)) { Stop-Script "빌드 결과가 없습니다: $($Project.build.output)" }
    New-Item -ItemType Directory -Force -Path (Split-Path $releaseFile.Path -Parent) | Out-Null
    Copy-Item -LiteralPath $builtApkFile -Destination $releaseFile.Path -Force
}

# API 19 이상 가운데 가장 낮은 플랫폼을 쓴다 (헤드유닛이 Android 4.4 = API 19)
function Find-PlatformJar([string]$SdkDirectory) {
    $platformDirectory = Get-ChildItem -Path (Join-Path $SdkDirectory "platforms") -Directory -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -match '^android-(\d+)' -and [int]$Matches[1] -ge 19 -and (Test-Path -LiteralPath (Join-Path $_.FullName "android.jar")) } |
        Sort-Object { [int][regex]::Match($_.Name, '\d+').Value } | Select-Object -First 1
    if (-not $platformDirectory) { Stop-Script "Android SDK 에 플랫폼이 없습니다. Android Studio → SDK Manager 에서 하나 설치해 주세요" }
    return Join-Path $platformDirectory.FullName "android.jar"
}

function Find-BuildTools([string]$SdkDirectory) {
    $aaptName = if ($IsWindowsPc) { "aapt.exe" } else { "aapt" }
    $buildToolsDirectory = Get-ChildItem -Path (Join-Path $SdkDirectory "build-tools") -Directory -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -match '^\d+\.\d+\.\d+$' -and (Test-Path -LiteralPath (Join-Path $_.FullName $aaptName)) } |
        Sort-Object { [version]$_.Name } -Descending | Select-Object -First 1
    if (-not $buildToolsDirectory) { Stop-Script "Android SDK 에 build-tools 가 없습니다. Android Studio → SDK Manager → SDK Tools 에서 설치해 주세요" }
    return $buildToolsDirectory.FullName
}

function Invoke-NemesisBuild([string]$BuildDirectory) {
    $pythonCommand = Find-Python
    # 환경 변수로 지정한 도구가 있으면 그것을 쓴다
    if (-not $env:PLATFORM_JAR -or (-not $env:BUILD_TOOLS -and -not $env:D8_JAR)) {
        $sdkDirectory = Find-AndroidSdk
        if (-not $env:PLATFORM_JAR) { $env:PLATFORM_JAR = Find-PlatformJar $sdkDirectory }
        if (-not $env:BUILD_TOOLS)  { $env:BUILD_TOOLS = Find-BuildTools $sdkDirectory }
    }
    $env:PYTHONUTF8 = "1"
    $buildArguments = @("-B", "tools/build_app.py")
    if ($SkipTests) { $buildArguments += "--skip-tests" }
    Push-Location $BuildDirectory
    try { & $pythonCommand @buildArguments | Out-Host } finally { Pop-Location }
    return $LASTEXITCODE
}

# ------------------------------------------------------------- 실행
Write-Host "$($Project.displayName) 패키지 만들기" -ForegroundColor Green
Assert-CleanupDone

Write-Step "사전 확인"
if ($Version) {
    if ($Version -notmatch $Project.version.format) { Stop-Script "버전 형식이 다릅니다: '$Version' (예: $($Project.version.example))" }
    # 앞선 실행이 버전만 올리고 빌드에서 멈췄으면 같은 버전으로 이어서 진행한다
    if ($Version -ne (Get-ProjectVersion).Name) { Set-ProjectVersion $Version }
    Add-WorklogSection $Version
    Write-Note "WORKLOG.md 의 $Version 칸에 요약과 작업 내용을 적어 주세요"
    if ($Project.build.type -eq "nemesis") { Write-Note "package\NEMESIS.data 의 changelog(64자까지)도 새 버전에 맞게 고쳐 주세요" }
}
$projectVersion = Get-ProjectVersion
Write-Ok "버전 $($projectVersion.Name) (code $($projectVersion.Code))"

# 다른 키로 서명하면 이미 설치된 앱을 업데이트할 수 없으므로 키가 없으면 멈춘다
foreach ($signingKeyFile in @($Project.build.signingKeys | Where-Object { $_ })) {
    if (-not (Test-Path -LiteralPath (Get-ProjectPath $signingKeyFile))) {
        Stop-Script "서명 키가 없습니다: $signingKeyFile`n  다른 키로 만들면 설치된 앱을 업데이트할 수 없습니다. 백업한 키를 이 위치에 넣어 주세요"
    }
}
$env:JAVA_HOME = Find-JavaHome
$env:PATH = (Join-Path $env:JAVA_HOME "bin") + [System.IO.Path]::PathSeparator + $env:PATH
Write-Ok "JDK: $env:JAVA_HOME"

Write-Step $(if ($SkipTests) { "빌드" } else { "시험 · 빌드" })
$buildLocation = Connect-BuildDrive
$buildExitCode = 1
try {
    $buildExitCode = if ($Project.build.type -eq "gradle") { Invoke-GradleBuild $buildLocation.Path } else { Invoke-NemesisBuild $buildLocation.Path }
} finally {
    if ($buildLocation.Drive) { & subst $buildLocation.Drive /D | Out-Null }
}
if ($buildExitCode -ne 0) { Stop-Script "시험 또는 빌드가 실패했습니다. 위 내용을 확인해 주세요" }
if ($Project.build.type -eq "gradle") { Copy-GradleOutput }

foreach ($releaseFile in Get-ReleaseFiles $projectVersion) {
    if (-not (Test-Path -LiteralPath $releaseFile.Path)) { Stop-Script "설치 파일이 만들어지지 않았습니다: dist\$($releaseFile.Name)" }
    # 다시 빌드해 같은 내용이 나와도 '방금 만든 파일' 로 보이게 한다 (release.bat 이 시각을 비교함)
    (Get-Item -LiteralPath $releaseFile.Path).LastWriteTime = Get-Date
    Write-Ok ("dist\{0} ({1:N1} MB)" -f $releaseFile.Name, ((Get-Item -LiteralPath $releaseFile.Path).Length / 1MB))
}
Write-Host "`n패키지를 만들었습니다. GitHub 에 올리려면 release.bat 을 실행하세요" -ForegroundColor Green
exit 0
