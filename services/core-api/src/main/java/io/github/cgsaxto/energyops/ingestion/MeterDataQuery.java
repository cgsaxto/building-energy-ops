package io.github.cgsaxto.energyops.ingestion;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Published read API of the ingestion module, used to build analysis extracts (ADR-0004). Time ranges are
 * half-open {@code [from, to)} and keys are UTC hour starts.
 */
public interface MeterDataQuery {

	/** Effective readings summed per hour over the given meters (only hours with at least one reading). */
	Map<Instant, HourlyConsumption> hourlyConsumption(Collection<UUID> meterIds, Instant from, Instant to);

	/** Effective hourly temperature of the station (Met Éireann over Open-Meteo, ADR-0018). */
	Map<Instant, HourlyTemperature> hourlyTemperature(String stationId, Instant from, Instant to);

	/** Hours covered by a data-quality finding whose values can't be trusted (flatlines) for any of the meters. */
	Set<Instant> flaggedHours(Collection<UUID> meterIds, Instant from, Instant to);

	/** The local (Europe/Dublin) day of the meters' latest reading, if any. */
	Optional<LocalDate> lastReadingDay(Collection<UUID> meterIds);

	/** Local days in {@code [from, to]} with any data-quality finding for the meter (DQ-01). */
	Set<LocalDate> findingDays(UUID meterId, LocalDate from, LocalDate to);

	/**
	 * @param intervalsPresent  meter-intervals with a reading in the hour
	 * @param intervalsEstimated of those, estimated reads
	 */
	record HourlyConsumption(BigDecimal kwh, int intervalsPresent, int intervalsEstimated) {
	}

	/** @param source {@code MET_EIREANN} or {@code OPEN_METEO} */
	record HourlyTemperature(BigDecimal airTempC, String source) {
	}
}
