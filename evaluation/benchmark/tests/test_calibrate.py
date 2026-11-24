import math

from evaluation import calibrate


def case(building: str, truth: float, est: float = 100.0, lo: float = 95.0, hi: float = 105.0) -> dict:
    return {
        "building": building,
        "type": "hvac_weekend_schedule",
        "fault_days_used": 4,
        "savings": "ESTIMATED",
        "true_recovery": "RECOVERED",
        "reporting_to": "2025-05-22",
        "avoided_kwh": est,
        "bootstrap_ci_low_kwh": lo,
        "bootstrap_ci_high_kwh": hi,
        "true_avoided_kwh": truth,
        "ci_low_kwh": None,
        "ci_high_kwh": None,
    }


def test_the_score_is_the_error_in_raw_half_widths_on_the_truths_side():
    assert calibrate.score(case("BEN-01", 110.0)) == 2.0  # 10 above, upper half-width 5
    assert calibrate.score(case("BEN-01", 90.0, lo=80.0)) == 0.5  # 10 below, lower half-width 20


def test_the_scale_is_the_conformal_order_statistic():
    cases = [case("BEN-01", 100.0 + i) for i in range(1, 10)]  # scores 0.2 .. 1.8
    # n = 9: the ceil(0.9 * 10) = 9th smallest score.
    assert calibrate.scale(cases) == 1.8
    assert calibrate.scale(cases[:5]) == math.inf  # too few cases for 90 %: no finite scale


def test_coverage_is_only_reported_on_the_fold_the_scale_wasnt_fitted_on():
    odd = [case(f"BEN-{n:02d}", 101.0) for n in (1, 3, 5, 7, 9, 11, 13, 15, 17, 19)]  # small errors
    even = [case(f"BEN-{n:02d}", 120.0) for n in (2, 4, 6, 8, 10, 12, 14, 16, 18, 20)]  # large errors

    c = calibrate.calibrate(odd + even)

    checked_on_even = next(f for f in c["folds"] if f["checked_on"] == "fold 0")
    assert checked_on_even["ci_scale"] == 0.2  # fitted on the odd buildings only
    assert checked_on_even["calibrated"]["coverage"] == 0.0  # so it fails on the even ones, honestly
    assert c["held_out_by_group"]["all"]["calibrated"]["n"] == 20
