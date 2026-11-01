param(
    [string]$Path = (Join-Path (Split-Path $PSScriptRoot -Parent) '.env')
)

$ErrorActionPreference = 'Stop'
if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) {
    throw '.env 파일을 먼저 준비해야 합니다.'
}

$lineNumber = 0
foreach ($line in Get-Content -LiteralPath $Path -Encoding UTF8) {
    $lineNumber++
    if ([string]::IsNullOrWhiteSpace($line) -or $line.TrimStart().StartsWith('#')) { continue }
    if ($line -notmatch '^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=(.*)$') {
        throw ".env의 $lineNumber 번째 줄은 KEY=VALUE 형식이어야 합니다."
    }
    $variableName = $Matches[1]
    $variableValue = $Matches[2].Trim()
    if ($variableValue.Length -ge 2 -and
            (($variableValue.StartsWith('"') -and $variableValue.EndsWith('"')) -or
             ($variableValue.StartsWith("'") -and $variableValue.EndsWith("'")))) {
        $variableValue = $variableValue.Substring(1, $variableValue.Length - 2)
    }
    # 값을 실행하거나 확장하지 않고 현재 PowerShell 프로세스의 환경 변수로 전달한다.
    [Environment]::SetEnvironmentVariable($variableName, $variableValue, 'Process')
}
