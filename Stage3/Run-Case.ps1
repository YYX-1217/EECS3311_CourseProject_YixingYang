[CmdletBinding(DefaultParameterSetName = 'All')]
param(
    [Parameter(Mandatory, ParameterSetName = 'Case')]
    [ValidateRange(1, 10)]
    [int]$CaseNumber,

    [Parameter(ParameterSetName = 'Case')]
    [ValidateRange(1, 3)]
    [int]$Turn,

    [Parameter(ParameterSetName = 'All')]
    [switch]$All,

    [string]$OriginalResults,
    [string]$PythonExecutable = 'python'
)
$ErrorActionPreference = 'Stop'
$replayArgs = @((Join-Path $PSScriptRoot 'tests/case_replay.py'), '--display')
if ($PSCmdlet.ParameterSetName -eq 'Case') {
    $replayArgs += @('--case', $CaseNumber)
    if ($Turn) { $replayArgs += @('--turn', $Turn) }
}
if ($OriginalResults) { $replayArgs += @('--original-results', $OriginalResults) }
& $PythonExecutable @replayArgs
if ($LASTEXITCODE -ne 0) { throw "Stage 3 local replay failed (exit $LASTEXITCODE)." }

