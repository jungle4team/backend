CREATE TABLE user_profiles (
    user_id bigint PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    nickname varchar(12) NOT NULL CHECK (btrim(nickname) <> ''),
    investment_style varchar(8) NOT NULL CHECK (investment_style IN ('단타','스윙','장투')),
    interests text[] NOT NULL DEFAULT '{}',
    registered_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE user_consents (
    user_id bigint NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    version varchar(32) NOT NULL,
    kind varchar(16) NOT NULL CHECK (kind IN ('svc','risk','views','acts','asks')),
    accepted boolean NOT NULL,
    decided_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, version, kind),
    CHECK (kind NOT IN ('svc','risk') OR accepted)
);
