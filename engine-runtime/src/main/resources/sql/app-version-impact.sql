-- A missing version row means no attributable runtime observation. A NULL counter means
-- an unresolved fact could change that count. One statement observes a single MVCC snapshot.
with scope(tenant, app) as (values (cast(? as text), cast(? as text))),
sessions as (
    select s.public_id, s.principal_id, s.snapshot->'versionNo' as ver
    from engine.chat_session s, scope
    where s.tenant_id=scope.tenant and s.app_code=scope.app and s.origin<>'TASK_INTERNAL'
      and not jsonb_exists(s.snapshot, 'evaluationConversation')
),
runs as (
    select r.id, r.public_id, r.principal_id, r.trigger_type, r.status, r.snapshot->'versionNo' as ver
    from engine.run r, scope
    where r.tenant_id=scope.tenant and r.app_code=scope.app and r.trigger_type in ('CHAT','TASK','PLAN_LOCAL')
),
versions as (
    select ver,
           case when jsonb_typeof(ver)='number' and ver::text ~ '^[1-9][0-9]{0,9}$'
                then case when ver::text::bigint <= 2147483647 then ver::text::int end end as version_no
    from (select ver from sessions union select ver from runs) evidence
),
session_state as (
    select s.public_id, s.ver,
           bool_or(r.status in ('PENDING','RUNNING','WAITING_STEP','WAITING_APPROVAL','WAITING_EXTERNAL')) as active,
           bool_or(t.session_id is not null and r.id is null) as unresolved
    from sessions s
    left join engine.chat_turn t on t.session_id=s.public_id and t.interruption_reason is null
    left join runs r on r.public_id=t.run_public_id and r.principal_id=s.principal_id and r.trigger_type='CHAT'
    group by s.public_id, s.ver
),
call_state as (
    select r.ver, c.status,
           -- Deduplicate by call ID. An absent/ambiguous historical contract cannot prove read or write.
           (select case when count(*)=1 then
                       case when bool_and(tool#>'{execution,readonly}'='false'::jsonb
                                          and jsonb_typeof(tool#>'{execution,sideEffect}')='boolean') then 'WRITE'
                            when bool_and(tool#>'{execution,readonly}'='true'::jsonb
                                          and tool#>'{execution,sideEffect}'='false'::jsonb) then 'READ' end end
            from jsonb_array_elements(case when jsonb_typeof(source.snapshot#>'{config,tools}')='array' then source.snapshot#>'{config,tools}' else '[]'::jsonb end) tool
            where tool->>'code'=c.skill_code and tool->>'skillVersionId'=c.skill_version_id::text
              and tool->>'contractDigest'=c.skill_contract_sha256) as kind
    from runs r join engine.tool_call c on c.run_id=r.id and not c.is_mock
    join engine.run source on source.id=c.run_id
    where c.status in ('REGISTERED','SUBMITTED','EXECUTING','UNKNOWN')
      -- REGISTERED has never dispatched. Claim requires a RUNNING run and node lease.
      and not (c.status='REGISTERED' and r.status in ('SUCCEEDED','FAILED','CANCELLED'))
),
facts as (
    select ver, (active is true)::int as sessions, 0 as writes,
           (unresolved and active is not true) as session_unknown, false as write_unknown from session_state
    union all
    select ver, 0, (kind='WRITE' and status<>'UNKNOWN')::int, false,
           kind is null or (kind='WRITE' and status='UNKNOWN') from call_state
),
counts as (
    select v.version_no, sum(f.sessions) as sessions, sum(f.writes) as writes,
           bool_or(f.session_unknown) as session_unknown, bool_or(f.write_unknown) as write_unknown
    from facts f left join versions v on v.ver=f.ver group by v.version_no
)
select v.version_no,
       case when not (coalesce(c.session_unknown,false) or coalesce(u.session_unknown,false) or coalesce(u.sessions,0)>0)
            then coalesce(c.sessions,0) end as active_sessions,
       case when not (coalesce(c.write_unknown,false) or coalesce(u.write_unknown,false) or coalesce(u.writes,0)>0)
            then coalesce(c.writes,0) end as pending_writes
from versions v left join counts c on c.version_no=v.version_no left join counts u on u.version_no is null
where v.version_no is not null order by v.version_no
