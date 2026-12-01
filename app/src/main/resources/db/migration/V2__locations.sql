-- Locations -> EVSEs -> Connectors, the OCPI charging-infrastructure tree.
-- Business key: (country_code, party_id, location_id). Surrogate BIGINT ids keep the
-- child foreign keys small and stable.
CREATE TABLE locations (
    id           BIGSERIAL PRIMARY KEY,
    country_code VARCHAR(2)   NOT NULL,
    party_id     VARCHAR(3)   NOT NULL,
    location_id  VARCHAR(36)  NOT NULL,
    publish      BOOLEAN      NOT NULL DEFAULT TRUE,
    name         VARCHAR(255),
    address      VARCHAR(45)  NOT NULL,
    city         VARCHAR(45)  NOT NULL,
    postal_code  VARCHAR(10),
    country      VARCHAR(3)   NOT NULL,
    latitude     VARCHAR(10)  NOT NULL,
    longitude    VARCHAR(11)  NOT NULL,
    time_zone    VARCHAR(255) NOT NULL,
    last_updated TIMESTAMPTZ  NOT NULL,
    CONSTRAINT locations_business_key UNIQUE (country_code, party_id, location_id)
);
-- The sender GET pages through one party's locations ordered by (last_updated, id).
CREATE INDEX locations_party_updated_idx ON locations (country_code, party_id, last_updated, id);

CREATE TABLE evses (
    id           BIGSERIAL PRIMARY KEY,
    location_pk  BIGINT      NOT NULL REFERENCES locations (id) ON DELETE CASCADE,
    uid          VARCHAR(36) NOT NULL,
    evse_id      VARCHAR(48),
    status       VARCHAR(16) NOT NULL,
    last_updated TIMESTAMPTZ NOT NULL,
    CONSTRAINT evses_business_key UNIQUE (location_pk, uid)
);

CREATE TABLE connectors (
    id                 BIGSERIAL PRIMARY KEY,
    evse_pk            BIGINT      NOT NULL REFERENCES evses (id) ON DELETE CASCADE,
    connector_id       VARCHAR(36) NOT NULL,
    standard           VARCHAR(32) NOT NULL,
    format             VARCHAR(8)  NOT NULL,
    power_type         VARCHAR(16) NOT NULL,
    max_voltage        INTEGER     NOT NULL,
    max_amperage       INTEGER     NOT NULL,
    max_electric_power INTEGER,
    last_updated       TIMESTAMPTZ NOT NULL,
    CONSTRAINT connectors_business_key UNIQUE (evse_pk, connector_id)
);
