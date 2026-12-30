<#
.SYNOPSIS
  GitHub 에 올리기: WORKLOG.md 의 아직 반영하지 않은 작업을 읽어 커밋·푸시하고, 새 버전이면 릴리스까지 만든다

.EXAMPLE
  release.bat                     # 할 일을 보여 주고, 확인하면 진행
  release.bat -DryRun             # 보여 주기만 하고 아무것도 바꾸지 않음
  release.bat -GitOnly            # 커밋·푸시만 (릴리스는 만들지 않음)
  release.bat -Message "로그 수정"  # 커밋 제목을 직접 정함
  release.bat -Yes                # 확인 질문 없이 진행

.NOTES
  - 커밋 제목과 내용: 아직 반영하지 않은 작업(- [ ])
  - 릴리스 설명: 마지막 릴리스보다 높은 버전 칸의 작업 전부
  - 커밋 작성자는 이 저장소에만 Skystory <skystory@users.noreply.github.com> 로 고정한다 (회사 계정 노출 방지)
  - 릴리스에는 GitHub CLI 가 필요하다: winget install GitHub.cli → gh auth login
#>
[CmdletBinding()]
param(
    [string]$Message,
    [switch]$DryRun,
    [switch]$GitOnly,
    [switch]$Yes
)

. (Join-Path $PSScriptRoot "common.ps1")

$GitBranch       = "main"
$GitHubRepo      = $Project.repository
$GitRemoteUrl    = "https://github.com/$GitHubRepo.git"
$CommitUserName  = "Skystory"
$CommitUserEmail = "skystory@users.noreply.github.com"
$StaleLockMinutes     = 5
$MaxCommitTitleLength = 72
$MaxFileSizeMb        = 95      # GitHub 는 100MB 가 넘는 파일을 받지 않는다
$BuildTimeToleranceSeconds = 60 # 설치 파일과 소스를 함께 복사·동기화하면 시각이 몇 초 어긋난다

# .gitignore 가 빠지거나 바뀌어도 절대 올리지 않을 파일
$ForbiddenFilePatterns = @("*.keystore", "*.jks", "*.p12", "*.pem", "keystore.properties", "local.properties", ".env", "*.log",
                           "*.apk", "*.aab", "*.zip", "*.dex", "*.ko", "*.ko.xz", "*.bundle", "WORKLOG.md", "CLAUDE.md", "AGENTS.md")
$ForbiddenFolders = @("_local/", "_to_delete/", "keystore/", "dist/")
$AllowedFiles = @($Project.git.allowedFiles | Where-Object { $_ })

# ------------------------------------------------------------- git 실행
# 성공하면 결과(stdout)만 돌려주고, 실패하면 멈춘다
function Invoke-Git {
    param([Parameter(ValueFromRemainingArguments = $true)][string[]]$GitArguments)
    $gitOutput = & git -C $ProjectDir -c core.quotepath=false @GitArguments 2>&1
    if ($LASTEXITCODE -ne 0) { Stop-Script "git $($GitArguments -join ' ') 실패`n$($gitOutput -join "`n")" }
    return $gitOutput | Where-Object { $_ -is [string] -and $_ }
}

# 실패해도 멈추지 않고 빈 값을 돌려준다
function Get-GitText {
    param([Parameter(ValueFromRemainingArguments = $true)][string[]]$GitArguments)
    $gitOutput = & git -C $ProjectDir -c core.quotepath=false @GitArguments 2>$null
    if ($LASTEXITCODE -ne 0) { return "" }
    return ($gitOutput -join "`n").Trim()
}

# 구글 드라이브에 git 기록을 두면 파일이 남지 않은 적이 있어, project.json 에 git.dataDirectory 가 있으면 그곳에 둔다
function Connect-GitRepository {
    $gitLinkPath = Join-Path $ProjectDir ".git"
    $gitDataDirectory = $Project.git.dataDirectory
    if ($gitDataDirectory -and (Test-Path -LiteralPath $gitLinkPath -PathType Leaf)) {
        $linkedGitDirectory = Get-FirstMatch (Read-Utf8File $gitLinkPath) '(?m)^gitdir: (.+)$'
        if ($linkedGitDirectory -and -not (Test-Path -LiteralPath $linkedGitDirectory)) {
            if ($DryRun) { Stop-Script "이 PC 에는 git 기록($linkedGitDirectory)이 없습니다. -DryRun 없이 실행하면 새로 연결합니다" }
            Write-Note "이 PC 에 git 기록이 없어 새로 연결합니다 ($linkedGitDirectory)"
            Remove-Item -LiteralPath $gitLinkPath -Force
        }
    }
    if (-not (Test-Path -LiteralPath $gitLinkPath)) {
        if ($DryRun) { Stop-Script "이 폴더는 아직 git 저장소가 아닙니다. -DryRun 없이 실행하면 새로 만듭니다" }
        if ($gitDataDirectory) {
            New-Item -ItemType Directory -Force -Path (Split-Path $gitDataDirectory -Parent) | Out-Null
            Invoke-Git init -b $GitBranch --separate-git-dir $gitDataDirectory | Out-Null
        } else {
            Invoke-Git init -b $GitBranch | Out-Null
        }
        Write-Ok "git 저장소를 만들었습니다"
    }
}

function Remove-StaleGitLock([string]$GitDirectory) {
    $indexLockFile = Join-Path $GitDirectory "index.lock"
    if (-not (Test-Path -LiteralPath $indexLockFile)) { return }
    $lockAgeMinutes = ((Get-Date) - (Get-Item -LiteralPath $indexLockFile -Force).LastWriteTime).TotalMinutes
    $isGitRunning = @(Get-Process -Name "git" -ErrorAction SilentlyContinue).Count -gt 0
    if ($isGitRunning -or $lockAgeMinutes -lt $StaleLockMinutes) {
        Stop-Script "다른 git 작업이 진행 중입니다($indexLockFile). 끝난 뒤 다시 실행해 주세요"
    }
    if ($DryRun) { Write-Warn "지난 git 작업이 남긴 잠금 파일이 있습니다. 실제로 실행할 때 지웁니다"; return }
    Remove-Item -LiteralPath $indexLockFile -Force
    Write-Note "지난 git 작업이 남긴 잠금 파일을 지웠습니다"
}

# 어떤 커밋에 적힌 버전. 폴더를 옮기기 전 커밋도 읽을 수 있게 예전 위치도 찾아본다
function Get-CommittedVersion([string]$CommitName) {
    $versionFile = $Project.version.files[0]
    foreach ($versionFilePath in @($versionFile.path) + @($Project.version.previousPaths | Where-Object { $_ })) {
        $committedText = Get-GitText show "${CommitName}:$versionFilePath"
        $committedVersion = Get-FirstMatch $committedText $versionFile.namePattern
        if ($committedVersion) { return $committedVersion }
    }
    return ""
}

function Test-NewerVersion([string]$VersionName, [string]$BaseVersionName) {
    return (-not $BaseVersionName) -or ([version]$VersionName -gt [version]$BaseVersionName)
}

# ------------------------------------------------------------- 올릴 파일 고르기
# 임시 인덱스에 담아 보므로 실제 git 상태는 바뀌지 않는다
function Get-PlannedChanges([string]$GitDirectory) {
    $previewIndexFile = Join-Path ([System.IO.Path]::GetTempPath()) "$($Project.name)-index-$PID"
    $currentIndexFile = Join-Path $GitDirectory "index"
    if (Test-Path -LiteralPath $currentIndexFile) { Copy-Item -LiteralPath $currentIndexFile -Destination $previewIndexFile -Force }
    $env:GIT_INDEX_FILE = $previewIndexFile
    try {
        Add-ProjectChanges
        return @(Invoke-Git diff --cached --name-status -M | ForEach-Object {
            $statusColumns = $_ -split "`t"
            [pscustomobject]@{ Status = $statusColumns[0].Substring(0, 1); Path = $statusColumns[-1]; Columns = $statusColumns }
        })
    } finally {
        Remove-Item Env:GIT_INDEX_FILE
        Remove-Item -LiteralPath $previewIndexFile, "$previewIndexFile.lock" -Force -ErrorAction SilentlyContinue
    }
}

# 바뀐 파일을 모두 담고, 전에 올렸지만 지금은 .gitignore 에 있는 파일은 저장소에서만 뺀다 (PC 의 파일은 그대로)
function Add-ProjectChanges {
    Invoke-Git add -A | Out-Null
    foreach ($ignoredFile in @(Invoke-Git ls-files --cached --ignored --exclude-standard)) {
        Invoke-Git rm --cached --quiet "--" $ignoredFile | Out-Null
    }
}

function Assert-SafeChanges($PlannedChanges) {
    $blockedFiles = @()
    foreach ($plannedChange in $PlannedChanges | Where-Object { $_.Status -ne "D" -and $AllowedFiles -notcontains $_.Path }) {
        $changedFileName = ($plannedChange.Path -split '/')[-1]
        $isForbiddenName   = @($ForbiddenFilePatterns | Where-Object { $changedFileName -like $_ }).Count -gt 0
        $isForbiddenFolder = @($ForbiddenFolders | Where-Object { $plannedChange.Path.StartsWith($_) }).Count -gt 0
        if ($isForbiddenName -or $isForbiddenFolder) { $blockedFiles += "$($plannedChange.Path) (올리지 않는 종류)" }
    }
    foreach ($plannedChange in $PlannedChanges | Where-Object { $_.Status -ne "D" }) {
        $changedFile = Get-Item -LiteralPath (Get-ProjectPath $plannedChange.Path) -Force -ErrorAction SilentlyContinue
        if ($changedFile -and $changedFile.Length -gt $MaxFileSizeMb * 1MB) { $blockedFiles += "$($plannedChange.Path) (${MaxFileSizeMb}MB 초과)" }
    }
    if ($blockedFiles) { Stop-Script "올리면 안 되는 파일이 있어 멈췄습니다. .gitignore 를 확인해 주세요:`n  $($blockedFiles -join "`n  ")" }
}

function Show-PlannedChanges($PlannedChanges) {
    $statusNames = @{ A = "추가"; M = "수정"; D = "삭제"; R = "이동"; C = "복사"; T = "종류 변경" }
    $PlannedChanges | Select-Object -First 40 | ForEach-Object {
        $statusName = if ($statusNames[$_.Status]) { $statusNames[$_.Status] } else { $_.Status }
        $shownPath = if ($_.Columns.Count -gt 2) { "$($_.Columns[1]) → $($_.Columns[2])" } else { $_.Path }
        Write-Note "$statusName  $shownPath"
    }
    if ($PlannedChanges.Count -gt 40) { Write-Note "… 외 $($PlannedChanges.Count - 40)개" }
}

# ------------------------------------------------------------- 커밋 메시지 · 릴리스 설명
function Get-PendingItems($WorklogSections, [string]$VersionName) {
    return @($WorklogSections | Where-Object { [version]$_.Version -le [version]$VersionName } | ForEach-Object {
        $sectionVersion = $_.Version
        $_.Items | Where-Object { -not $_.IsPushed } | ForEach-Object { [pscustomobject]@{ Version = $sectionVersion; Text = $_.Text } }
    })
}

function New-CommitMessage($WorklogSections, $PendingItems, [string]$VersionName, [string]$CommittedVersion) {
    $itemTexts = @($PendingItems | ForEach-Object { $_.Text -replace '^\(내부\)\s*', '' })
    $currentSection = $WorklogSections | Where-Object { $_.Version -eq $VersionName } | Select-Object -First 1
    if ($Message) { $commitTitle = $Message }
    elseif ($currentSection.Summary -and (Test-NewerVersion $VersionName $CommittedVersion)) { $commitTitle = "${VersionName}: $($currentSection.Summary)" }
    else { $commitTitle = "${VersionName}: $($itemTexts[0])" }
    if ($commitTitle.Length -gt $MaxCommitTitleLength -and -not $Message) { $commitTitle = $commitTitle.Substring(0, $MaxCommitTitleLength - 1).TrimEnd() + "…" }
    if (-not $itemTexts) { return $commitTitle }
    return "$commitTitle`n`n" + (($itemTexts | ForEach-Object { "- $_" }) -join "`n")
}

function New-ReleaseNotes($WorklogSections, $ReleaseFiles, [string]$VersionName, [string]$ReleasedVersion) {
    $releaseSections = @($WorklogSections | Where-Object {
        (Test-NewerVersion $_.Version $ReleasedVersion) -and [version]$_.Version -le [version]$VersionName
    })
    $noteLines = @()
    foreach ($releaseSection in $releaseSections) {
        $publicItems = @($releaseSection.Items | Where-Object { $_.Text -notmatch '^\(내부\)' })
        if ($releaseSections.Count -gt 1) { $noteLines += "### $($releaseSection.Version)" }
        if ($releaseSection.Summary) { $noteLines += $releaseSection.Summary, "" }
        $noteLines += $publicItems | ForEach-Object { "- $($_.Text)" }
        $noteLines += ""
    }
    if (-not ($noteLines | Where-Object { $_ })) { $noteLines = @("- 자세한 내용은 커밋 기록을 봐 주세요", "") }
    $noteLines += "### 받을 파일", "| 파일 | 용도 |", "| --- | --- |"
    $noteLines += $ReleaseFiles | ForEach-Object { "| ``$($_.AssetName)`` | $($_.Description) |" }
    if ($Project.release.footer) { $noteLines += "", $Project.release.footer }
    return $noteLines -join "`n"
}

# 설치 파일이 없거나 소스보다 오래됐으면 이유를 돌려준다
function Get-RebuildReason($ReleaseFiles) {
    $missingFiles = @($ReleaseFiles | Where-Object { -not (Test-Path -LiteralPath $_.Path) })
    if ($missingFiles) { return "dist 에 $($missingFiles[0].Name) 이(가) 없습니다" }
    $oldestBuildTime = ($ReleaseFiles | ForEach-Object { (Get-Item -LiteralPath $_.Path).LastWriteTime } | Measure-Object -Minimum).Minimum
    $newestAllowedTime = $oldestBuildTime.AddSeconds($BuildTimeToleranceSeconds)
    $sourcePaths = @($Project.build.sourcePaths | ForEach-Object { Get-ProjectPath $_ })
    $newerSourceFile = Get-ChildItem -LiteralPath $sourcePaths -Recurse -File -ErrorAction SilentlyContinue |
        Where-Object { $_.LastWriteTime -gt $newestAllowedTime -and $_.FullName -notmatch '[\\/](build|out)[\\/]' -and $_.Name -ne "tetheringshare-vpn.apk" } |
        Select-Object -First 1
    if ($newerSourceFile) { return "설치 파일을 만든 뒤에 바뀐 소스가 있습니다: $($newerSourceFile.Name)" }
    return ""
}

# ============================================================= 실행
Write-Host "$($Project.displayName) GitHub 에 올리기" -ForegroundColor Green
if ($DryRun) { Write-Warn "미리보기입니다. 아무것도 바꾸지 않습니다" }
Assert-CleanupDone

# ------------------------------------------------------------- 1. 사전 확인
Write-Step "사전 확인"
if (-not (Get-Command git -ErrorAction SilentlyContinue)) { Stop-Script "git 이 설치되어 있지 않습니다: winget install Git.Git" }
Connect-GitRepository
$gitDirectory = "$(Invoke-Git rev-parse --absolute-git-dir)"
Remove-StaleGitLock $gitDirectory
foreach ($unfinishedMarker in @("rebase-merge", "rebase-apply", "MERGE_HEAD", "CHERRY_PICK_HEAD")) {
    if (Test-Path -LiteralPath (Join-Path $gitDirectory $unfinishedMarker)) {
        Stop-Script "끝나지 않은 git 작업($unfinishedMarker)이 있습니다. 정리한 뒤 다시 실행해 주세요"
    }
}
$currentBranch = Get-GitText symbolic-ref --short HEAD
if ($currentBranch -ne $GitBranch) { Stop-Script "현재 브랜치가 '$currentBranch' 입니다. '$GitBranch' 에서 실행해 주세요" }

if (-not $DryRun) {
    Invoke-Git config --local user.name $CommitUserName | Out-Null
    Invoke-Git config --local user.email $CommitUserEmail | Out-Null
}
if (-not (Get-GitText remote get-url origin)) {
    if ($DryRun) { Stop-Script "원격 저장소가 연결되어 있지 않습니다. -DryRun 없이 실행하면 연결합니다" }
    Invoke-Git remote add origin $GitRemoteUrl | Out-Null
}
Write-Ok "저장소 $(Get-GitText remote get-url origin), 작성자 $CommitUserName <$CommitUserEmail>"

Invoke-Git fetch --quiet --tags --force origin | Out-Null
$remoteBranch  = "origin/$GitBranch"
$hasRemote     = (Get-GitText rev-parse --verify --quiet $remoteBranch) -ne ""
$hasCommit     = (Get-GitText rev-parse --verify --quiet HEAD) -ne ""

# ------------------------------------------------------------- 2. 버전 비교
Write-Step "버전 비교"
$projectVersion   = Get-ProjectVersion
$versionName      = $projectVersion.Name
$committedVersion = if ($hasRemote) { Get-CommittedVersion $remoteBranch } else { "" }
$lastReleaseTag   = if ($hasRemote) { Get-GitText describe --tags --abbrev=0 --match "*[0-9]*" $remoteBranch } else { "" }
$releasedVersion  = if ($lastReleaseTag) { Get-CommittedVersion $lastReleaseTag } else { "" }
$releaseTag       = Expand-VersionText $Project.release.tag $projectVersion
$isNewRelease     = (Test-NewerVersion $versionName $releasedVersion) -and -not $GitOnly
Write-Ok "이 폴더: $versionName"
Write-Ok "GitHub 에 반영된 버전: $(if ($committedVersion) { $committedVersion } else { '없음' })"
Write-Ok "마지막 릴리스: $(if ($releasedVersion) { "$releasedVersion ($lastReleaseTag)" } else { '없음' })"

if ($committedVersion -and [version]$committedVersion -gt [version]$versionName) {
    Stop-Script "GitHub 에 더 새 버전($committedVersion)이 있습니다. 구글 드라이브 동기화가 끝난 뒤 다시 실행해 주세요"
}

# 다른 PC 나 GitHub 웹에서 올린 커밋이 있으면 먼저 맞춘다
$missingCommitCount = if (-not $hasRemote) { 0 } elseif ($hasCommit) { [int](Get-GitText rev-list --count "HEAD..$remoteBranch") } else { 1 }
if ($missingCommitCount -gt 0) {
    if (-not $Project.git.dataDirectory -and $hasCommit) {
        Stop-Script "GitHub 에 이 PC 에 없는 커밋이 $missingCommitCount 개 있습니다. 먼저 받아 주세요: git pull --rebase origin $GitBranch"
    }
    # git 기록이 PC 마다 따로인 프로젝트: 폴더의 파일은 그대로 두고 GitHub 의 커밋 뒤에 이어서 커밋한다
    Write-Note "다른 PC 에서 올린 커밋 $missingCommitCount 개 뒤에 이어서 올립니다"
    if ($DryRun) { Stop-Script "이 상태에서는 미리보기를 할 수 없습니다. -DryRun 없이 실행하면 진행 전에 다시 확인합니다" }
    Invoke-Git reset --quiet --no-refresh $remoteBranch | Out-Null
}

# ------------------------------------------------------------- 3. 설치 파일 확인
$releaseFiles = Get-ReleaseFiles $projectVersion
if ($isNewRelease) {
    Write-Step "설치 파일"
    $rebuildReason = Get-RebuildReason $releaseFiles
    if ($rebuildReason) {
        Write-Warn $rebuildReason
        if (-not $DryRun -and ($Yes -or (Confirm-Yes "지금 빌드할까요?"))) {
            & (Join-Path $PSScriptRoot "build.ps1")
            if ($LASTEXITCODE -ne 0) { Stop-Script "빌드가 실패해 올리지 않았습니다" }
            $rebuildReason = ""
        } elseif (-not $DryRun) {
            if (@($releaseFiles | Where-Object { -not (Test-Path -LiteralPath $_.Path) }).Count -gt 0) {
                Stop-Script "설치 파일이 없어 릴리스를 만들 수 없습니다. build.bat 을 먼저 실행하거나 -GitOnly 로 커밋만 올려 주세요"
            }
            if (-not (Confirm-Yes "지금 있는 설치 파일을 그대로 올릴까요?")) { Write-Note "취소했습니다"; exit 0 }
        }
    }
    foreach ($releaseFile in $releaseFiles | Where-Object { Test-Path -LiteralPath $_.Path }) {
        Write-Ok ("dist\{0} ({1:N1} MB)" -f $releaseFile.Name, ((Get-Item -LiteralPath $releaseFile.Path).Length / 1MB))
    }
    if (-not $DryRun) {
        if (-not (Get-Command gh -ErrorAction SilentlyContinue)) {
            Stop-Script "릴리스에는 GitHub CLI 가 필요합니다: winget install GitHub.cli → gh auth login`n  커밋만 올리려면 -GitOnly 를 붙여 주세요"
        }
        & gh auth status --hostname github.com 2>&1 | Out-Null
        if ($LASTEXITCODE -ne 0) { Stop-Script "GitHub CLI 로그인이 필요합니다: gh auth login" }
    }
}

# ------------------------------------------------------------- 4. 할 일 보여 주기
Write-Step "바뀐 파일"
$plannedChanges = @(Get-PlannedChanges $gitDirectory)
Assert-SafeChanges $plannedChanges
if ($plannedChanges.Count -eq 0) { Write-Note "커밋할 변경이 없습니다" } else { Show-PlannedChanges $plannedChanges }

$worklogSections = @(Read-Worklog)
$higherSection = $worklogSections | Where-Object { [version]$_.Version -gt [version]$versionName } | Select-Object -First 1
if ($higherSection) {
    Write-Warn "WORKLOG.md 에 더 높은 버전($($higherSection.Version))이 있습니다. 그 칸은 이번에 올리지 않습니다"
    Write-Warn "그 버전으로 올리려면 먼저 실행하세요: build.bat -Version $($higherSection.Version)"
}
$pendingItems = @(Get-PendingItems $worklogSections $versionName)
if ($plannedChanges.Count -gt 0 -and $pendingItems.Count -eq 0 -and -not $Message) {
    if ($DryRun -or $Yes) { Stop-Script "바뀐 파일이 있는데 WORKLOG.md 에 적힌 새 작업이 없습니다. $versionName 칸에 '- [ ] 작업 내용' 을 적어 주세요" }
    Write-Warn "바뀐 파일이 있는데 WORKLOG.md 에 적힌 새 작업이 없습니다"
    $typedItemText = "$(Read-Host '  무엇을 바꿨는지 한 줄로 적어 주세요 (WORKLOG.md 에도 적음, 빈칸이면 취소)')".Trim()
    if (-not $typedItemText) { Write-Note "취소했습니다"; exit 0 }
    Add-WorklogItem $versionName $typedItemText
    $worklogSections = @(Read-Worklog)
    $pendingItems = @(Get-PendingItems $worklogSections $versionName)
}

$commitMessage = ""
if ($plannedChanges.Count -gt 0) {
    $commitMessage = New-CommitMessage $worklogSections $pendingItems $versionName $committedVersion
    Write-Step "커밋 메시지"
    $commitMessage -split "`n" | ForEach-Object { Write-Host "    $_" }
}
$releaseNotes = ""
if ($isNewRelease) {
    $releaseNotes = New-ReleaseNotes $worklogSections $releaseFiles $versionName $releasedVersion
    Write-Step "릴리스 $releaseTag 설명"
    $releaseNotes -split "`n" | ForEach-Object { Write-Host "    $_" }
} elseif (-not $GitOnly) {
    Write-Note "$versionName 은(는) 이미 릴리스했으므로 git 에만 반영합니다"
}

$unpushedCommitCount = if ($hasRemote -and $hasCommit) { [int](Get-GitText rev-list --count "$remoteBranch..HEAD") } else { [int]$hasCommit }
if ($plannedChanges.Count -eq 0 -and $unpushedCommitCount -eq 0 -and -not $isNewRelease) {
    Write-Host "`n올릴 내용이 없습니다. 모두 반영되어 있습니다" -ForegroundColor Green
    exit 0
}
if ($DryRun) { Write-Host "`n미리보기를 마쳤습니다" -ForegroundColor Green; exit 0 }
if (-not $Yes) {
    Write-Host ""
    if (-not (Confirm-Yes "이대로 GitHub 에 올릴까요?")) { Write-Note "취소했습니다. 아무것도 올리지 않았습니다"; exit 0 }
}

# ------------------------------------------------------------- 5. 커밋 · 푸시
if ($plannedChanges.Count -gt 0) {
    Write-Step "커밋"
    Add-ProjectChanges
    $commitMessageFile = New-TempTextFile "commit" $commitMessage
    Invoke-Git commit --quiet -F $commitMessageFile | Out-Null
    Remove-Item -LiteralPath $commitMessageFile -ErrorAction SilentlyContinue
    Write-Ok "$(Get-GitText log -1 '--format=%h %s')"
}

$unpushedRange = if ($hasRemote) { "$remoteBranch..HEAD" } else { "HEAD" }
$foreignEmails = @((Get-GitText log '--format=%ae%n%ce' $unpushedRange) -split "`n" | Where-Object { $_ -and $_ -ne $CommitUserEmail } | Sort-Object -Unique)
if ($foreignEmails) { Stop-Script "올릴 커밋에 다른 메일이 있어 멈췄습니다: $($foreignEmails -join ', ')" }

Write-Step "푸시"
& git -C $ProjectDir push -u origin $GitBranch 2>&1 | ForEach-Object { Write-Note "$_" }
if ($LASTEXITCODE -ne 0) { Stop-Script "푸시하지 못했습니다. 위 내용을 확인한 뒤 다시 실행해 주세요 (커밋은 남아 있습니다)" }
Set-WorklogPushed $versionName
Write-Ok "https://github.com/$GitHubRepo"
Write-Ok "WORKLOG.md 에 반영됨([x])으로 표시했습니다"

# ------------------------------------------------------------- 6. 릴리스
if ($isNewRelease) {
    Write-Step "릴리스 $releaseTag"
    $uploadDirectory = Join-Path ([System.IO.Path]::GetTempPath()) "$($Project.name)-release-$PID"
    New-Item -ItemType Directory -Force -Path $uploadDirectory | Out-Null
    $releaseNotesFile = New-TempTextFile "release" $releaseNotes
    try {
        $uploadFiles = @($releaseFiles | ForEach-Object {
            $uploadFile = Join-Path $uploadDirectory $_.AssetName
            Copy-Item -LiteralPath $_.Path -Destination $uploadFile
            $uploadFile
        })
        $releaseTitle = Expand-VersionText $Project.release.title $projectVersion
        & gh release view $releaseTag --repo $GitHubRepo 2>&1 | Out-Null
        if ($LASTEXITCODE -eq 0) {
            Write-Note "같은 태그의 릴리스가 있어 설명과 파일을 바꿉니다"
            & gh release edit $releaseTag --repo $GitHubRepo --title $releaseTitle --notes-file $releaseNotesFile
            if ($LASTEXITCODE -eq 0) { & gh release upload $releaseTag @uploadFiles --repo $GitHubRepo --clobber }
        } else {
            & gh release create $releaseTag @uploadFiles --repo $GitHubRepo --target (Get-GitText rev-parse HEAD) --title $releaseTitle --notes-file $releaseNotesFile
        }
        if ($LASTEXITCODE -ne 0) { Stop-Script "릴리스를 올리지 못했습니다. 다시 실행하면 이어서 진행합니다 (커밋·푸시는 끝났습니다)" }
    } finally {
        Remove-Item -LiteralPath $uploadDirectory -Recurse -Force -ErrorAction SilentlyContinue
        Remove-Item -LiteralPath $releaseNotesFile -Force -ErrorAction SilentlyContinue
    }
    & git -C $ProjectDir fetch --quiet --tags origin 2>&1 | Out-Null
    Write-Ok "https://github.com/$GitHubRepo/releases/tag/$releaseTag"
}
Write-Host "`n모두 끝났습니다" -ForegroundColor Green
exit 0
