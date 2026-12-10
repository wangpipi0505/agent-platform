-- 本轮固定样本，只查关联键、字段存在性和状态，不导出业务参数、正文或凭据。
begin read only;
select a.app_code,a.version_no,a.draft_rev,a.eval_report_id,a.candidate_sha256,a.published_at
from app.app_version a where tenant_id='local-v12' and app_code='vc-publish-1796920104589' order by version_no;
select id,action,created_at from app.lifecycle_log
where tenant_id='local-v12' and app_code='vc-publish-1796920104589' order by id;
select r.public_id,c.id,c.skill_code,c.status,c.is_mock,
       jsonb_typeof(c.args) as args_type,jsonb_typeof(c.result) as result_type,
       (select string_agg(e.type,',' order by e.seq) from engine.run_event e where e.run_id=r.id) as events
from engine.tool_call c join engine.run r on r.id=c.run_id
where r.tenant_id='local-v12' and (c.id in (107,165,167) or r.id in (
 select s.run_id from engine.task_step s join engine.task t on t.id=s.task_id
 where t.public_id in ('task-5aabe463eda343198299','task-336de8543dc34082aa01')))
order by c.id;
commit;
