-- Sessions: mutable, updated many times while charging, possibly out of order.
-- We store the merged document plus, per top-level field, the last_updated of the message
-- that last wrote it. That per-field clock is what makes the merge order-independent.
CREATE TABLE sessions (
    id             BIGSERIAL PRIMARY KEY,
    country_code   VARCHAR(2)  NOT NULL,
    party_id       VARCHAR(3)  NOT NULL,
    session_id     VARCHAR(36) NOT NULL,
    document       JSONB       NOT NULL,           -- merged OCPI Session object
    field_versions JSONB       NOT NULL,           -- { "kwh": "2026-...Z", "status": "..." }
    put_floor      TIMESTAMPTZ,                    -- newest full PUT seen; NULL = only PATCHes so far
    last_updated   TIMESTAMPTZ NOT NULL,
    status         VARCHAR(16),                    -- projections of document, for querying
    kwh            NUMERIC(18, 4),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT sessions_business_key UNIQUE (country_code, party_id, session_id)
);

-- CDRs: immutable. Once a CDR is stored it is never changed (corrections are new CDRs with a
-- new id). So idempotency is simple: same key + same content = duplicate, same key + different
-- content = conflict. The UNIQUE constraint is the single source of truth for "already billed".
CREATE TABLE cdrs (
    id                  BIGSERIAL PRIMARY KEY,
    country_code        VARCHAR(2)     NOT NULL,
    party_id            VARCHAR(3)     NOT NULL,
    cdr_id              VARCHAR(39)    NOT NULL,
    content_hash        VARCHAR(64)    NOT NULL,   -- SHA-256 of canonical JSON (minus last_updated)
    session_id          VARCHAR(36),
    currency            VARCHAR(3)     NOT NULL,
    total_energy        NUMERIC(18, 4) NOT NULL,
    total_cost_excl_vat NUMERIC(18, 4) NOT NULL,
    total_cost_incl_vat NUMERIC(18, 4),
    start_date_time     TIMESTAMPTZ    NOT NULL,
    end_date_time       TIMESTAMPTZ    NOT NULL,
    document            JSONB          NOT NULL,
    received_at         TIMESTAMPTZ    NOT NULL DEFAULT now(),
    CONSTRAINT cdrs_business_key UNIQUE (country_code, party_id, cdr_id)
);
CREATE INDEX cdrs_party_received_idx ON cdrs (country_code, party_id, received_at);
