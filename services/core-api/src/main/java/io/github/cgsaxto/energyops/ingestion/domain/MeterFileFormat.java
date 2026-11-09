package io.github.cgsaxto.energyops.ingestion.domain;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Supported meter-file formats, detected from the header row (ADR-0009). */
public enum MeterFileFormat {

	/** ESB Networks Harmonised Downloadable File, 30-minute interval reads (ADR-0019). */
	HDF(Set.of("MPRN", "Read Value", "Read Type", "Read Date and End Time")),

	/** The platform's own format: {@code mprn,interval_start,kwh,quality} with an offset on every timestamp. */
	GENERIC(Set.of("mprn", "interval_start", "kwh", "quality"));

	private final Set<String> requiredColumns;

	MeterFileFormat(Set<String> requiredColumns) {
		this.requiredColumns = requiredColumns;
	}

	public Set<String> requiredColumns() {
		return requiredColumns;
	}

	public static Optional<MeterFileFormat> detect(List<String> header) {
		for (MeterFileFormat format : values()) {
			if (header.containsAll(format.requiredColumns)) {
				return Optional.of(format);
			}
		}
		return Optional.empty();
	}
}
