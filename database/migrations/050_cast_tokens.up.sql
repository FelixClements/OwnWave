-- Cast tokens (docs/adr/0016): a TV or speaker that plays for an app cannot send
-- its device token, so the token of these is in the address of each song. They
-- are a table of their own, not a kind of session, so that no request but one
-- for a song or its cover can be made with them. Go (internal/auth) writes it.
-- They end with the session that asked for them: a sign-out, a revoked device
-- and a new password all delete that.
CREATE TABLE cast_tokens (
    token_hash TEXT PRIMARY KEY,
    session_id UUID NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    expires_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX idx_cast_tokens_session ON cast_tokens (session_id);
