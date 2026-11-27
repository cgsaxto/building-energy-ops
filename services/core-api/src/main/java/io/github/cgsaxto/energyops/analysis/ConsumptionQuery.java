package io.github.cgsaxto.energyops.analysis;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Published read API: a building's daily actual vs expected consumption (UI-02, CASE-08). Not scoped: callers
 * check the caller may see the building first.
 */
public interface ConsumptionQuery {

	List<DailyConsumption> daily(UUID buildingId, LocalDate from, LocalDate to);

	/** The local day of the building's latest reading, if any. */
	Optional<LocalDate> lastDayWithReadings(UUID buildingId);

	/**
	 * @param dayType         WORKING or NON_WORKING
	 * @param plannedActivity a planned activity (BLD-06) covers part of the day
	 * @param actualKwh   null if nothing was read that day
	 * @param complete    every meter-interval of the day was read
	 * @param expectedKwh null unless an analysis covered every hour of the day
	 */
	record DailyConsumption(LocalDate date, String dayType, boolean plannedActivity, BigDecimal actualKwh,
			boolean complete, BigDecimal expectedKwh) {
	}
}
