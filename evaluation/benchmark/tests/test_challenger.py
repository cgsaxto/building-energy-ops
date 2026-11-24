from evaluation import challenger


def outcome(gbm_cv=0.080, gbm_misses=0.05, gbm_false=0.03, gbm_error=0.02, gbm_coverage=0.91) -> dict:
    def summary(cv):
        return {"cv_rmse": {"median": cv}}

    def verification(error, coverage):
        return {
            "summary": {"estimated": {"median_abs_error": error}},
            "calibration": {"held_out_by_group": {"all": {"calibrated": {"coverage": coverage}}}},
        }

    return {
        "baseline": {"TOWT": summary(0.090), "LIGHTGBM": summary(gbm_cv)},
        "detection_selected": {
            "TOWT": {"misses_per_building_year": 0.05, "false_cases_per_building_year": 0.03},
            "LIGHTGBM": {"misses_per_building_year": gbm_misses, "false_cases_per_building_year": gbm_false},
        },
        "verification": {"TOWT": verification(0.025, 0.93), "LIGHTGBM": verification(gbm_error, gbm_coverage)},
    }


def test_detection_switches_only_with_10_percent_better_cv_and_no_more_misses_or_false_alarms():
    assert challenger.ship_rule(outcome(gbm_cv=0.080))["detection_would_switch"]  # 11 % better
    assert not challenger.ship_rule(outcome(gbm_cv=0.082))["detection_would_switch"]  # 9 % better
    assert not challenger.ship_rule(outcome(gbm_misses=0.06))["detection_would_switch"]
    assert not challenger.ship_rule(outcome(gbm_false=0.04))["detection_would_switch"]


def test_verification_also_needs_a_smaller_savings_error_and_coverage_near_90_percent():
    assert challenger.ship_rule(outcome())["verification_would_switch"]
    assert not challenger.ship_rule(outcome(gbm_error=0.03))["verification_would_switch"]
    assert not challenger.ship_rule(outcome(gbm_coverage=0.80))["verification_would_switch"]
    assert not challenger.ship_rule(outcome(gbm_cv=0.085))["verification_would_switch"]  # detection first
