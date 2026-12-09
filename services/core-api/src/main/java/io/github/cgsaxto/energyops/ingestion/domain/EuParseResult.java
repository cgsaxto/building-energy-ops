package io.github.cgsaxto.energyops.ingestion.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Market-agnostic parse outcome returned by {@link EuMeterCsvParser} implementations (ADR-0027).
 * Preserves the exact threshold and ambiguity-exemption semantics of {@link ParseResult}.
 */
public record EuParseResult(String formatCode, ZoneId marketZone, List<EuMeterReading> readings,
		List<Rejection> rejections, int dataRows, int ignoredExport, int duplicateIdentical, int exemptAmbiguous) {

	public EuParseResult {
		Objects.requireNonNull(formatCode);
		Objects.requireNonNull(marketZone);
		readings = List.copyOf(readings);
		rejections = List.copyOf(rejections);
	}

	public int countedRejections() {
		return rejections.size() - exemptAmbiguous;
	}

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
