package io.github.cgsaxto.energyops.ingestion.domain;

import io.github.cgsaxto.energyops.buildings.Mprn;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;

import io.github.cgsaxto.energyops.shared.time.DublinTime;

/**
 * One accepted interval reading, normalised: UTC interval start, energy in kWh.
 *
 * @param line the 1-based line number in the source file (the header is line 1)
 */
public record ParsedReading(Mprn mprn, Instant intervalStart, Duration interval, BigDecimal kwh,
		ReadingQuality quality, int line) {

	public ParsedReading {
		Objects.requireNonNull(mprn);
		Objects.requireNonNull(intervalStart);
		Objects.requireNonNull(interval);
		Objects.requireNonNull(kwh);
		Objects.requireNonNull(quality);
	}

	/** The Irish calendar day the reading belongs to: the local date of its <em>start</em> (ADR-0019). */
	public LocalDate localDay() {
		return DublinTime.localDate(intervalStart);
	}
}
