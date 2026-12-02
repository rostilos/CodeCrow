ALTER TABLE workspace_member
    ADD COLUMN invite_token_hash varchar(64),
    ADD COLUMN invite_expires_at timestamptz;
