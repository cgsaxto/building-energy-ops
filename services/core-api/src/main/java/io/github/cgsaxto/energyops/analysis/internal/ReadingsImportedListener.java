package io.github.cgsaxto.energyops.analysis.internal;

import java.time.LocalDate;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

import io.github.cgsaxto.energyops.analysis.internal.DetectionWindows.Window;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory.BuildingInfo;
import io.github.cgsaxto.energyops.buildings.WorkingCalendar;
import io.github.cgsaxto.energyops.ingestion.ReadingsImported;
import io.github.cgsaxto.energyops.shared.calendar.OrganisationCalendar;
import io.github.cgsaxto.energyops.shared.error.NotFoundException;

import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * ANA-01: after each import, request detection for every run of non-working days the batch touched, per
 * building. Runs after the import commits, in its own transaction; a failure leaves the event publication
 * incomplete, so Spring Modulith retries it (ADR-0005).
 */
@Component
class ReadingsImportedListener {

	private final BuildingDirectory buildings;

	private final AnalysisJobService jobs;

	private final WorkingCalendar workingCalendar;

	ReadingsImportedListener(BuildingDirectory buildings, AnalysisJobService jobs, WorkingCalendar workingCalendar) {
		this.buildings = buildings;
		this.jobs = jobs;
		this.workingCalendar = workingCalendar;
	}

	@ApplicationModuleListener
	void on(ReadingsImported event) {
		OrganisationCalendar calendar = workingCalendar.current(); // BLD-05: a shutdown weekday needs detection too
		Map<UUID, Set<LocalDate>> daysByBuilding = new TreeMap<>();
		for (ReadingsImported.AffectedMeter meter : event.meters()) {
			Set<LocalDate> days = daysByBuilding.computeIfAbsent(meter.buildingId(), id -> new TreeSet<>());
			meter.firstDay().datesUntil(meter.lastDay().plusDays(1)).forEach(days::add);
		}
		daysByBuilding.forEach((buildingId, days) -> {
			BuildingInfo building = buildings.building(buildingId)
				.orElseThrow(() -> new NotFoundException("No building " + buildingId));
			for (Window window : DetectionWindows.plan(days, day -> !calendar.isWorkingDay(day))) {
				jobs.createDetectionJob(building, window, event.batchId());
			}
		});
	}
}
