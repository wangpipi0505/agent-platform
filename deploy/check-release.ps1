param(
    [Parameter(Mandatory=$true)][string]$EnvFile,
    [Uri]$GateBaseUri,
    [string]$EvidenceManifest,
    [string]$GateTokenFile
)
$ErrorActionPreference = 'Stop'
# Resolved Compose configuration can contain credentials. Keep it out of output.
$composeJson = & docker compose --env-file $EnvFile -f (Join-Path $PSScriptRoot 'compose.yaml') --profile acceptance --profile ops config --format json
if ($LASTEXITCODE -ne 0) { throw 'Compose configuration unresolved. Deployment check stopped.' }
$config = ($composeJson -join [Environment]::NewLine) | ConvertFrom-Json
$modes = @()
foreach ($entry in $config.services.PSObject.Properties) {
    $image = [string]$entry.Value.image
    if ($image -notmatch '^.+@sha256:[a-f0-9]{64}$' -or $image -match '@sha256:0{64}$') { throw "Explicit non-placeholder image digest required for $($entry.Name)." }
    if ($entry.Value.environment.AGENT_DEV_AUTH -and $entry.Value.environment.AGENT_DEV_AUTH -ne 'false') { throw 'dev-auth is forbidden.' }
    $mode = $entry.Value.environment.AGENT_RELEASE_GATE_MODE
    if (!$mode) { continue }
    if ($mode -notin 'DATA','STRICT','LEGACY') { throw "Invalid release gate mode for $($entry.Name)." }
    $modes += $mode
    if ($mode -eq 'LEGACY' -and $entry.Value.environment.AGENT_RELEASE_GATE -ne 'IAM_SCOPE_ACCEPTED') { throw 'Legacy IAM/service scope acceptance gate is blocked.' }
}
if (@($modes | Select-Object -Unique).Count -ne 1) { throw 'Release gate mode must agree across backend services.' }
if ($modes[0] -eq 'LEGACY') {
    Write-Output 'Legacy release configuration checks passed.'
    return
}
if (!$GateBaseUri -or !$GateBaseUri.IsAbsoluteUri -or
    ($GateBaseUri.Scheme -ne 'https' -and !($GateBaseUri.Scheme -eq 'http' -and $GateBaseUri.Host -in '127.0.0.1','[::1]')) -or
    $GateBaseUri.UserInfo -or $GateBaseUri.Query -or $GateBaseUri.Fragment -or $GateBaseUri.AbsolutePath -ne '/') {
    throw 'A trusted release gateway HTTPS origin is required.'
}
if (!$EvidenceManifest -or !$GateTokenFile) { throw 'Evidence manifest and scoped gateway credential file are required.' }
$sha = (Get-FileHash -LiteralPath $EvidenceManifest -Algorithm SHA256).Hash.ToLowerInvariant()
$token = (Get-Content -LiteralPath $GateTokenFile -Raw).Trim()
if ($token -cnotmatch '^[A-Za-z0-9._~-]{1,8192}$') { throw 'Gateway credential format is invalid.' }
try {
    $uri = [Uri]::new($GateBaseUri,'/admin/release-gate?scopeType=PLATFORM&scopeId=platform')
    $result = Invoke-RestMethod -Uri $uri -Method Get -Headers @{ Authorization = "Bearer $token" } -TimeoutSec 10 -MaximumRedirection 0
} catch {
    throw 'Release gate check failed at the trusted gateway.'
}
if ($result.code -cne 'OK' -or $result.data.state -cne 'RELEASABLE' -or
    $result.data.scope.type -cne 'PLATFORM' -or $result.data.scope.id -cne 'platform') {
    $reason = $result.data.reason
    if ($reason -cnotmatch '^(NO_RECORD|EXPIRED|REVOKED|DIGEST_MISMATCH)$') { $reason = 'AUTHORIZATION_UNAVAILABLE' }
    throw "Release gate blocked ($reason)."
}
if ($result.data.evidenceManifestSha256 -cne $sha) { throw 'Release gate blocked (DIGEST_MISMATCH).' }
Write-Output "Data release configuration checks passed for evidence $($sha.Substring(0,12))."
