package io.github.cgsaxto.energyops.ingestion.domain;

/**
 * Quality of an interval reading. The rank drives effective-reading precedence (ADR-0006):
 * an actual read always beats an estimate, whatever order they arrive in.
 *
 * <p>HDF files carry no quality column; their smart-meter interval reads are imported as {@link #ACTUAL}.
 * Estimates come from sources that label them, such as the generic CSV format.
 */
public enum ReadingQuality {

	ESTIMATED(1), ACTUAL(2);

	private final int rank;

	ReadingQuality(int rank) {
		this.rank = rank;
	}

	public int rank() {
		return rank;
	}
}
