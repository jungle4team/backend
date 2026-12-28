-- Existing users and broker account FKs retain their IDs. V1 did not record consent.
ALTER TABLE users ADD COLUMN status varchar(16) NOT NULL DEFAULT 'PENDING'
    CHECK (status IN ('PENDING', 'ACTIVE', 'WITHDRAWN'));

CREATE TABLE social_accounts (
    provider varchar(30) NOT NULL,
    provider_user_id varchar(255) NOT NULL,
    user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    PRIMARY KEY (provider, provider_user_id)
);
CREATE INDEX social_accounts_user ON social_accounts(user_id);

INSERT INTO social_accounts (provider, provider_user_id, user_id)
SELECT provider, provider_user_id, id FROM users;

ALTER TABLE users DROP COLUMN provider, DROP COLUMN provider_user_id;
