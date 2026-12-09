package io.github.cgsaxto.energyops.ingestion.domain;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Objects;

/**
 * Provider-agnostic EU interval meter reading produced by pluggable {@link EuMeterCsvParser} adapters
 * (ADR-0027): UTC interval start, elapsed interval duration, energy in kWh, and quality.
 */
public record EuMeterReading(String meterPointId, String countryCode, Instant intervalStart, Duration interval,
		BigDecimal kwh, ReadingQuality quality, int line) {

	public EuMeterReading {
		Objects.requireNonNull(meterPointId);
		Objects.requireNonNull(countryCode);
		Objects.requireNonNull(intervalStart);
		Objects.requireNonNull(interval);
		Objects.requireNonNull(kwh);
		Objects.requireNonNull(quality);
	}

	/** Local calendar day of the reading's interval start in the market's time zone. */
	public LocalDate localDay(ZoneId marketZone) {
		return LocalDate.ofInstant(intervalStart, marketZone);
	}
}
