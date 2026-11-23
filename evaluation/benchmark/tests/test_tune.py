from evaluation import tune


def row(model="shared", recall=0.8, false_cases=1, per_year=0.03, rel=0.5, abs_kwh=15.0, hours=4):
    return {
        "model": model,
        "recall": recall,
        "false_cases": false_cases,
        "false_cases_per_building_year": per_year,
        "parameters": {"rel_threshold": rel, "abs_threshold_kwh": abs_kwh, "min_hours_above": hours},
    }


def test_the_highest_recall_within_the_budget_wins_even_with_more_false_cases():
    best = row(recall=0.9, false_cases=5, per_year=0.2)
    assert tune.select([row(recall=0.85, false_cases=0, per_year=0.0), best]) is best


def test_a_combination_over_the_budget_never_wins():
    within = row(recall=0.8)
    assert tune.select([row(recall=0.95, false_cases=20, per_year=0.5), within]) is within
    assert tune.select([row(per_year=0.3)]) is None


def test_equal_recall_takes_fewer_false_cases_then_the_shared_model_then_conservative_thresholds():
    fewer = row(model="separate_non_working", false_cases=0, per_year=0.0)
    assert tune.select([row(false_cases=2, per_year=0.05), fewer]) is fewer

    shared = row(model="shared")
    assert tune.select([row(model="separate_non_working"), shared]) is shared

    conservative = row(rel=0.4)
    assert tune.select([row(rel=0.3), conservative, row(rel=0.4, abs_kwh=5.0)]) is conservative


def test_the_grid_covers_every_combination_once():
    combos = tune.combinations()
    assert len(combos) == 6 * 3 * 5
    assert {"rel_threshold": 0.5, "abs_threshold_kwh": 15.0, "min_hours_above": 4} in combos  # today's defaults
