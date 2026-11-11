"""ADR-0021 acceptance condition 3: the Python side reads real Java output.

``contracts/analysis/samples/java-detection`` is written by core-api's production code and kept in sync by
core-api's ContractSampleIT, which fails whenever Java output drifts from it.
"""

import json
from pathlib import Path

from analytics import contracts, detection, extract, validate

SAMPLE = contracts.contracts_dir() / "samples" / "java-detection"


def test_validator_accepts_the_java_sample():
    assert validate.main([str(SAMPLE)]) == 0
    assert validate.check(SAMPLE / "manifest.json") == 1393  # 58 days x 24 h + the 25-hour clock-change day


def test_strict_reader_parses_every_java_value_and_edge_case():
    manifest = json.loads((SAMPLE / "manifest.json").read_text())
    frame = extract.read((SAMPLE / "extract.csv.gz").read_bytes(), expected_rows=manifest["extract"]["rows"])

    autumn = frame[frame["local_date"].astype(str) == "2026-10-25"]
    assert len(autumn) == 25
    assert autumn["intervals_present"].sum() == 46  # 50 intervals minus the 4 ambiguous ones (ADR-0019)
    assert frame["dq_flagged"].sum() == 6  # the 6-hour flatline on 20 Oct
    assert (
        frame["air_temp_c"].isna().any()
        and (frame["weather_source"].isna() == frame["air_temp_c"].isna()).all()
    )
    assert set(frame["day_type"]) == {"WORKING", "NON_WORKING"}


def test_detection_runs_on_java_output_and_reports_insufficient_training():
    manifest = json.loads((SAMPLE / "manifest.json").read_text())
    result = detection.run(manifest, (SAMPLE / "extract.csv.gz").read_bytes(), model_version="test")

    contracts.validate(result, "result.schema.json")
    # The sample only has one week of readings and weather: the detector must say so, not guess.
    assert result["model"]["status"] == "INSUFFICIENT_TRAINING_DATA"
    assert result["candidates"] == []


def test_sample_is_where_both_sides_expect_it():
    expected = Path(__file__).resolve().parents[3] / "contracts" / "analysis" / "samples" / "java-detection"
    assert expected == SAMPLE
