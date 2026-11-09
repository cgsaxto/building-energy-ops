package io.github.cgsaxto.energyops.ingestion.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Outcome of parsing one meter file, before it touches the database.
 *
 * @param dataRows           data rows read (excluding header and blank lines)
 * @param ignoredExport      export rows skipped on purpose (ADR-0019); neither accepted nor rejected
 * @param duplicateIdentical extra copies of an identical row, applied once
 * @param exemptAmbiguous    {@code AMBIGUOUS_LOCAL_TIME} rejections that don't count toward the threshold
 */
public record ParseResult(MeterFileFormat format, List<ParsedReading> readings, List<Rejection> rejections,
		int dataRows, int ignoredExport, int duplicateIdentical, int exemptAmbiguous) {

	/** ADR-0009: more than 5 % counted rejections fails the whole file. */
	public static final BigDecimal DEFAULT_MAX_REJECTED_SHARE = new BigDecimal("0.05");

	public ParseResult {
		readings = List.copyOf(readings);
		rejections = List.copyOf(rejections);
	}

	/** Rejections that count toward the threshold: all of them except the bounded, structural ambiguity ones. */
	public int countedRejections() {
		return rejections.size() - exemptAmbiguous;
	}

	/**
	 * Share of counted rejections among the rows that were candidates for import (data rows minus ignored
	 * export rows). Zero for a file without candidate rows.
	 */
	public BigDecimal countedRejectedShare() {
		int candidates = dataRows - ignoredExport;
		if (candidates <= 0) {
			return BigDecimal.ZERO;
		}
		return BigDecimal.valueOf(countedRejections()).divide(BigDecimal.valueOf(candidates), 4, RoundingMode.HALF_UP);
	}

	public boolean exceedsRejectionThreshold(BigDecimal maxShare) {
		return countedRejectedShare().compareTo(maxShare) > 0;
	}

	public Map<RejectionReason, Long> rejectionsByReason() {
		return rejections.stream().collect(Collectors.groupingBy(Rejection::reason, Collectors.counting()));
	}
}
