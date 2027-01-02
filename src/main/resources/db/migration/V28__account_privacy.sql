-- NULL never authorizes collecting a pre-link day. Existing accounts do not opt in.
ALTER TABLE broker_accounts ADD COLUMN history_consent_at timestamptz;
ALTER TABLE broker_accounts ADD CONSTRAINT broker_account_owner_id UNIQUE (user_id, id);

-- Only optional activity and its derived results belong here. A result can depend on several choices.
-- No events are collected automatically. Neither execution records nor personal memos use this table.
CREATE TABLE optional_activity_records (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    broker_account_id bigint,
    source_kinds text[] NOT NULL CHECK (cardinality(source_kinds) > 0
        AND source_kinds <@ ARRAY['views', 'acts', 'asks'] AND array_position(source_kinds, NULL) IS NULL),
    record_type text NOT NULL CHECK (record_type IN ('EVENT', 'ANALYSIS')),
    payload jsonb NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY (user_id, broker_account_id) REFERENCES broker_accounts(user_id, id) ON DELETE CASCADE
);
CREATE INDEX optional_activity_owner ON optional_activity_records (user_id, broker_account_id);

CREATE FUNCTION check_optional_activity() RETURNS trigger
LANGUAGE plpgsql SET search_path FROM CURRENT AS $$
BEGIN
    -- Serialize ingestion with consent withdrawal, including delayed events.
    PERFORM 1 FROM users WHERE id = NEW.user_id AND status = 'ACTIVE' FOR SHARE;
    IF NOT FOUND OR NOT NEW.source_kinds <@ ARRAY(
        SELECT kind::text FROM user_consents
        -- A connection without a configured version cannot authorize collection.
        WHERE user_id = NEW.user_id AND version = NULLIF(current_setting('stock.terms_version', true), '')
            AND accepted AND decided_at <= NEW.created_at
    ) THEN
        RAISE EXCEPTION 'Optional activity consent required' USING ERRCODE = '23514';
    END IF;
    IF NEW.broker_account_id IS NOT NULL THEN
        PERFORM 1 FROM broker_accounts WHERE user_id = NEW.user_id AND id = NEW.broker_account_id
            AND broker = 'KIS' AND NOT is_mock AND disconnected_at IS NULL FOR SHARE;
        IF NOT FOUND THEN
            RAISE EXCEPTION 'Active account required' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER optional_activity_consent BEFORE INSERT OR UPDATE ON optional_activity_records
    FOR EACH ROW EXECUTE FUNCTION check_optional_activity();
