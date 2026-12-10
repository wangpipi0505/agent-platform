# 本机 fixture。在同一 PowerShell 进程里跨重启保留登录与未使用短票。只写脱敏摘要。
param([Parameter(Mandatory)][string]$SessionId,[Parameter(Mandatory)][string]$TaskId)
$ErrorActionPreference='Stop'
if ($SessionId -notmatch '^s_[a-z0-9]+$' -or $TaskId -notmatch '^task-[a-z0-9]+$') {throw '标识格式不符'}
$g='http://127.0.0.1:18080'
$h=@{Authorization='Bearer '+(Invoke-RestMethod -Method Post "$g/auth/dev-token").data.accessToken}
function Snapshot {
  $s=Invoke-RestMethod "$g/v1/apps/ap-build-assistant/sessions/$SessionId" -Headers $h
  $t=Invoke-RestMethod "$g/v1/tasks/$TaskId" -Headers $h
  if ($s.data.messages.Count -lt 2 -or $t.data.state -ne 'SUCCEEDED') {throw '请选择已有消息的会话与成功任务'}
  $projection=[ordered]@{session=$s.data.sessionId;version=$s.data.versionNo;nextTurn=$s.data.nextTurn
    messages=$s.data.messages.Count;messageHash=[Convert]::ToHexString([Security.Cryptography.SHA256]::HashData(
      [Text.Encoding]::UTF8.GetBytes(($s.data.messages | Select-Object seq,role,content | ConvertTo-Json -Compress -Depth 40))))
    task=$t.data.taskId;state=$t.data.state;watermark=$t.data.eventWatermark;usage=($t.data.usage | Select-Object inputTokens,outputTokens,invocations,contextWindow)}
  [ordered]@{at=[DateTimeOffset]::Now;sessionTrace=$s.traceId;taskTrace=$t.traceId;projection=$projection}
}
$before=Snapshot
$key=[Net.NetworkCredential]::new('',((Get-Content -Raw .local/v07-embed-key.dpapi).Trim() | ConvertTo-SecureString)).Password
if (!$key.StartsWith('ApiKey ')) {$key='ApiKey '+$key}
$origin='http://127.0.0.1:18071'
$issue=Invoke-RestMethod "$g/embed/ticket" -Method Post -Headers @{Authorization=$key;Origin=$origin} -ContentType application/json -Body '{"appCode":"um-assistant","userId":"1","roles":["UM_ADMIN"],"attributes":{"region":["LOCAL"]}}'
if (!$issue.data.ticket) {throw '出票失败'}
$old=(Get-NetTCPConnection -LocalPort 18082 -State Listen).OwningProcess
Write-Host "等待本机引擎重启 $old"
$until=(Get-Date).AddSeconds(220)
do {
  Start-Sleep 2
  $new=(Get-NetTCPConnection -LocalPort 18082 -State Listen -ErrorAction SilentlyContinue).OwningProcess
  if ((Get-Date) -gt $until) {throw '等待重启超时'}
} until ($new -and $new -ne $old)
Start-Sleep 4
$after=Snapshot
if (($before.projection | ConvertTo-Json -Depth 8) -cne ($after.projection | ConvertTo-Json -Depth 8)) {@($before,$after) | ConvertTo-Json -Depth 9 | Set-Content "$PSScriptRoot/restart-diff.json"; throw "重启前后快照不同"}
$read=Invoke-RestMethod "$g/v1/apps/um-assistant/input-schema" -Headers @{Authorization='Bearer '+$issue.data.ticket;Origin=$origin}
if ($read.code -ne 'OK') {throw '未使用票据首次读取失败'}
[ordered]@{oldPid=$old;newPid=$new;before=$before;after=$after;issueTrace=$issue.traceId;readTrace=$read.traceId;readCode=$read.code} |
  ConvertTo-Json -Depth 9 | Set-Content "$PSScriptRoot/restart.json" -Encoding utf8
