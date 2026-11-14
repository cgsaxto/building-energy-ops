-- Demo organisation from docs/demo-scenario.md (fictional). Loaded only when Flyway's locations include
-- classpath:db/demo (Compose, profile "local", integration tests). MPRNs are synthetic.
-- Station numbers and coordinates are taken from the Met Éireann hourly file headers (ADR-0018).

INSERT INTO weather_station (id, name, met_eireann_station_number, latitude, longitude) VALUES
    ('dublin-airport', 'Dublin Airport', 532, 53.428, -6.241),
    ('cork-airport', 'Cork Airport', 3904, 51.847, -8.486),
    ('athenry', 'Athenry', 1875, 53.289, -8.786)
ON CONFLICT (id) DO NOTHING;

INSERT INTO building (id, code, name, eircode, floor_area_m2, latitude, longitude, station_id) VALUES
    ('0192a000-0000-7000-8000-000000000001', 'DUB-01', 'Dublin, Grand Canal Dock', NULL, 1200, 53.3390, -6.2380, 'dublin-airport'),
    ('0192a000-0000-7000-8000-000000000002', 'CRK-01', 'Cork, Lapps Quay', NULL, 800, 51.8980, -8.4650, 'cork-airport'),
    ('0192a000-0000-7000-8000-000000000003', 'GWY-01', 'Galway, Eyre Square', NULL, 600, 53.2740, -9.0490, 'athenry')
ON CONFLICT (code) DO NOTHING;

INSERT INTO meter (id, building_id, mprn, serial_number) VALUES
    ('0192a000-0000-7000-8000-000000000101', '0192a000-0000-7000-8000-000000000001', '10000000101', 'SIM-DUB-1'),
    ('0192a000-0000-7000-8000-000000000102', '0192a000-0000-7000-8000-000000000001', '10000000102', 'SIM-DUB-2'),
    ('0192a000-0000-7000-8000-000000000201', '0192a000-0000-7000-8000-000000000002', '10000000201', 'SIM-CRK-1'),
    ('0192a000-0000-7000-8000-000000000301', '0192a000-0000-7000-8000-000000000003', '10000000301', 'SIM-GWY-1')
ON CONFLICT (mprn) DO NOTHING;

-- Illustrative 2026 values (requirements §5, item 4): EUR 0.25/kWh day, 0.15 night, 0.25 kgCO2/kWh.
INSERT INTO tariff (id, building_id, valid_from, day_rate_eur_kwh, night_rate_eur_kwh, emission_factor_kg_kwh) VALUES
    ('0192a000-0000-7000-8000-000000001001', '0192a000-0000-7000-8000-000000000001', DATE '2026-01-01', 0.25, 0.15, 0.25),
    ('0192a000-0000-7000-8000-000000001002', '0192a000-0000-7000-8000-000000000002', DATE '2026-01-01', 0.25, 0.15, 0.25),
    ('0192a000-0000-7000-8000-000000001003', '0192a000-0000-7000-8000-000000000003', DATE '2026-01-01', 0.25, 0.15, 0.25)
ON CONFLICT (building_id, valid_from) DO NOTHING;

-- Demo staff with the fixed Keycloak ids of infra/compose/keycloak/realm-energyops.json (ADR-0022), so
-- assignments exist before anyone logs in. Logging in refreshes these rows from the token.
INSERT INTO staff_member (subject, username, display_name, email, roles) VALUES
    ('0192a000-0000-7000-8000-000000020001', 'energy.manager', 'Ciarán Demo', 'energy.manager@brightwater.example', '{ENERGY_MANAGER}'),
    ('0192a000-0000-7000-8000-000000020002', 'fm.dublin', 'Seán Demo', 'fm.dublin@brightwater.example', '{FACILITY_MANAGER}'),
    ('0192a000-0000-7000-8000-000000020003', 'fm.cork', 'Aoife Demo', 'fm.cork@brightwater.example', '{FACILITY_MANAGER}'),
    ('0192a000-0000-7000-8000-000000020004', 'fm.galway', 'Niamh Demo', 'fm.galway@brightwater.example', '{FACILITY_MANAGER}'),
    ('0192a000-0000-7000-8000-000000020005', 'viewer', 'Finance Demo', 'viewer@brightwater.example', '{VIEWER}')
ON CONFLICT (subject) DO NOTHING;

INSERT INTO building_assignment (building_id, subject) VALUES
    ('0192a000-0000-7000-8000-000000000001', '0192a000-0000-7000-8000-000000020002'),
    ('0192a000-0000-7000-8000-000000000002', '0192a000-0000-7000-8000-000000020003'),
    ('0192a000-0000-7000-8000-000000000003', '0192a000-0000-7000-8000-000000020004')
ON CONFLICT (building_id, subject) DO NOTHING;
