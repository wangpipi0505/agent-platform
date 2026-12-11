-- Approval belongs to one immutable revision and digest. Older deployments did not record the actor.
create table app.assistant_experience_approval (
  tenant_id varchar(128) not null, app_code varchar(64) not null, experience_rev integer not null,
  declaration_sha256 char(64) not null, approved_by varchar(128), approved_at timestamptz,
  primary key(tenant_id,app_code,experience_rev),
  foreign key(tenant_id,app_code,experience_rev) references app.assistant_experience_revision(tenant_id,app_code,experience_rev) on delete cascade
);
-- Existing approval responses contain the exact revision at approval time; drafts merely listed inside a response are not approvals.
insert into app.assistant_experience_approval(tenant_id, app_code, experience_rev, declaration_sha256, approved_at)
select distinct on (r.tenant_id,r.app_code,r.experience_rev) r.tenant_id,r.app_code,r.experience_rev,r.declaration_sha256,w.created_at
from app.config_write_request w join app.assistant_experience_revision r on w.tenant_id=r.tenant_id and w.target=r.app_code
and w.response->>'experienceRev'=r.experience_rev::text
where w.operation='assistant-experience.approve' and w.response->>'status'='APPROVED'
and exists(select 1 from jsonb_array_elements(w.response->'revisions') item
where item->>'experienceRev'=r.experience_rev::text and item->>'declarationSha256'=r.declaration_sha256)
order by r.tenant_id,r.app_code,r.experience_rev,w.created_at;
-- Keep seeded/current approved heads compatible; do not guess who approved them.
insert into app.assistant_experience_approval(tenant_id,app_code,experience_rev,declaration_sha256)
select r.tenant_id,r.app_code,r.experience_rev,r.declaration_sha256
from app.assistant_experience e join app.assistant_experience_revision r using(tenant_id,app_code)
where r.experience_rev=e.current_rev and e.status='APPROVED' on conflict do nothing;
