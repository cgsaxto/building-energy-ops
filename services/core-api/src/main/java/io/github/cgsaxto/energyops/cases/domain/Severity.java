package io.github.cgsaxto.energyops.cases.domain;

import java.math.BigDecimal;

/** CASE-04: from the estimated excess cost per week. */
public enum Severity {
	LOW, MEDIUM, HIGH;

	/**
	 * @param mediumFromEur a weekly cost at or above this is at least MEDIUM (default 20)
	 * @param highFromEur   at or above this, HIGH (default 75)
	 */
	public record Thresholds(BigDecimal mediumFromEur, BigDecimal highFromEur) {

		public static final Thresholds DEFAULT = new Thresholds(new BigDecimal("20"), new BigDecimal("75"));

		public Thresholds {
			if (mediumFromEur.signum() < 0 || highFromEur.compareTo(mediumFromEur) < 0) {
				throw new IllegalArgumentException("need 0 <= medium <= high");
			}
		}
	}

	public static Severity fromWeeklyCost(BigDecimal eurPerWeek, Thresholds thresholds) {
		if (eurPerWeek.compareTo(thresholds.highFromEur()) >= 0) {
			return HIGH;
		}
		return eurPerWeek.compareTo(thresholds.mediumFromEur()) >= 0 ? MEDIUM : LOW;
	}

	public Severity max(Severity other) {
		return compareTo(other) >= 0 ? this : other;
	}
}
