-- Late plays (issue #200, docs/adr/0014): a phone that was offline reports its
-- plays afterwards, and sends a report again when it got no answer.
--
-- The id is made by the client, so a play that is sent twice counts once. It is
-- unique per user only, as in listens: nobody can take or probe another user's
-- ids. Plays that are reported as they happen have none.
ALTER TABLE listening_history ADD COLUMN client_id UUID;
CREATE UNIQUE INDEX idx_listening_history_client ON listening_history (user_id, client_id)
    WHERE client_id IS NOT NULL;
