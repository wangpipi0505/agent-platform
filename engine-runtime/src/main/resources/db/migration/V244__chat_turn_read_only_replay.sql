-- Bind the historical source to the durable reservation so that retries keep their execution mode.
ALTER TABLE engine.chat_turn ADD COLUMN read_only_replay_of varchar(64);