DROP INDEX IF EXISTS idx_listening_history_client;
ALTER TABLE listening_history DROP COLUMN IF EXISTS client_id;
