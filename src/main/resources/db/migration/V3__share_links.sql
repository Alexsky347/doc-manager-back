-- Public links to a file: whoever has the token can read the file, until the link
-- expires or is revoked. Purging the file deletes its links.
CREATE TABLE share_links (
    id             UUID PRIMARY KEY,
    token          VARCHAR(64)  NOT NULL UNIQUE,
    owner          VARCHAR(255) NOT NULL,
    file_id        UUID         NOT NULL REFERENCES files (id) ON DELETE CASCADE,
    password_hash  VARCHAR(255),           -- null: no password
    expires_at     TIMESTAMPTZ,            -- null: never
    created_at     TIMESTAMPTZ  NOT NULL,
    download_count INTEGER      NOT NULL DEFAULT 0,
    last_access_at TIMESTAMPTZ
);

CREATE INDEX share_links_file ON share_links (file_id);
CREATE INDEX share_links_owner ON share_links (owner);
