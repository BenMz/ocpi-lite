-- A partner is another OCPI platform (a CPO or eMSP) we roam with.
CREATE TABLE partners (
    id             BIGSERIAL PRIMARY KEY,
    name           TEXT        NOT NULL,
    status         TEXT        NOT NULL CHECK (status IN ('PENDING', 'REGISTERED', 'UNREGISTERED')),
    versions_url   TEXT,                 -- their /versions URL, learned during the handshake
    outbound_token TEXT,                 -- token B: what WE send when calling THEM
    ocpi_version   TEXT,
    endpoints      JSONB,                -- their module endpoints for the negotiated version
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- One platform can represent several parties (country_code + party_id) in several roles.
CREATE TABLE partner_roles (
    partner_id    BIGINT     NOT NULL REFERENCES partners (id) ON DELETE CASCADE,
    country_code  VARCHAR(2) NOT NULL,
    party_id      VARCHAR(3) NOT NULL,
    role          TEXT       NOT NULL,
    business_name TEXT,
    PRIMARY KEY (partner_id, country_code, party_id, role)
);
-- A party/role can belong to only one connected platform.
CREATE UNIQUE INDEX partner_roles_party_role_uk ON partner_roles (country_code, party_id, role);

-- Tokens WE issued (A = one-time registration token, C = credentials token).
-- We only store a SHA-256 hash: a database leak doesn't leak usable credentials.
CREATE TABLE partner_tokens (
    token_hash VARCHAR(64) PRIMARY KEY,
    partner_id BIGINT      NOT NULL REFERENCES partners (id) ON DELETE CASCADE,
    kind       CHAR(1)     NOT NULL CHECK (kind IN ('A', 'C')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    revoked_at TIMESTAMPTZ
);
CREATE INDEX partner_tokens_partner_idx ON partner_tokens (partner_id);
