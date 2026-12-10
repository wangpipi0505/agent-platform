# 从仓库根运行。只读本机联调库，逐次取回执独立计算，不输出提示词、参数或凭据。
param([string]$Psql = '.tools/postgresql-16.15/pgsql/bin/psql.exe')
$ErrorActionPreference='Stop'
$cfg=ConvertFrom-StringData ((Get-Content .env | Where-Object {$_ -match '^AGENT_DB_(USER|PASSWORD)='}) -join [Environment]::NewLine)
$old=$env:PGPASSWORD
try {
  $env:PGPASSWORD=$cfg.AGENT_DB_PASSWORD
  $rows=foreach($i in 1,2) {
    $api=Get-Content "$PSScriptRoot/task$i.json" -Raw | ConvertFrom-Json
    $id=$api.taskId
    if ($id -cnotmatch '^task-[a-z0-9]+$' -or $api.state -ne 'SUCCEEDED') {throw '任务标识或状态不符'}
    $sql=@"
select json_build_object('taskId',t.public_id,'state',t.state,
 'created',t.created_at,'updated',t.updated_at,'run',r.public_id,
 'invocation',m.id,'input',(m.response->'usage'->>'promptTokens')::int,
 'output',(m.response->'usage'->>'completionTokens')::int,'window',e.context_window)
from engine.task t join engine.task_step s on s.task_id=t.id
join engine.run r on r.id=s.run_id and r.tenant_id=t.tenant_id
join engine.model_invocation m on m.run_id=r.id
join model.entry e on e.id=(m.response->'actualModel'->>'modelEntryId')::bigint
where t.public_id='$id' and t.tenant_id='local-v12' order by m.id
"@
    $raw=& $Psql -X -At -v ON_ERROR_STOP=1 -h 127.0.0.1 -p 25432 -U $cfg.AGENT_DB_USER -d agent_platform_u01_e2e -c $sql
    if ($LASTEXITCODE) {throw '只读查询失败'}
    $db=@($raw | ForEach-Object {$_ | ConvertFrom-Json})
    if (!$db.Count -or $db.Count -ne $api.usage.invocations) {throw '回执数量不符'}
    foreach($r in $db) {
      if ($r.state -ne $api.state -or $null -eq $r.input -or $null -eq $r.output -or
          $r.window -le 0 -or $r.window -ne $api.usage.contextWindow) {throw '状态或模型回执不符'}
      foreach($key in 'created','updated') {
        if (([DateTimeOffset]$r.$key).ToUnixTimeMilliseconds() -ne ([DateTimeOffset]$api.$key).ToUnixTimeMilliseconds()) {throw "时间不符 $key"}
      }
    }
    $up=($db | Measure-Object input -Sum).Sum
    $down=($db | Measure-Object output -Sum).Sum
    if ($up -ne $api.usage.inputTokens -or $down -ne $api.usage.outputTokens) {throw '用量不符'}
    $ms=([DateTimeOffset]$db[0].updated).ToUnixTimeMilliseconds()-([DateTimeOffset]$db[0].created).ToUnixTimeMilliseconds()
    $sec=[Math]::Max(1.0,[Math]::Floor($ms/1000+0.5))
    $speed=[Math]::Max(1.0,[Math]::Floor($down/$sec+0.5))
    $pct=[Math]::Floor(100*($up+$down)/$db[0].window+0.5)
    if ($api.displayed -cne "↑$up tk · ↓$down tk · ≈$speed tk/s · 上下文 $pct%") {throw '页面与落库值不符'}
    [ordered]@{apiAndPage=$api; receipts=$db; durationMs=$ms}
  }
  $rows | ConvertTo-Json -Depth 7 | Set-Content "$PSScriptRoot/usage-db.json" -Encoding utf8
} finally { $env:PGPASSWORD=$old }
