# G2 밖에서만 수행하는 TEST-only Git 관측기다. 이번 보완에서는 실행하지 않는다.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$SourceCommit,
    [Parameter(Mandatory)][string]$RunId,
    [Parameter(Mandatory)][string]$PythonImage,
    [Parameter(Mandatory)][string]$ExpectedPythonSha256,
    [Parameter(Mandatory)][int]$ExpectedWindowsBuild,
    [Parameter(Mandatory)][string]$OwnedParent
)
$ErrorActionPreference = 'Stop'
$oldOptionalLocks = $env:GIT_OPTIONAL_LOCKS
try {
    $env:GIT_OPTIONAL_LOCKS = '0'
    if ($SourceCommit -cnotmatch '^[0-9a-f]{40}$' -or $RunId -cnotmatch '^[0-9a-f]{32}$' -or
        $ExpectedPythonSha256 -cnotmatch '^[0-9a-f]{64}$' -or $ExpectedWindowsBuild -lt 22000) { throw '사전 고정 인자가 다릅니다.' }
    $checkout = [IO.Path]::GetFullPath((Split-Path -Parent $PSScriptRoot))
    function Read-Git([string[]]$GitArgs) {
        $lines = & git --no-optional-locks -c core.fsmonitor=false -c core.untrackedCache=false -C $checkout @GitArgs
        if ($LASTEXITCODE -ne 0) { throw '읽기 전용 Git 관측에 실패했습니다.' }
        return ($lines -join "`n")
    }
    $readBudget = @{reservedBytes=[long]0}
    function Read-Bounded([string]$File) {
        $item = Get-Item -LiteralPath $File -Force
        # 최종 파일뿐 아니라 상위 reparse 경로도 거부한다. ACL/관리자 불변성 증명은 아니다.
        $part = $item
        while ($null -ne $part) {
            if (($part.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) { throw '재분석 경로는 지원하지 않습니다.' }
            $part = if ($part -is [IO.DirectoryInfo]) { $part.Parent } else { $part.Directory }
        }
        if ($item -isnot [IO.FileInfo] -or $item.Length -le 0 -or $item.Length -gt 4MB) { throw '사전검사 파일 한도 초과입니다.' }
        $length = [int]$item.Length
        # G1/image를 포함한 모든 읽기를 시작 전에 예약한다. EOF 확인1B도 상한에 포함한다.
        $reservation = [long]$length+1
        if ($readBudget.reservedBytes+$reservation -gt 16MB) { throw '사전검사 누적 읽기 한도 초과입니다.' }
        $readBudget.reservedBytes += $reservation
        $buffer = [byte[]]::new($length)
        $stream = [IO.File]::Open($item.FullName,[IO.FileMode]::Open,[IO.FileAccess]::Read,[IO.FileShare]::Read)
        try {
            $offset = 0
            while ($offset -lt $length) {
                $count = $stream.Read($buffer,$offset,$length-$offset)
                if ($count -le 0) { throw '사전검사 중 조기 EOF입니다.' }
                $offset += $count
            }
            if ($stream.ReadByte() -ne -1) { throw '사전검사 중 파일 크기가 바뀌었습니다.' }
        } finally { $stream.Dispose() }
        return ,$buffer
    }
    function Byte-Sha([byte[]]$Bytes) {
        $algorithm = [Security.Cryptography.SHA256]::Create()
        try { return ([BitConverter]::ToString($algorithm.ComputeHash($Bytes))).Replace('-', '').ToLowerInvariant() }
        finally { $algorithm.Dispose() }
    }
    # Git 관측보다 먼저 checkout 상위 경로를 검사한다. 이후 교체 race까지 배제하지는 못한다.
    $checkoutItem = Get-Item -LiteralPath $checkout -Force
    if ($checkoutItem -isnot [IO.DirectoryInfo]) { throw 'checkout 디렉터리를 확인하지 못했습니다.' }
    $part = $checkoutItem
    while ($null -ne $part) {
        if (($part.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) { throw 'checkout 재분석 경로는 지원하지 않습니다.' }
        $part = $part.Parent
    }
    $gitRoot = [IO.Path]::GetFullPath((Read-Git -GitArgs @('rev-parse','--show-toplevel')))
    if ($gitRoot -cne $checkout) { throw '관측 대상 checkout이 다릅니다.' }
    $files = @('g1_empty_job.py','g2_controller_contract.py','g2_job_list_contract.py',
        'g2_job_list_native.py','g2_lifecycle_contract.py','g2_marker_helper.py',
        'g2_safety_contract.py','g2_single_helper.py','g2_source_contract.py',
        'prepare_g2_source_preflight.ps1','windows_job_model.py')
    $beforeMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
    $headBefore = Read-Git -GitArgs @('rev-parse','--verify','HEAD')
    $statusBefore = Read-Git -GitArgs @('status','--porcelain=v1','--untracked-files=all','--ignore-submodules=none')
    if ($headBefore -cne $SourceCommit -or $statusBefore -ne '') { throw '소스 HEAD 또는 clean 조건 불일치입니다.' }
    $flags = Read-Git -GitArgs (@('ls-files','-v','--') + @($files | ForEach-Object { 'scripts/'+$_ }))
    if (($flags -split "`n").Count -ne $files.Count -or @($flags -split "`n" | Where-Object { -not $_.StartsWith('H ') }).Count) {
        throw '추적 파일 또는 index 관측 조건을 확인하지 못했습니다.'
    }
    $manifest = [ordered]@{}
    $canonical = ''
    $total = 0
    foreach ($name in $files) {
        $raw = Read-Bounded (Join-Path $PSScriptRoot $name)
        $total += $raw.Length
        if ($total -gt 12MB) { throw '사전검사 읽기 한도 초과입니다.' }
        $hash = Byte-Sha $raw
        $manifest[$name] = [ordered]@{bytes=$raw.Length;sha256=$hash}
        $canonical += "${name}:$($raw.Length):${hash}`n"
    }
    $g1 = [ordered]@{}
    foreach ($kind in @('receipt','summary')) {
        $name = "g1-empty-job-3e42d8c18fc74b989a9b3c3012bac4bb-${kind}.json"
        $raw = Read-Bounded (Join-Path $checkout ('docs/verification/'+$name))
        $total += $raw.Length
        $g1[$name] = Byte-Sha $raw
    }
    if ($g1['g1-empty-job-3e42d8c18fc74b989a9b3c3012bac4bb-receipt.json'] -cne 'ced11419ef1ef95c6ad3984841b7c28e0436b72433ad5002f84c4c731752129e' -or
        $g1['g1-empty-job-3e42d8c18fc74b989a9b3c3012bac4bb-summary.json'] -cne 'bf2edb458a32544be8cfe06eb63efe9f64a4a113e12c042a3ace973bb6ef4cd0') {
        throw '기존 G1 원장 hash가 다릅니다.'
    }
    $imageRaw = Read-Bounded $PythonImage
    $total += $imageRaw.Length
    if ($total -gt 16MB -or (Byte-Sha $imageRaw) -cne $ExpectedPythonSha256) { throw '실행 이미지 또는 읽기 한도 불일치입니다.' }
    $headAfter = Read-Git -GitArgs @('rev-parse','--verify','HEAD')
    $statusAfter = Read-Git -GitArgs @('status','--porcelain=v1','--untracked-files=all','--ignore-submodules=none')
    $afterMs = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
    if ($headAfter -cne $SourceCommit -or $statusAfter -ne '' -or $afterMs -lt $beforeMs -or $afterMs -ge $beforeMs+30000) {
        throw 'Git 또는 시각 관측이 달라졌습니다.'
    }
    $evidence = [ordered]@{schemaVersion=1;scope='EXTERNAL_GIT_SNAPSHOT_NOT_EXECUTION_APPROVAL';
        runId=$RunId;sourceCommit=$SourceCommit;headBefore=$headBefore;headAfter=$headAfter;
        statusBefore=$statusBefore;statusAfter=$statusAfter;checkoutToken=(Byte-Sha ([Text.Encoding]::UTF8.GetBytes($checkout)));
        observedBeforeMs=$beforeMs;observedAfterMs=$afterMs;expiresMs=($beforeMs+30000);
        pythonSha256=$ExpectedPythonSha256;windowsBuild=$ExpectedWindowsBuild;manifest=$manifest;
        manifestSha256=(Byte-Sha ([Text.Encoding]::ASCII.GetBytes($canonical)));g1=$g1}
    $parent = Get-Item -LiteralPath $OwnedParent -Force
    if ($parent -isnot [IO.DirectoryInfo] -or ($parent.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0 -or
        $parent.FullName.StartsWith($checkout+'\', [StringComparison]::OrdinalIgnoreCase) -or $parent.FullName -ieq $checkout) {
        throw '소유 사전검사 parent 조건이 다릅니다.'
    }
    $part = $parent
    while ($null -ne $part) {
        if (($part.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0) { throw '소유 parent의 재분석 경로는 지원하지 않습니다.' }
        $part = $part.Parent
    }
    $runRoot = Join-Path $parent.FullName ('g2-preflight-'+$RunId)
    if (Test-Path -LiteralPath $runRoot) { throw '기존 원장은 덮어쓰지 않습니다.' }
    [IO.Directory]::CreateDirectory($runRoot) | Out-Null
    # 사전 존재 검사와 mkdir 사이 race에서도 기존 marker를 덮어쓰지 않는다.
    $markerBytes = [Text.Encoding]::UTF8.GetBytes($RunId)
    $markerStream = [IO.File]::Open((Join-Path $runRoot '.g2-preflight-owned'),[IO.FileMode]::CreateNew,[IO.FileAccess]::Write,[IO.FileShare]::None)
    try { $markerStream.Write($markerBytes,0,$markerBytes.Length); $markerStream.Flush($true) } finally { $markerStream.Dispose() }
    $bytes = [Text.Encoding]::UTF8.GetBytes(($evidence | ConvertTo-Json -Depth 10 -Compress))
    if ($bytes.Length -gt 65536) { throw '증거 크기 상한을 넘었습니다.' }
    $stream = [IO.File]::Open((Join-Path $runRoot 'source-preflight.json'),[IO.FileMode]::CreateNew,[IO.FileAccess]::Write,[IO.FileShare]::None)
    try { $stream.Write($bytes,0,$bytes.Length); $stream.Flush($true) } finally { $stream.Dispose() }
    # 전체 경로나 명령행을 공개하지 않는다. 이 결과는 실행 승인도 native PASS도 아니다.
    [ordered]@{status='EXTERNAL_SOURCE_SNAPSHOT_ONLY';runId=$RunId;evidenceSha256=(Byte-Sha $bytes);
        manifestSha256=$evidence.manifestSha256;sourceFileCount=$files.Count;g2Runs=0} | ConvertTo-Json -Compress
} finally { $env:GIT_OPTIONAL_LOCKS = $oldOptionalLocks }
