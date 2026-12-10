# PowerShell 7, local V-07 fixture. Never serialize headers, claims or tokens.
$ErrorActionPreference = 'Stop'
$base = 'http://127.0.0.1:18080'
$origin = 'http://127.0.0.1:18071'
$secret = (Get-Content -Raw .local/v07-embed-key.dpapi).Trim() | ConvertTo-SecureString
$key = [Net.NetworkCredential]::new('', $secret).Password
if (!$key.StartsWith('ApiKey ')) { $key = 'ApiKey ' + $key }
$claims = '{"appCode":"um-assistant","userId":"1","roles":["UM_ADMIN"],"attributes":{"region":["LOCAL"]}}'
function Probe($method,$path,$auth,$source,$body) {
    $params = @{ Method=$method; Uri=$base+$path; Headers=@{Authorization=$auth; Origin=$source}
                 SkipHttpErrorCheck=$true; MaximumRedirection=0; TimeoutSec=15 }
    if ($body) { $params.ContentType='application/json'; $params.Body=$body }
    $r = Invoke-WebRequest @params
    $json = $null
    try { $json = $r.Content | ConvertFrom-Json } catch {}
    $script:rows += [ordered]@{ method=$method; path=$path; origin=$source; status=[int]$r.StatusCode
        code=$json.code; traceId=$json.traceId; cache=($r.Headers['Cache-Control'] -join ',') }
    return $json.data
}
$rows = @()
$null = Probe GET /embed/ticket $key $origin
$issue = Probe POST /embed/ticket $key $origin $claims
if (!$issue.ticket) { $rows | ConvertTo-Json; throw 'No ticket' }
$bearer = 'Bearer '+$issue.ticket
$path = '/v1/apps/um-assistant/input-schema'
$null = Probe GET $path $bearer $origin
$null = Probe GET $path $bearer $origin
# Fresh tickets keep the negative controls independent of the replay result.
$adminTicket = Probe POST /embed/ticket $key $origin $claims
$null = Probe GET /admin/apps ('Bearer '+$adminTicket.ticket) $origin
$originTicket = Probe POST /embed/ticket $key $origin $claims
$null = Probe GET $path ('Bearer '+$originTicket.ticket) 'http://localhost:15173'
$fresh = Probe POST /embed/ticket $key $origin $claims
$null = Probe GET $path ('Bearer '+$fresh.ticket) $origin
[ordered]@{ at=[DateTimeOffset]::Now.ToString('o'); expiresIn=$issue.expiresIn
    sameAsAccessToken=($issue.ticket -ceq $issue.accessToken); requests=$rows
} | ConvertTo-Json -Depth 5 | Set-Content -Encoding utf8 "$PSScriptRoot/probe.json"
if ($rows[1].status -ne 200 -or $rows[4].status -ne 200 -or $rows[6].status -ne 200 -or
    $rows[5].status -ne 403 -or $rows[7].code -ne 'INTEGRATION_SOURCE_NOT_ALLOWED') { throw 'Control failed' }
if ($rows[2].status -ne 200 -or $rows[3].status -ne 401 -or $rows[3].code -ne 'INTEGRATION_TICKET_EXPIRED' -or $rows[9].status -ne 200) { throw 'C-02 single-use assertion failed' }
