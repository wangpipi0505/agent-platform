-- A navigation-only reference. The independent dispatcher still receives a NULL execution session_id.
ALTER TABLE engine.task ADD COLUMN origin_chat_id varchar(64)
    REFERENCES engine.chat_session(public_id) ON DELETE SET NULL;
