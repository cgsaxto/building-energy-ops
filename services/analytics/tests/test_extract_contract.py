"""ADR-0021 acceptance condition 1 and 2: strict type contract and manifest row count."""

import gzip

import pytest

from analytics import contracts, extract

HEADER = ",".join(c["name"] for c in contracts.extract_columns())
VALID = {
    "hour_start_utc": "2026-10-03T10:00:00Z",
    "local_date": "2026-10-03",
    "local_hour_of_week": "131",
    "kwh": "12.345",
    "intervals_expected": "2",
    "intervals_present": "2",
    "intervals_estimated": "0",
    "dq_flagged": "false",
    "day_type": "NON_WORKING",
    "occupied": "false",
    "planned_activity": "false",
    "air_temp_c": "11.4",
    "weather_source": "MET_EIREANN",
    "excluded": "false",
}


def gz(*rows: dict) -> bytes:
    lines = [HEADER] + [",".join(row[c["name"]] for c in contracts.extract_columns()) for row in rows]
    return gzip.compress(("\n".join(lines) + "\n").encode())


def with_value(column: str, value: str) -> bytes:
    return gz(VALID, {**VALID, column: value})  # the bad value is on CSV line 3


def test_valid_extract_parses_to_typed_columns():
    frame = extract.read(
        gz(VALID, {**VALID, "kwh": "", "air_temp_c": "", "weather_source": ""}), expected_rows=2
    )

    assert frame["local_hour_of_week"].dtype == "int64"
    assert frame["kwh"].iloc[0] == pytest.approx(12.345)
    assert frame["kwh"].isna().iloc[1] and frame["air_temp_c"].isna().iloc[1]
    assert frame["weather_source"].iloc[1] is None
    assert bool(frame["dq_flagged"].iloc[0]) is False
    assert str(frame["hour_start_utc"].dt.tz) == "UTC"


@pytest.mark.parametrize(
    ("column", "value", "problem"),
    [
        # timestamp_utc: only Z, no offsets, no fractional or missing seconds, real dates
        ("hour_start_utc", "2026-10-03T11:00:00+01:00", "not a valid timestamp_utc"),
        ("hour_start_utc", "2026-10-03T10:00Z", "not a valid timestamp_utc"),
        ("hour_start_utc", "2026-02-30T10:00:00Z", "invalid timestamp"),
        # date
        ("local_date", "03/10/2026", "not a valid date"),
        ("local_date", "2026-13-01", "invalid date"),
        # integer: no decimals, no text, bounds
        ("local_hour_of_week", "131.5", "not a valid integer"),
        ("local_hour_of_week", "abc", "not a valid integer"),
        ("local_hour_of_week", "168", "above maximum 167"),
        ("intervals_present", "-1", "below minimum 0"),
        # decimal: plain notation only
        ("kwh", "nan", "not a valid decimal"),
        ("kwh", "inf", "not a valid decimal"),
        ("kwh", "1e5", "not a valid decimal"),
        ("air_temp_c", " 11.4", "not a valid decimal"),
        # boolean: exactly true/false
        ("dq_flagged", "TRUE", "not a valid boolean"),
        ("occupied", "1", "not a valid boolean"),
        # enum
        ("day_type", "WEEKEND", "not one of"),
        ("weather_source", "ERA5", "not one of"),
        # nullability
        ("intervals_expected", "", "empty value in a non-nullable column"),
        ("day_type", "", "empty value in a non-nullable column"),
        ("excluded", "", "empty value in a non-nullable column"),
    ],
)
def test_each_type_violation_is_rejected_with_column_and_line(column, value, problem):
    with pytest.raises(extract.ContractViolationError) as error:
        extract.read(with_value(column, value), expected_rows=2)
    message = str(error.value)
    assert message.startswith(f"{column}, line 3:"), message
    assert problem in message, message


def test_a_row_with_an_extra_field_is_rejected():
    with pytest.raises(extract.ContractViolationError, match="line 3: 15 fields, contract has 14"):
        extract.read(with_value("kwh", "1,5"), expected_rows=2)


def test_every_row_with_an_extra_field_is_rejected_not_shifted():
    # pandas.read_csv would silently use the first column as the index here and shift every value.
    data = gz({**VALID, "kwh": "1,5"}, {**VALID, "kwh": "2,5"})
    with pytest.raises(extract.ContractViolationError, match="line 2: 15 fields"):
        extract.read(data, expected_rows=2)


def test_wrong_header_is_rejected():
    data = gzip.compress(HEADER.replace("kwh", "kWh").encode() + b"\n")
    with pytest.raises(extract.ContractViolationError, match="columns"):
        extract.read(data)


def test_row_count_must_match_the_manifest():
    with pytest.raises(extract.ContractViolationError, match="manifest says 3 rows, extract has 2"):
        extract.read(gz(VALID, VALID), expected_rows=3)


def test_not_gzip_is_rejected():
    with pytest.raises(extract.ContractViolationError, match="gzipped"):
        extract.read(b"hour_start_utc,...")


def test_the_phase_6_benchmark_extract_satisfies_the_contract(tmp_path):
    from simulator import BENCHMARK_WEATHER, benchmark
    from simulator.weather import Weather

    benchmark.generate(benchmark.create(count=1), Weather.load(BENCHMARK_WEATHER), tmp_path, workers=1)

    frame = extract.read((tmp_path / "extracts" / "BEN-01.csv.gz").read_bytes())

    assert len(frame) == 426 * 24
    assert frame["air_temp_c"].notna().all()
