<#
  build.ps1 과 release.ps1 이 함께 쓰는 함수.
  이 파일과 build.ps1, release.ps1, build.bat, release.bat 은 5개 프로젝트에서 모두 같다.
  프로젝트마다 다른 값은 tools\project.json 에만 적는다.
#>

# 외부 명령(git·gradle·gh)은 종료 코드로 성공 여부를 판단한다.
# (Windows PowerShell 5.1 은 "Stop" 이면 git 이 stderr 로 쓰는 진행 메시지까지 오류로 보고 멈춤)
$ErrorActionPreference = "Continue"
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

$ProjectDir    = Split-Path $PSScriptRoot -Parent
$WorklogFile   = Join-Path $ProjectDir "WORKLOG.md"
$Utf8WithoutBom = New-Object System.Text.UTF8Encoding($false)

# ------------------------------------------------------------- 화면 출력
function Write-Step([string]$Text)  { Write-Host "`n▶ $Text" -ForegroundColor Cyan }
function Write-Ok([string]$Text)    { Write-Host "  ✔ $Text" -ForegroundColor Green }
function Write-Note([string]$Text)  { Write-Host "  · $Text" -ForegroundColor Gray }
function Write-Warn([string]$Text)  { Write-Host "  ! $Text" -ForegroundColor Yellow }
function Stop-Script([string]$Text) { Write-Host "`n✖ $Text" -ForegroundColor Red; exit 1 }

function Confirm-Yes([string]$Question) {
    $answer = Read-Host "  $Question (Y/N)"
    return ($answer -match '^\s*(y|yes|ㅛ)\s*$')
}

# ------------------------------------------------------------- 파일
function Read-Utf8File([string]$FilePath) {
    return [System.IO.File]::ReadAllText($FilePath, $Utf8WithoutBom)
}

function Write-Utf8File([string]$FilePath, [string]$Text) {
    [System.IO.File]::WriteAllText($FilePath, $Text, $Utf8WithoutBom)
}

# 한글이 깨지지 않도록 커밋 메시지와 릴리스 설명은 임시 파일로 전달한다
function New-TempTextFile([string]$FileTag, [string]$Text) {
    $tempTextFile = Join-Path ([System.IO.Path]::GetTempPath()) "$($Project.name)-$FileTag-$PID.txt"
    Write-Utf8File $tempTextFile $Text
    return $tempTextFile
}

function Get-ProjectPath([string]$RelativePath) {
    return Join-Path $ProjectDir ($RelativePath -replace '/', [System.IO.Path]::DirectorySeparatorChar)
}

# ------------------------------------------------------------- 프로젝트 설정
$ProjectConfigFile = Join-Path $PSScriptRoot "project.json"
if (-not (Test-Path -LiteralPath $ProjectConfigFile)) { Stop-Script "tools\project.json 이 없습니다" }
$Project = Read-Utf8File $ProjectConfigFile | ConvertFrom-Json

# 폴더 정리(cleanup.bat)를 하기 전이면 옛 파일이 섞여 있으므로 빌드·배포를 막는다
function Assert-CleanupDone {
    if (Test-Path -LiteralPath (Join-Path $ProjectDir "cleanup.ps1")) {
        Stop-Script "폴더 정리가 아직 끝나지 않았습니다. 먼저 cleanup.bat 을 실행해 주세요"
    }
}

# ------------------------------------------------------------- 버전
function Get-FirstMatch([string]$Text, [string]$Pattern) {
    if (-not $Pattern) { return "" }
    $patternMatch = [regex]::Match($Text, $Pattern)
    if ($patternMatch.Success) { return $patternMatch.Groups[1].Value.Trim() }
    return ""
}

# 버전이 적힌 파일을 모두 읽고, 서로 다르면 멈춘다
function Get-ProjectVersion {
    $versionNames = @()
    $versionCode = ""
    foreach ($versionFile in $Project.version.files) {
        $versionFilePath = Get-ProjectPath $versionFile.path
        if (-not (Test-Path -LiteralPath $versionFilePath)) { Stop-Script "버전 파일이 없습니다: $($versionFile.path)" }
        $versionFileText = Read-Utf8File $versionFilePath
        $versionName = Get-FirstMatch $versionFileText $versionFile.namePattern
        if ($versionName -notmatch '^\d+(\.\d+)+$') { Stop-Script "$($versionFile.path) 에서 버전을 읽지 못했습니다: '$versionName'" }
        $versionNames += "$versionName ($($versionFile.path))"
        if ($versionFile.codePattern) { $versionCode = Get-FirstMatch $versionFileText $versionFile.codePattern }
    }
    if (@($versionNames | ForEach-Object { ($_ -split ' ')[0] } | Sort-Object -Unique).Count -ne 1) {
        Stop-Script "버전이 서로 다릅니다. 모두 같게 맞춰 주세요:`n  $($versionNames -join "`n  ")"
    }
    return [pscustomobject]@{ Name = ($versionNames[0] -split ' ')[0]; Code = $versionCode }
}

# versionCode 규칙: digits = 1.7.0 → 170, increment = 지금 값 + 1. 안드로이드는 전보다 커야 업데이트하므로 줄어들지 않게 한다
function Get-NextVersionCode([string]$NewVersionName, [string]$CurrentVersionCode) {
    $incrementedCode = [int]$CurrentVersionCode + 1
    if ($Project.version.codeRule -ne "digits") { return $incrementedCode }
    $digitsCode = [int](($NewVersionName -split '\.') -join '')
    return [Math]::Max($digitsCode, $incrementedCode)
}

function Set-ProjectVersion([string]$NewVersionName) {
    $currentVersion = Get-ProjectVersion
    if ([version]$NewVersionName -le [version]$currentVersion.Name) {
        Stop-Script "현재 버전이 $($currentVersion.Name) 입니다. 더 높은 버전을 주세요"
    }
    $newVersionCode = Get-NextVersionCode $NewVersionName $currentVersion.Code
    foreach ($versionFile in $Project.version.files) {
        $versionFilePath = Get-ProjectPath $versionFile.path
        $versionFileText = Read-Utf8File $versionFilePath
        $versionFileText = Set-FirstGroup $versionFileText $versionFile.namePattern $NewVersionName
        if ($versionFile.codePattern) { $versionFileText = Set-FirstGroup $versionFileText $versionFile.codePattern "$newVersionCode" }
        Write-Utf8File $versionFilePath $versionFileText
    }
    Write-Ok "버전 $($currentVersion.Name) (code $($currentVersion.Code)) → $NewVersionName (code $newVersionCode)"
}

function Set-FirstGroup([string]$Text, [string]$Pattern, [string]$NewValue) {
    $valueGroup = [regex]::Match($Text, $Pattern).Groups[1]
    if (-not $valueGroup.Success) { Stop-Script "버전을 바꿀 위치를 찾지 못했습니다: $Pattern" }
    return $Text.Remove($valueGroup.Index, $valueGroup.Length).Insert($valueGroup.Index, $NewValue)
}

# "{version}", "{versionCode}" 를 실제 값으로 바꾼다
function Expand-VersionText([string]$Template, $ProjectVersion) {
    return $Template.Replace("{versionCode}", $ProjectVersion.Code).Replace("{version}", $ProjectVersion.Name)
}

function Get-ReleaseFiles($ProjectVersion) {
    return @($Project.release.files | ForEach-Object {
        $releaseFileName = Expand-VersionText $_.name $ProjectVersion
        $assetName = if ($_.asset) { Expand-VersionText $_.asset $ProjectVersion } else { $releaseFileName }
        [pscustomobject]@{
            Name        = $releaseFileName
            Path        = Join-Path (Join-Path $ProjectDir "dist") $releaseFileName
            AssetName   = $assetName
            Description = $_.description
        }
    })
}

# ------------------------------------------------------------- 작업 메모 (WORKLOG.md)
#   ### 1.7.0 (2026-12-30)
#   요약: 한 줄 요약
#   - [ ] 아직 git 에 반영하지 않은 작업   ("- 내용" 처럼 적어도 같다)
#   - [x] git 에 반영한 작업
#   "(내부)" 로 시작하는 작업은 커밋 메시지에만 넣고 릴리스 설명에는 넣지 않는다.
$WorklogVersionPattern = '^###\s+v?(\d+(?:\.\d+)+)'
$WorklogItemPattern    = '^-\s+(?:\[(?<mark>[ xX])\]\s+)?(?<text>\S.*)$'

function Read-Worklog {
    if (-not (Test-Path -LiteralPath $WorklogFile)) { Stop-Script "작업 메모(WORKLOG.md)가 없습니다" }
    $worklogSections = @()
    $currentSection = $null
    foreach ($worklogLine in ((Read-Utf8File $WorklogFile) -split "\r?\n")) {
        $versionMatch = [regex]::Match($worklogLine, $WorklogVersionPattern)
        if ($versionMatch.Success) {
            $currentSection = [pscustomobject]@{ Version = $versionMatch.Groups[1].Value; Summary = ""; Items = @() }
            $worklogSections += $currentSection
            continue
        }
        if ($worklogLine -match '^#{1,3}\s') { $currentSection = $null; continue }
        if (-not $currentSection) { continue }
        if ($worklogLine -match '^요약:\s*(.+)$') { $currentSection.Summary = $Matches[1].Trim(); continue }
        $itemMatch = [regex]::Match($worklogLine, $WorklogItemPattern)
        if ($itemMatch.Success) {
            $currentSection.Items += [pscustomobject]@{
                Text     = $itemMatch.Groups['text'].Value.Trim()
                IsPushed = $itemMatch.Groups['mark'].Value -match '[xX]'
            }
        }
    }
    return $worklogSections
}

# 새 버전 칸을 "## 작업 내역" 바로 아래에 만든다
function Add-WorklogSection([string]$VersionName) {
    if (@(Read-Worklog | Where-Object { $_.Version -eq $VersionName }).Count -gt 0) { return }
    $worklogText = Read-Utf8File $WorklogFile
    $historyHeading = [regex]::Match($worklogText, '(?m)^## 작업 내역[^\r\n]*\r?\n')
    if (-not $historyHeading.Success) { Stop-Script "WORKLOG.md 에 '## 작업 내역' 제목이 없습니다" }
    $newSection = "`n### $VersionName ($(Get-Date -Format 'yyyy-MM-dd'))`n요약: `n"
    Write-Utf8File $WorklogFile $worklogText.Insert($historyHeading.Index + $historyHeading.Length, $newSection)
    Write-Ok "WORKLOG.md 에 $VersionName 칸을 만들었습니다"
}

# 버전 칸의 작업 목록 끝에 한 줄을 더한다. 칸이 없으면 만든다
function Add-WorklogItem([string]$VersionName, [string]$ItemText) {
    Add-WorklogSection $VersionName
    $worklogLines = @((Read-Utf8File $WorklogFile) -split "\r?\n")
    $insertIndex = -1
    for ($lineIndex = 0; $lineIndex -lt $worklogLines.Count; $lineIndex++) {
        $versionMatch = [regex]::Match($worklogLines[$lineIndex], $WorklogVersionPattern)
        if ($insertIndex -lt 0) {
            if ($versionMatch.Success -and $versionMatch.Groups[1].Value -eq $VersionName) { $insertIndex = $lineIndex + 1 }
            continue
        }
        if ($worklogLines[$lineIndex] -match '^#{1,3}\s') { break }
        if ($worklogLines[$lineIndex].Trim()) { $insertIndex = $lineIndex + 1 }
    }
    $updatedLines = @($worklogLines[0..($insertIndex - 1)]) + "- [ ] $ItemText"
    if ($insertIndex -lt $worklogLines.Count) { $updatedLines += $worklogLines[$insertIndex..($worklogLines.Count - 1)] }
    Write-Utf8File $WorklogFile ($updatedLines -join "`n")
}

# 푸시가 끝난 작업을 [x] 로 바꾼다. 푸시한 버전보다 높은 버전 칸은 그대로 둔다
function Set-WorklogPushed([string]$PushedVersionName) {
    $isPushedSection = $false
    $updatedLines = foreach ($worklogLine in ((Read-Utf8File $WorklogFile) -split "\r?\n")) {
        $versionMatch = [regex]::Match($worklogLine, $WorklogVersionPattern)
        if ($versionMatch.Success) {
            $isPushedSection = [version]$versionMatch.Groups[1].Value -le [version]$PushedVersionName
        } elseif ($worklogLine -match '^#{1,3}\s') {
            $isPushedSection = $false
        }
        $itemMatch = [regex]::Match($worklogLine, $WorklogItemPattern)
        if ($isPushedSection -and $itemMatch.Success) { "- [x] $($itemMatch.Groups['text'].Value.Trim())" } else { $worklogLine }
    }
    Write-Utf8File $WorklogFile ($updatedLines -join "`n")
}
