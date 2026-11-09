-- Buildings, meters, weather stations and tariffs (module: buildings).

CREATE TABLE weather_station (
    id          TEXT PRIMARY KEY,                 -- e.g. 'cork-airport'
    name        TEXT NOT NULL,
    met_eireann_station_number INT NOT NULL UNIQUE,
    latitude    NUMERIC(8, 5) NOT NULL CHECK (latitude BETWEEN -90 AND 90),
    longitude   NUMERIC(8, 5) NOT NULL CHECK (longitude BETWEEN -180 AND 180)
);

CREATE TABLE building (
    id              UUID PRIMARY KEY,
    code            TEXT NOT NULL UNIQUE CHECK (code ~ '^[A-Z]{3}-[0-9]{2}$'),
    name            TEXT NOT NULL,
    eircode         TEXT,
    floor_area_m2   NUMERIC(10, 2) CHECK (floor_area_m2 > 0),
    latitude        NUMERIC(8, 5) NOT NULL CHECK (latitude BETWEEN -90 AND 90),
    longitude       NUMERIC(8, 5) NOT NULL CHECK (longitude BETWEEN -180 AND 180),
    station_id      TEXT NOT NULL REFERENCES weather_station (id),
    opening_time    TIME NOT NULL DEFAULT '08:00',
    closing_time    TIME NOT NULL DEFAULT '18:00',
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    version         BIGINT NOT NULL DEFAULT 0,
    CHECK (closing_time > opening_time)
);

CREATE TABLE meter (
    id                UUID PRIMARY KEY,
    building_id       UUID NOT NULL REFERENCES building (id),
    mprn              TEXT NOT NULL UNIQUE CHECK (mprn ~ '^[0-9]{11}$'),
    serial_number     TEXT,
    interval_minutes  INT NOT NULL DEFAULT 30 CHECK (interval_minutes = 30),
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX meter_building_idx ON meter (building_id);

CREATE TABLE tariff (
    id                      UUID PRIMARY KEY,
    building_id             UUID NOT NULL REFERENCES building (id),
    valid_from              DATE NOT NULL,
    valid_to                DATE,
    day_rate_eur_kwh        NUMERIC(8, 5) NOT NULL CHECK (day_rate_eur_kwh >= 0),
    night_rate_eur_kwh      NUMERIC(8, 5) NOT NULL CHECK (night_rate_eur_kwh >= 0),
    emission_factor_kg_kwh  NUMERIC(8, 5) NOT NULL CHECK (emission_factor_kg_kwh >= 0),
    CHECK (valid_to IS NULL OR valid_to > valid_from),
    UNIQUE (building_id, valid_from)
);
