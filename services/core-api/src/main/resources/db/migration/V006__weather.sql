-- Hourly air temperature per station and source, with provenance (module: ingestion; ADR-0018).
-- Both sources are kept; the view picks the effective value (Met Éireann measurement over Open-Meteo model).
CREATE TABLE weather_observation (
    station_id    TEXT NOT NULL REFERENCES weather_station (id),
    observed_at   TIMESTAMPTZ NOT NULL CHECK (extract(epoch FROM observed_at)::bigint % 3600 = 0),
    source        TEXT NOT NULL CHECK (source IN ('MET_EIREANN', 'OPEN_METEO')),
    air_temp_c    NUMERIC(5, 2) NOT NULL CHECK (air_temp_c BETWEEN -40 AND 50),
    product       TEXT NOT NULL,     -- e.g. 'hly3904.csv' or 'historical-forecast-api/v1/forecast'
    model         TEXT,              -- Open-Meteo model, e.g. 'ukmo_seamless'
    data_version  TEXT NOT NULL,     -- Last-Modified + SHA-256, or generationtime + request
    retrieved_at  TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (station_id, observed_at, source)
);

CREATE VIEW weather_observation_current AS
SELECT DISTINCT ON (station_id, observed_at)
       station_id, observed_at, air_temp_c, source, product, model, data_version
FROM weather_observation
ORDER BY station_id, observed_at, CASE source WHEN 'MET_EIREANN' THEN 1 ELSE 2 END;
