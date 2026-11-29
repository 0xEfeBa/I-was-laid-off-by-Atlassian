ALTER TABLE identity.personal_access_tokens DROP CONSTRAINT personal_access_tokens_user_id_name_key;

CREATE UNIQUE INDEX personal_access_tokens_active_name
    ON identity.personal_access_tokens (user_id, name)
    WHERE revoked_at IS NULL;
