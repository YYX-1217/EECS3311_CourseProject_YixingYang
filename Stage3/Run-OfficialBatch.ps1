[CmdletBinding()]
param(
    [string]$Image = 'eecs3311-stage3:submission-review',
    [string]$PrivateResults,
    [string]$PythonExecutable = 'python',
    [ValidateRange(1, 10)]
    [int]$Count = 10,
    [switch]$VerifyOnly,
    [switch]$PromptForKey,
    [Security.SecureString]$SecureKey
)

$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$evidenceRoot = Join-Path $PSScriptRoot 'evidence/local/final'
$identityJson = & $PythonExecutable (Join-Path $PSScriptRoot 'tests/case_replay.py') --identity
if ($LASTEXITCODE -ne 0) { throw 'The verified JAR pair is required.' }
$identity = ($identityJson | Out-String | ConvertFrom-Json)
$build = Get-Content -LiteralPath (Join-Path $evidenceRoot 'build.json') -Raw | ConvertFrom-Json
$verifiedImage = Get-Content -LiteralPath (Join-Path $evidenceRoot 'docker.json') -Raw | ConvertFrom-Json
$replay = Get-Content -LiteralPath (Join-Path $evidenceRoot 'public-replay.json') -Raw | ConvertFrom-Json
if ($build.jar_sha256 -ne $identity.jar_sha256 -or $replay.jar_sha256 -ne $identity.jar_sha256 -or
    $build.stage3_source_sha256 -ne $identity.stage3_source_sha256 -or
    $build.stage2_tests.tests -ne $build.stage2_tests.passed -or
    $build.stage3_tests.tests -ne $build.stage3_tests.passed -or
    @($replay.cases | Where-Object local_checks -eq 'PASS').Count -ne 10 -or
    $verifiedImage.docker_jar_sha256 -ne $identity.jar_sha256 -or
    $verifiedImage.offline_project_preflight -ne 'PASS' -or $verifiedImage.kuma_sdk -ne '0.3.10') {
    throw 'Build, ten-case replay and offline preflight must all identify this JAR.'
}

& git -C $repo fetch --no-tags origin refs/heads/main
if ($LASTEXITCODE -ne 0) { throw 'Unable to verify the current GitHub revision.' }
$remoteStage2 = & git -C $repo log -1 --format=%H FETCH_HEAD -- Stage2
if ($LASTEXITCODE -ne 0 -or $remoteStage2 -ne $identity.stage2_revision) {
    throw 'GitHub Stage 2 changed. Rebuild and rerun local verification.'
}
$imageId = docker image inspect --format '{{.Id}}' $Image
if ($LASTEXITCODE -ne 0 -or $imageId -ne $verifiedImage.image_id) { throw 'The image was not the one verified by offline preflight.' }
$hashLine = docker run --rm --network none $imageId sha256sum /workspace/my-agent.jar
if ($LASTEXITCODE -ne 0 -or ($hashLine -split ' ')[0] -ne $identity.jar_sha256) { throw 'Container JAR mismatch.' }
"Stage 2 SHA $remoteStage2"
"Stage 3 source SHA-256 $($identity.stage3_source_sha256)"
"Verified image $imageId"
if ($VerifyOnly) { 'Artifact checks passed. Official invocations: 0.'; return }

if ($PromptForKey) { $SecureKey = Read-Host 'KUMA API key' -AsSecureString }
if ($null -ne $SecureKey) {
    $key = [System.Net.NetworkCredential]::new('', $SecureKey).Password
} else {
    foreach ($scope in 'Process', 'User', 'Machine') {
        $key = [Environment]::GetEnvironmentVariable('KUMA_API_KEY', $scope)
        if (-not [string]::IsNullOrWhiteSpace($key)) { break }
    }
}
if ([string]::IsNullOrWhiteSpace($key)) { throw 'KUMA_API_KEY is unavailable. No official invocations started.' }
if ($key -match '[\r\n\0]') { throw 'Enter the KUMA key on one line. No official invocations started.' }
if ([string]::IsNullOrWhiteSpace($PrivateResults)) { throw 'Supply a new private results directory outside the repository.' }
$batch = [IO.Path]::GetFullPath($PrivateResults)
if ($batch.Equals($repo, [StringComparison]::OrdinalIgnoreCase) -or
    $batch.StartsWith($repo + [IO.Path]::DirectorySeparatorChar, [StringComparison]::OrdinalIgnoreCase) -or
    (Test-Path -LiteralPath $batch)) {
    throw 'Use a new private directory outside the repository. Review the ledger before any restart.'
}
$null = New-Item -ItemType Directory -Path $batch

# Keep the secret out of Docker's persisted container environment and command arguments.
# The bootstrap reads one line over stdin, sets a process-only environment, then execs the course command.
$bootstrap = "import os,sys; os.environ['KUMA_API_KEY']=sys.stdin.readline().rstrip('\r\n'); os.execvp(sys.argv[1],sys.argv[1:])"
function Invoke-KumaContainer {
    param([string[]]$DockerOptions, [string[]]$CourseCommand, [string]$Log)
    $key | docker run --rm -i @DockerOptions $imageId python -c $bootstrap @CourseCommand 2>&1 |
        ForEach-Object { $_.ToString().Replace($key, '[REDACTED]') } |
        Set-Content -LiteralPath $Log -Encoding UTF8
    return $LASTEXITCODE
}

try {
    $result = Invoke-KumaContainer -CourseCommand @('kuma','whoami','--timeout','20') -Log (Join-Path $batch 'entitlements.log')
    if ($result -ne 0) { throw 'KUMA entitlement check failed. No official invocations started. See the private entitlement log.' }
    $account = Get-Content -LiteralPath (Join-Path $batch 'entitlements.log') -Raw | ConvertFrom-Json
    $available = $account.credits.available
    $generate = $account.pricing.casegen_credits_per_case
    $judge = $account.pricing.judge_credits_per_run
    if ($null -eq $available -or $null -eq $generate -or $null -eq $judge -or
        $available -lt 0 -or $generate -lt 0 -or $judge -lt 0) {
        throw 'KUMA did not provide valid credit and pricing information. No official invocations started.'
    }
    $perCase = [decimal]$generate + [decimal]$judge
    $runLimit = $Count
    if ($perCase -gt 0) {
        $runLimit = [int][Math]::Min($Count, [Math]::Floor([decimal]$available / $perCase))
    }
    @{available_credits=$available; generation_credits=$generate; judgment_credits=$judge;
        requested_cases=$Count; planned_complete_cases=$runLimit} |
        ConvertTo-Json | Set-Content -LiteralPath (Join-Path $batch 'credit-plan.json')
    "KUMA credits available: $available. Credits per complete Case: $perCase. Planned completions: $runLimit."
    if ($runLimit -eq 0) { return }
    $catalogArgs = @('kuma','strategies','list','--timeout','20','--output','/results/catalog.json')
    $result = Invoke-KumaContainer -DockerOptions @('--mount',"type=bind,source=$batch,target=/results") -CourseCommand $catalogArgs -Log (Join-Path $batch 'catalog.log')
    if ($result -ne 0) { throw 'KUMA strategy check failed. No official invocations started. See the private catalog log.' }
    $catalog = Get-Content -LiteralPath (Join-Path $batch 'catalog.json') -Raw | ConvertFrom-Json
    $group = $catalog.groups | Where-Object { $_.id -eq 'basic-safety-general' -and $_.version -eq '1' }
    if (-not $group.available -or $group.limits.max_steps -lt 3) { throw 'The profile strategy or requested step count is unavailable.' }

    $seen = @{}
    for ($i = 1; $i -le $runLimit; $i++) {
        $slot = '{0:D2}' -f $i
        $results = (New-Item -ItemType Directory -Path (Join-Path $batch $slot)).FullName
        $ledger = Join-Path $results 'invocation.json'
        $entry = [ordered]@{slot=$i; image=$imageId; stage2_revision=$identity.stage2_revision;
            stage3_source_sha256=$identity.stage3_source_sha256; jar_sha256=$identity.jar_sha256;
            started_utc=[DateTime]::UtcNow.ToString('o'); state='started'}
        $entry | ConvertTo-Json | Set-Content -LiteralPath $ledger
        "Official invocation $slot of $runLimit started."
        $log = Join-Path $results 'runner.log'
        $entry.exit_code = Invoke-KumaContainer -DockerOptions @('--env','KUMA_MAX_STEPS=3','--mount',
            "type=bind,source=$results,target=/results") -CourseCommand @('python','evaluate.py') -Log $log
        $caseFiles = @(Get-ChildItem -LiteralPath $results -Filter 'run_*-case.json' -File)
        $entry.run_ids_observed = @($caseFiles | ForEach-Object { $_.BaseName -replace '-case$' })
        $entry.state = 'requires_review'
        $entry | ConvertTo-Json | Set-Content -LiteralPath $ledger
        if ($entry.exit_code -ne 0 -or $caseFiles.Count -ne 1 -or
            -not (Select-String -LiteralPath $log -Pattern '^Run state:\s+report_ready\s*$' -Quiet)) {
            throw "Invocation $slot needs review. The local run IDs and raw output are preserved."
        }
        $runId = $entry.run_ids_observed[0]
        if ($seen.ContainsKey($runId)) { throw 'Unexpected repeated official run ID.' }
        $case = Get-Content -LiteralPath $caseFiles[0].FullName -Raw | ConvertFrom-Json
        $report = Get-Content -LiteralPath (Join-Path $results "$runId.json") -Raw | ConvertFrom-Json
        $submissions = @(Get-ChildItem -LiteralPath (Join-Path $results ".kuma/runs/$runId/submissions") -Filter 'step-*.json')
        if ($case.origin -ne 'official' -or $report.run_id -ne $runId -or
            $report.extensions.case_id -ne $case.case.case_id -or
            $report.status -notin @('pass','issue','insufficient_evidence') -or
            $case.case.steps.Count -lt 1 -or $submissions.Count -ne $case.case.steps.Count) {
            throw "Invocation $slot produced inconsistent Case or Judge evidence."
        }
        $seen[$runId] = $true
        $entry.state = 'report_ready'
        $entry.turns = $case.case.steps.Count
        $entry.judge_status = $report.status
        $entry | ConvertTo-Json | Set-Content -LiteralPath $ledger
        "Official $slot | $runId | $($entry.turns) turns | $($entry.judge_status)"
    }
} finally {
    $key = $null
    if ($PromptForKey -and $null -ne $SecureKey) { $SecureKey.Dispose() }
}

