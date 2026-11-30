alter table app.candidate_model_snapshot add column skill_refs jsonb
    check (skill_refs is null or jsonb_typeof(skill_refs) = 'array');
