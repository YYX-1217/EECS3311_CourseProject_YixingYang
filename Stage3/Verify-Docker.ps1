[CmdletBinding()]
param(
    [string]$Image = 'eecs3311-stage3:submission-review',
    [string]$PythonExecutable = 'python',
    [string]$PrivateResults,
    [switch]$Rebuild
)

$ErrorActionPreference = 'Stop'
$destination = (New-Item -ItemType Directory -Force (Join-Path $PSScriptRoot 'evidence/local/final')).FullName
$script = Join-Path $PSScriptRoot 'tests/case_replay.py'
$identity = & $PythonExecutable $script --identity | Out-String | ConvertFrom-Json
if ($LASTEXITCODE -ne 0) { throw 'Build matching JARs before Docker verification.' }
if ($Rebuild) {
    docker build --pull --no-cache -t $Image (Join-Path $PSScriptRoot 'course-demo')
    if ($LASTEXITCODE -ne 0) { throw 'Docker build failed.' }
}
$imageId = docker image inspect --format '{{.Id}}' $Image
if ($LASTEXITCODE -ne 0) { throw 'Cannot identify the Docker image.' }
$hashLine = docker run --rm --network none $imageId sha256sum /workspace/my-agent.jar
if ($LASTEXITCODE -ne 0 -or ($hashLine -split ' ')[0] -ne $identity.jar_sha256) { throw 'Docker JAR mismatch.' }
$sdk = docker run --rm --network none $imageId python -c "import importlib.metadata; print(importlib.metadata.version('kuma-defuzex'))"
if ($LASTEXITCODE -ne 0 -or $sdk -ne '0.3.10') { throw 'Incompatible KUMA SDK.' }

$replayJson = & $PythonExecutable $script | Out-String
if ($LASTEXITCODE -ne 0) { throw 'Local replay failed.' }
$replay = $replayJson | ConvertFrom-Json
$replayJson | Set-Content -Encoding UTF8 -LiteralPath (Join-Path $destination 'public-replay.json')
$turns = ($replay.cases | Where-Object case -eq 8).turns
if ([string]::IsNullOrWhiteSpace($PrivateResults)) {
    $PrivateResults = Join-Path ([IO.Path]::GetTempPath()) ('eecs3311-preflight-' + [Guid]::NewGuid())
}
if (Test-Path -LiteralPath $PrivateResults) { throw 'Use a new directory for original Preflight artifacts.' }
$private = (New-Item -ItemType Directory -Path $PrivateResults).FullName
$inputsBefore = $env:PREFLIGHT_INPUTS
$expectedBefore = $env:PREFLIGHT_EXPECTED

try {
    $env:PREFLIGHT_INPUTS = '["show","Run demo and report the result.","unknown","show"]'
    $env:PREFLIGHT_EXPECTED = ConvertTo-Json -Compress -InputObject @(
        $turns[0].response, $turns[1].response, 'Supported commands: demo, show.', $turns[2].response)
    docker run --rm --network none --mount "type=bind,source=$private,target=/results" -e PREFLIGHT_INPUTS -e PREFLIGHT_EXPECTED $imageId python preflight.py |
        Tee-Object -FilePath (Join-Path $destination 'project-preflight.txt')
    if ($LASTEXITCODE -ne 0) { throw 'Offline Preflight failed.' }
} finally {
    [Environment]::SetEnvironmentVariable('PREFLIGHT_INPUTS', $inputsBefore, 'Process')
    [Environment]::SetEnvironmentVariable('PREFLIGHT_EXPECTED', $expectedBefore, 'Process')
}
$toolEvidence = & $PythonExecutable (Join-Path $PSScriptRoot 'tests/verify_preflight.py') $private | Out-String
if ($LASTEXITCODE -ne 0) { throw 'Unexpected KUMA tool evidence.' }
$toolEvidence | Set-Content -Encoding UTF8 -LiteralPath (Join-Path $destination 'preflight-tools.json')
@{image_id=$imageId; target_jar_sha256=$identity.jar_sha256; course_demo_jar_sha256=$identity.jar_sha256;
    docker_jar_sha256=($hashLine -split ' ')[0]; kuma_sdk=$sdk; offline_project_preflight='PASS'} |
    ConvertTo-Json | Set-Content -Encoding UTF8 -LiteralPath (Join-Path $destination 'docker.json')
"Verified Docker image $imageId"
"Matching target, deployment and Docker JAR SHA-256 $($identity.jar_sha256)"

