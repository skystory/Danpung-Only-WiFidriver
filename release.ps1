<#
  단풍전용와이파이드라이버 — GitHub 배포 스크립트 (Windows PowerShell 5.1 / PowerShell 7)

  저장소 최상위 폴더에서 실행하면 차례로 한다:
    1) 바뀐 파일을 커밋하고 main 을 GitHub 에 올림 (작성자: Skystory <skystory@users.noreply.github.com>)
    2) driver-only/NEMESIS.data 의 package-version 으로 태그 v<버전> 을 만들어 올림
    3) GitHub 릴리스를 만들고 dist/ 의 배포 파일 2개(-usb.zip, -nemesis.zip)를 첨부
       (같은 버전 릴리스가 이미 있으면 설명을 고치고 같은 이름 파일을 새로 올림)

  실행: release.bat 더블클릭
        또는 powershell -ExecutionPolicy Bypass -File release.ps1 [-Yes] [-DryRun] [-NoRelease] [-MoveTag]
          -Yes       확인 질문 없이 진행
          -DryRun    무엇을 할지 보여 주기만 하고 아무것도 바꾸지 않음
          -NoRelease 커밋·푸시·태그만 하고 릴리스 등록은 건너뜀
          -MoveTag   같은 버전 태그가 다른 커밋에 있으면 지금 커밋으로 옮김

  릴리스 등록에는 둘 중 하나가 필요:
    - GitHub CLI(gh) 가 설치돼 있고 로그인(gh auth login)된 상태
    - GitHub 토큰: https://github.com/settings/personal-access-tokens/new 에서
      Repository access = 이 저장소만, Permissions → Contents = Read and write 로 만들고
      실행 중 물어볼 때 붙여 넣거나 환경 변수 GITHUB_TOKEN 에 넣어 둠 (스크립트는 토큰을 저장하지 않음)
#>
param(
    [switch]$Yes,
    [switch]$DryRun,
    [switch]$NoRelease,
    [switch]$MoveTag,
    [string]$ApiBase    = 'https://api.github.com',       # 시험용으로 바꿀 수 있음
    [string]$UploadBase = 'https://uploads.github.com',
    [string]$RepoSlug   = ''                              # owner/repo — 비우면 origin 주소에서 읽음
)

# git 은 진행 상황을 stderr 로 쓰므로 그것 때문에 멈추지 않게 하고, 실패는 종료 코드로 직접 확인한다
$ErrorActionPreference = 'Continue'
try { [Console]::OutputEncoding = [Text.Encoding]::UTF8 } catch { }
try { [Net.ServicePointManager]::SecurityProtocol = [Net.ServicePointManager]::SecurityProtocol -bor [Net.SecurityProtocolType]::Tls12 } catch { }

$utf8NoBom   = New-Object System.Text.UTF8Encoding($false)
$repoRoot    = if ($PSScriptRoot) { $PSScriptRoot } else { (Get-Location).Path }
$packageId   = 'Danpung-Only-WiFidriver'
$displayName = '단풍전용와이파이드라이버'
$authorName  = 'Skystory'
$authorEmail = 'skystory@users.noreply.github.com'
$branchName  = 'main'
Set-Location -LiteralPath $repoRoot

# ── 화면 출력 ─────────────────────────────────────────────────────────────
function Write-Step([string]$text) { Write-Host ''; Write-Host "==> $text" -ForegroundColor Cyan }
function Write-Info([string]$text) { Write-Host "    $text" }
function Write-Warn([string]$text) { Write-Host "    [!] $text" -ForegroundColor Yellow }
function Stop-Release([string]$text) {
    Write-Host ''
    Write-Host "[X] $text" -ForegroundColor Red
    exit 1
}

# ── git 실행 (인자는 배열로 넘김: Invoke-Git 'push','origin','main') ─────────
function Invoke-Git([string[]]$gitArguments) {
    & git -c core.quotepath=false @gitArguments
    if ($LASTEXITCODE -ne 0) { Stop-Release "git $($gitArguments -join ' ') 실패 (종료 코드 $LASTEXITCODE)" }
}
# 저장소를 바꾸는 명령: -DryRun 이면 보여 주기만 함
function Invoke-GitChange([string[]]$gitArguments) {
    if ($DryRun) { Write-Info "(미리보기) git $($gitArguments -join ' ')"; return }
    Invoke-Git $gitArguments
}
# 출력을 받아 쓰는 명령: 실패해도 멈추지 않음(빈 값)
function Get-GitLines([string[]]$gitArguments) {
    $gitOutput = & git -c core.quotepath=false @gitArguments 2>$null
    if ($LASTEXITCODE -ne 0) { return @() }
    return @($gitOutput | ForEach-Object { "$_" } | Where-Object { $_ -ne '' })
}
function Get-GitText([string[]]$gitArguments) { return ((Get-GitLines $gitArguments) -join "`n").Trim() }
function Write-TempUtf8([string]$fileTag, [string]$content) {
    $tempPath = [IO.Path]::Combine([IO.Path]::GetTempPath(), "danpung-$fileTag-$PID.txt")
    [IO.File]::WriteAllText($tempPath, $content, $utf8NoBom)
    return $tempPath
}

Write-Host "$displayName GitHub 배포" -ForegroundColor Green
if ($DryRun) { Write-Warn '미리보기 모드 — 아무것도 바꾸지 않습니다.' }

# ── 1. 준비 확인 ──────────────────────────────────────────────────────────
Write-Step '준비 확인'
if (-not (Get-Command git -ErrorAction SilentlyContinue)) {
    Stop-Release 'git 이 없습니다. 설치: winget install Git.Git  (설치 뒤 창을 새로 열고 다시 실행)'
}
$gitDirectory = [IO.Path]::Combine($repoRoot, '.git')
if (-not (Test-Path -LiteralPath $gitDirectory)) { Stop-Release "이 폴더는 git 저장소가 아닙니다: $repoRoot" }

foreach ($unfinishedMarker in @('rebase-merge', 'rebase-apply', 'MERGE_HEAD', 'CHERRY_PICK_HEAD')) {
    if (Test-Path -LiteralPath ([IO.Path]::Combine($gitDirectory, $unfinishedMarker))) {
        Stop-Release "끝나지 않은 git 작업($unfinishedMarker)이 있습니다. 정리한 뒤 다시 실행하세요."
    }
}

# 지난 git 작업이 비정상으로 끝나며 남긴 잠금 파일(.git\index.lock)
#   1분 넘게 된 것은 남은 것으로 보고 지운다. 방금 생긴 것은 다른 git 작업(편집기 등) 중일 수 있어 10초까지 기다려 본다
$indexLockPath = [IO.Path]::Combine($gitDirectory, 'index.lock')
if (Test-Path -LiteralPath $indexLockPath) {
    $lockAgeSeconds = ((Get-Date) - (Get-Item -LiteralPath $indexLockPath -Force).LastWriteTime).TotalSeconds
    if ($lockAgeSeconds -lt 60) {
        Write-Info '다른 git 작업이 끝나기를 기다리는 중(.git\index.lock)...'
        for ($waitSecond = 0; $waitSecond -lt 10 -and (Test-Path -LiteralPath $indexLockPath); $waitSecond++) { Start-Sleep -Seconds 1 }
        if (Test-Path -LiteralPath $indexLockPath) { Stop-Release '다른 git 작업이 진행 중입니다(.git\index.lock). 끝난 뒤 다시 실행하세요.' }
    }
    else {
        if ($DryRun) { Write-Warn '(미리보기) 지난 git 작업이 남긴 잠금 파일(.git\index.lock)을 지울 예정' }
        else {
            Write-Warn '지난 git 작업이 남긴 잠금 파일(.git\index.lock)을 지웁니다.'
            Remove-Item -LiteralPath $indexLockPath -Force -ErrorAction SilentlyContinue
            if (Test-Path -LiteralPath $indexLockPath) { Stop-Release '.git\index.lock 을 지우지 못했습니다. 직접 지운 뒤 다시 실행하세요.' }
        }
    }
}

$currentBranch = Get-GitText @('rev-parse', '--abbrev-ref', 'HEAD')
if ($currentBranch -ne $branchName) { Stop-Release "지금 브랜치가 '$currentBranch' 입니다. $branchName 에서 실행하세요." }

$originUrl = Get-GitText @('remote', 'get-url', 'origin')
if (-not $originUrl) { Stop-Release '원격 저장소(origin)가 설정돼 있지 않습니다.' }
if (-not $RepoSlug) {
    if ($originUrl -match 'github\.com[:/]+([^/]+)/([^/]+?)(\.git)?/?$') { $RepoSlug = "$($Matches[1])/$($Matches[2])" }
    else { Stop-Release "origin 이 GitHub 주소가 아닙니다: $originUrl" }
}

# 개인 저장소 커밋에 회사 메일이 들어가지 않도록 이 저장소의 작성자를 고정
$identitySettings = [ordered]@{ 'user.name' = $authorName; 'user.email' = $authorEmail }
foreach ($identityKey in $identitySettings.Keys) {
    if ((Get-GitText @('config', '--local', $identityKey)) -ne $identitySettings[$identityKey]) {
        Invoke-GitChange @('config', '--local', $identityKey, $identitySettings[$identityKey])
    }
}

# 버전·변경 요약
$manifestPath  = [IO.Path]::Combine($repoRoot, 'driver-only', 'NEMESIS.data')
if (-not (Test-Path -LiteralPath $manifestPath)) { Stop-Release "driver-only\NEMESIS.data 가 없습니다." }
$manifestLines = [IO.File]::ReadAllLines($manifestPath, $utf8NoBom)
function Get-ManifestValue([string]$manifestKey) {
    foreach ($manifestLine in $manifestLines) {
        if ($manifestLine -match "^\s*$([regex]::Escape($manifestKey))\s*=\s*(.*)$") { return $Matches[1].Trim().Trim('"') }
    }
    return ''
}
$packageVersion = Get-ManifestValue 'package-version'
$changelogText  = Get-ManifestValue 'changelog'
if ($packageVersion -notmatch '^\d+(\.\d+)+$') { Stop-Release "NEMESIS.data 의 package-version 을 읽지 못했습니다: '$packageVersion'" }
$tagName = "v$packageVersion"

$releaseFileNames = @("$packageId-$packageVersion-usb.zip", "$packageId-$packageVersion-nemesis.zip")
$releaseFilePaths = @($releaseFileNames | ForEach-Object { [IO.Path]::Combine($repoRoot, 'dist', $_) })
if (-not $NoRelease) {
    foreach ($releaseFilePath in $releaseFilePaths) {
        if (-not (Test-Path -LiteralPath $releaseFilePath)) { Stop-Release "배포 파일이 없습니다: dist\$([IO.Path]::GetFileName($releaseFilePath))" }
    }
}
Write-Info "저장소 $RepoSlug · 버전 $packageVersion · 태그 $tagName"

# ── 2. GitHub 상태 받기 ───────────────────────────────────────────────────
Write-Step 'GitHub 의 최신 상태 받기'
Invoke-Git @('fetch', 'origin', '--tags', '--force')
$remoteBranchRef    = "refs/remotes/origin/$branchName"
$remoteBranchExists = (Get-GitText @('rev-parse', '--verify', '--quiet', $remoteBranchRef)) -ne ''
$behindCount = 0
if ($remoteBranchExists) { $behindCount = [int](Get-GitText @('rev-list', '--count', "HEAD..$remoteBranchRef")) }

# ── 3. 바뀐 파일 ──────────────────────────────────────────────────────────
Write-Step '바뀐 파일'
$changedEntries = @(Get-GitLines @('status', '--porcelain', '--untracked-files=all'))
if ($changedEntries.Count -eq 0) { Write-Info '커밋할 변경 없음' }
$largeFileLimit = 95MB
foreach ($changedEntry in $changedEntries) {
    Write-Info $changedEntry
    if ($changedEntry.Length -lt 4 -or $changedEntry.Substring(0, 2).Contains('D')) { continue }
    $changedPath = $changedEntry.Substring(3)
    if ($changedPath.Contains(' -> ')) { $changedPath = $changedPath.Substring($changedPath.IndexOf(' -> ') + 4) }
    $changedFullPath = [IO.Path]::Combine($repoRoot, $changedPath.Trim('"'))
    if ((Test-Path -LiteralPath $changedFullPath -PathType Leaf) -and (Get-Item -LiteralPath $changedFullPath).Length -gt $largeFileLimit) {
        Stop-Release "GitHub 에 올릴 수 없는 큰 파일(100MB 이상)입니다: $changedPath — .gitignore 에 넣거나 지운 뒤 다시 실행하세요."
    }
}

$plannedSteps = @()
if ($changedEntries.Count -gt 0) { $plannedSteps += "커밋 '$packageVersion`: $changelogText'" }
if ($behindCount -gt 0)          { $plannedSteps += "GitHub 의 새 커밋 $behindCount 개 받아 위에 얹기" }
$plannedSteps += "$branchName 푸시", "태그 $tagName"
if (-not $NoRelease)             { $plannedSteps += '릴리스 등록(파일 2개)' }
Write-Info ''
Write-Info ('할 일: ' + ($plannedSteps -join ' → '))

if (-not $Yes -and -not $DryRun) {
    $answer = Read-Host '    진행할까요? (Y/N)'
    if ($answer -notmatch '^\s*(y|yes|ㅛ)\s*$') { Write-Info '취소했습니다.'; exit 0 }
}

# ── 4. 커밋 ───────────────────────────────────────────────────────────────
$identityArguments = @('-c', "user.name=$authorName", '-c', "user.email=$authorEmail")
if ($changedEntries.Count -gt 0) {
    Write-Step '커밋'
    $commitMessageFile = Write-TempUtf8 'commit' ("${packageVersion}: $changelogText`n")
    Invoke-GitChange @('add', '-A')
    Invoke-GitChange ($identityArguments + @('commit', '-F', $commitMessageFile))
    Remove-Item -LiteralPath $commitMessageFile -Force -ErrorAction SilentlyContinue
}

# ── 5. GitHub 에 먼저 올라간 커밋이 있으면 받아 위에 얹기 ─────────────────
if ($behindCount -gt 0) {
    Write-Step "GitHub 의 새 커밋 $behindCount 개를 받아 위에 얹기(rebase)"
    if ($DryRun) { Write-Info "(미리보기) git pull --rebase origin $branchName" }
    else {
        & git -c core.quotepath=false @identityArguments pull --rebase origin $branchName
        if ($LASTEXITCODE -ne 0) {
            & git rebase --abort 2>$null
            Stop-Release 'GitHub 의 변경과 충돌해 멈췄습니다(커밋은 남아 있음). 충돌을 직접 정리한 뒤 다시 실행하세요.'
        }
    }
}

# 올리기 전에 회사 메일 등 다른 작성자가 섞이지 않았는지 확인
$unpushedRange = if ($remoteBranchExists) { "$remoteBranchRef..HEAD" } else { 'HEAD' }
$foreignEmails = @(Get-GitLines @('log', '--format=%ae%n%ce', $unpushedRange) | Sort-Object -Unique | Where-Object { $_ -ne $authorEmail })
if ($foreignEmails.Count -gt 0) {
    Stop-Release ("올릴 커밋에 다른 메일이 있습니다: $($foreignEmails -join ', ') — " +
                  "git commit --amend --reset-author --no-edit 로 고친 뒤 다시 실행하세요.")
}

# ── 6. 푸시 ───────────────────────────────────────────────────────────────
Write-Step "$branchName 푸시"
Invoke-GitChange @('push', 'origin', $branchName)

# ── 7. 태그 ───────────────────────────────────────────────────────────────
Write-Step "태그 $tagName"
$headCommit      = Get-GitText @('rev-parse', 'HEAD')
$taggedCommit    = Get-GitText @('rev-parse', '--verify', '--quiet', "refs/tags/$tagName^{commit}")
$tagMessageFile  = Write-TempUtf8 'tag' ("$displayName $packageVersion`n`n$changelogText`n")
if (-not $taggedCommit) {
    Invoke-GitChange ($identityArguments + @('tag', '-a', $tagName, '-F', $tagMessageFile))
    Invoke-GitChange @('push', 'origin', "refs/tags/$tagName")
}
elseif ($taggedCommit -eq $headCommit) {
    Write-Info '이미 지금 커밋에 있음'
    Invoke-GitChange @('push', 'origin', "refs/tags/$tagName")
}
elseif ($MoveTag) {
    Write-Warn "태그를 $($taggedCommit.Substring(0, 7)) 에서 지금 커밋으로 옮깁니다."
    Invoke-GitChange ($identityArguments + @('tag', '-f', '-a', $tagName, '-F', $tagMessageFile))
    Invoke-GitChange @('push', '--force', 'origin', "refs/tags/$tagName")
}
else {
    Write-Warn "태그 $tagName 이 이미 다른 커밋($($taggedCommit.Substring(0, 7)))에 있어 그대로 둡니다."
    Write-Warn '릴리스는 그 태그로 갱신합니다. 지금 커밋으로 옮기려면 -MoveTag 를 붙여 다시 실행하세요.'
}
Remove-Item -LiteralPath $tagMessageFile -Force -ErrorAction SilentlyContinue

if ($NoRelease) {
    Write-Step '완료 (릴리스 등록은 건너뜀)'
    exit 0
}

# ── 8. 릴리스 설명 만들기 ─────────────────────────────────────────────────
$releaseTitle   = "$displayName $packageVersion"
$changesSection = ''
$changesPath    = [IO.Path]::Combine($repoRoot, 'CHANGES-KO.md')
if (Test-Path -LiteralPath $changesPath) {
    $changesText = [IO.File]::ReadAllText($changesPath, $utf8NoBom) -replace "`r`n", "`n"
    $sectionPattern = "(?ms)^# 변경 내역 — $([regex]::Escape($packageVersion))(?![\d.]).*?\n(.*?)(?=^---\s*$|\z)"
    $sectionMatch = [regex]::Match($changesText, $sectionPattern)
    if ($sectionMatch.Success) { $changesSection = $sectionMatch.Groups[1].Value.Trim() }
}
if (-not $changesSection) { Write-Warn "CHANGES-KO.md 에서 $packageVersion 항목을 찾지 못해 요약만 넣습니다." }

$releaseNotes = @"
$changelogText

### 받을 파일
| 파일 | 용도 |
|---|---|
| ``$($releaseFileNames[0])`` | USB 설치용 — 압축을 풀어 USB 최상위에 ``NEMESIS.data`` 와 ``packages/`` 가 오게 넣고 헤드유닛에 꽂음 |
| ``$($releaseFileNames[1])`` | NEMESIS 패키지 그대로 — 패키지 스토어 제출·NEMESIS Manager 설치용 |

NEMESIS ``usb-handler`` 1.17.1 이상이 필요합니다. 설치한 뒤 동글을 꽂고 재부팅하세요.

### 변경 내역
$changesSection
"@
$releaseNotes = $releaseNotes -replace "`r`n", "`n"

# ── 9. 릴리스 등록 ────────────────────────────────────────────────────────
Write-Step "릴리스 등록: $releaseTitle"
if ($DryRun) {
    Write-Info "(미리보기) 릴리스 $tagName 에 첨부: $($releaseFileNames -join ', ')"
    Write-Info '(미리보기) 설명:'
    $releaseNotes -split "`n" | ForEach-Object { Write-Info "  $_" }
    exit 0
}

$releasePageUrl = "https://github.com/$RepoSlug/releases/tag/$tagName"
$useGitHubCli = $false
if (Get-Command gh -ErrorAction SilentlyContinue) {
    & gh auth status --hostname github.com *> $null
    if ($LASTEXITCODE -eq 0) { $useGitHubCli = $true }
    else { Write-Info 'gh 가 설치돼 있지만 로그인돼 있지 않아 토큰으로 등록합니다(로그인: gh auth login).' }
}

if ($useGitHubCli) {
    $notesFile = Write-TempUtf8 'notes' $releaseNotes
    & gh release view $tagName --repo $RepoSlug *> $null
    if ($LASTEXITCODE -eq 0) {
        Write-Info '같은 버전 릴리스가 있어 설명을 고치고 파일을 새로 올립니다.'
        & gh release edit $tagName --repo $RepoSlug --title $releaseTitle --notes-file $notesFile
        if ($LASTEXITCODE -ne 0) { Stop-Release 'gh release edit 실패' }
        & gh release upload $tagName @releaseFilePaths --repo $RepoSlug --clobber
        if ($LASTEXITCODE -ne 0) { Stop-Release 'gh release upload 실패' }
    }
    else {
        & gh release create $tagName @releaseFilePaths --repo $RepoSlug --title $releaseTitle --notes-file $notesFile --verify-tag
        if ($LASTEXITCODE -ne 0) { Stop-Release 'gh release create 실패' }
    }
    Remove-Item -LiteralPath $notesFile -Force -ErrorAction SilentlyContinue
}
else {
    $apiToken = $env:GITHUB_TOKEN
    if (-not $apiToken) { $apiToken = $env:GH_TOKEN }
    if (-not $apiToken) {
        Write-Info '릴리스 등록에 GitHub 토큰이 필요합니다(이번 실행에만 쓰고 저장하지 않음).'
        Write-Info '만드는 곳: https://github.com/settings/personal-access-tokens/new'
        Write-Info "  Repository access → Only select repositories → $($RepoSlug.Split('/')[1])"
        Write-Info '  Permissions → Contents → Read and write'
        $secureToken = Read-Host '    토큰 붙여넣기' -AsSecureString
        $tokenPointer = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secureToken)
        try { $apiToken = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($tokenPointer) }
        finally { [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($tokenPointer) }
        if (-not $apiToken) { Stop-Release '토큰을 입력하지 않아 릴리스 등록을 멈춥니다(커밋·푸시·태그는 끝남).' }
    }
    $apiHeaders = @{ Authorization = "Bearer $($apiToken.Trim())"; 'X-GitHub-Api-Version' = '2022-11-28' }

    function Invoke-GitHubApi([string]$httpMethod, [string]$requestUri, $requestBody = $null, [string]$uploadFile = '') {
        $requestParameters = @{
            Method = $httpMethod; Uri = $requestUri; Headers = $apiHeaders
            UserAgent = 'Danpung-Only-WiFidriver-release'; TimeoutSec = 1800; ErrorAction = 'Stop'
        }
        if ($null -ne $requestBody) {
            $requestParameters.Body        = $utf8NoBom.GetBytes(($requestBody | ConvertTo-Json -Depth 5))
            $requestParameters.ContentType = 'application/json; charset=utf-8'
        }
        if ($uploadFile) {
            $requestParameters.InFile      = $uploadFile
            $requestParameters.ContentType = 'application/zip'
        }
        return Invoke-RestMethod @requestParameters
    }
    function Get-HttpStatus($errorRecord) { try { return [int]$errorRecord.Exception.Response.StatusCode } catch { return 0 } }
    function Stop-ApiError([string]$actionName, $errorRecord) {
        $statusCode = Get-HttpStatus $errorRecord
        $reason = switch ($statusCode) {
            401     { '토큰이 틀렸거나 만료됐습니다.' }
            403     { '토큰 권한이 부족합니다(Contents: Read and write 필요).' }
            404     { '저장소를 찾지 못했습니다 — 토큰의 Repository access 에 이 저장소가 있는지 확인하세요.' }
            422     { "GitHub 가 요청을 거절했습니다: $($errorRecord.ErrorDetails.Message)" }
            default { "$($errorRecord.Exception.Message) $($errorRecord.ErrorDetails.Message)" }
        }
        Stop-Release "$actionName 실패 (HTTP $statusCode): $reason"
    }

    $releaseApi = "$ApiBase/repos/$RepoSlug/releases"
    $existingRelease = $null
    try { $existingRelease = Invoke-GitHubApi 'GET' "$releaseApi/tags/$tagName" }
    catch { if ((Get-HttpStatus $_) -ne 404) { Stop-ApiError '릴리스 확인' $_ } }

    if ($existingRelease) {
        Write-Info '같은 버전 릴리스가 있어 설명을 고치고 파일을 새로 올립니다.'
        try { $targetRelease = Invoke-GitHubApi 'PATCH' "$releaseApi/$($existingRelease.id)" @{ name = $releaseTitle; body = $releaseNotes } }
        catch { Stop-ApiError '릴리스 설명 고치기' $_ }
        foreach ($oldAsset in @($existingRelease.assets)) {
            if ($oldAsset -and ($releaseFileNames -contains $oldAsset.name)) {
                try { Invoke-GitHubApi 'DELETE' "$releaseApi/assets/$($oldAsset.id)" | Out-Null }
                catch { Stop-ApiError "예전 첨부 파일 지우기($($oldAsset.name))" $_ }
            }
        }
    }
    else {
        $newRelease = @{ tag_name = $tagName; name = $releaseTitle; body = $releaseNotes; draft = $false; prerelease = $false }
        try { $targetRelease = Invoke-GitHubApi 'POST' $releaseApi $newRelease }
        catch { Stop-ApiError '릴리스 만들기' $_ }
    }

    for ($fileIndex = 0; $fileIndex -lt $releaseFilePaths.Count; $fileIndex++) {
        $assetName = $releaseFileNames[$fileIndex]
        $assetSize = [math]::Round((Get-Item -LiteralPath $releaseFilePaths[$fileIndex]).Length / 1MB, 1)
        Write-Info "올리는 중: $assetName ($assetSize MB)"
        $uploadUri = "$UploadBase/repos/$RepoSlug/releases/$($targetRelease.id)/assets?name=$([uri]::EscapeDataString($assetName))"
        try { Invoke-GitHubApi 'POST' $uploadUri $null $releaseFilePaths[$fileIndex] | Out-Null }
        catch { Stop-ApiError "파일 올리기($assetName)" $_ }
    }
    if ($targetRelease.html_url) { $releasePageUrl = $targetRelease.html_url }
}

Write-Step '완료'
Write-Info "릴리스: $releasePageUrl"
exit 0
