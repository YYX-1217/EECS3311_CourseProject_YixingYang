param(
    [ValidateSet('All', 'Build', 'Preflight', 'Replay', 'Budget', 'Official')]
    [string]$Section = 'All'
)
$ErrorActionPreference = 'Stop'
$evidence = Join-Path $PSScriptRoot 'evidence/local/final'
$replay = Get-Content -LiteralPath (Join-Path $evidence 'public-replay.json') -Raw | ConvertFrom-Json
$jarHash = (Get-FileHash -LiteralPath (Join-Path $PSScriptRoot 'course-demo/my-agent.jar')).Hash
if ($jarHash -ne $replay.jar_sha256) { throw 'Evidence belongs to a different JAR build.' }

'EECS3311 Stage 3  |  Local verification'
'=' * 88
"Stage 2 Git SHA  $($replay.stage2_revision)"
"Stage 3 source   $($replay.stage3_source_sha256)"
"JAR SHA-256      $($replay.jar_sha256)"
''
if ($Section -in 'All', 'Build') {
    'ENVIRONMENT, CLEAN BUILD AND EXECUTABLE JAR'
    Get-Content -LiteralPath (Join-Path $evidence 'build-summary.txt')
    ''
}
if ($Section -in 'All', 'Preflight') {
    'OFFLINE DOCKER PREFLIGHT AND TOOL TELEMETRY'
    Get-Content -LiteralPath (Join-Path $evidence 'docker-summary.txt')
    ''
}
if ($Section -in 'All', 'Replay') {
    'LOCAL RETEST OF THE TEN ORIGINAL CASES'
    $replay.cases | Select-Object @{Name='Case';Expression={'{0:D2}' -f [int]$_.case}},
        run_id, local_checks, coverage, @{Name='Historical Judge';Expression={$_.historical_judge}} |
        Format-Table -AutoSize | Out-String -Width 112
    Get-Content -LiteralPath (Join-Path $evidence 'protocol-summary.txt')
}
if ($Section -in 'All', 'Budget') {
    'BUDGET VALIDATION AND STATE'
    $checks = Get-Content -LiteralPath (Join-Path $evidence 'budget-regressions.json') -Raw | ConvertFrom-Json
    $checks.previews | Select-Object request,
        @{Name='Decision';Expression={($_.events | Where-Object kind -eq 'plan_decision').outcome}} |
        Format-Table -AutoSize | Out-String -Width 105
}
if ($Section -in 'All', 'Official') {
    'HOSTED KUMA'
    $official = Get-Content -LiteralPath (Join-Path $evidence 'official-status.json') -Raw | ConvertFrom-Json
    "New invocations  $($official.invocations)"
    "Reports ready    $($official.reports_ready)"
    "Observed status  $($official.status)"
    if ($official.detail) { $official.detail }
    if ($official.cases) {
        "Evaluated source $($official.evaluated_stage3_source_sha256)"
        "Revised source   $($official.corrected_stage3_source_sha256)"
        $official.cases | Select-Object slot, run_id, inputs, judge_status |
            Format-Table -AutoSize | Out-String -Width 112
        foreach ($case in $official.cases) {
            "Case $($case.slot) local follow-up: $($case.local_result)"
        }
    }
}

