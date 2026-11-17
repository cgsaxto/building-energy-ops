package io.github.cgsaxto.energyops.cases.internal;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import io.github.cgsaxto.energyops.buildings.BuildingDirectory;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory.Tariff;
import io.github.cgsaxto.energyops.buildings.WorkingCalendar;
import io.github.cgsaxto.energyops.cases.CaseOccurrenceAdded;
import io.github.cgsaxto.energyops.cases.CaseOpened;
import io.github.cgsaxto.energyops.cases.domain.Actor;
import io.github.cgsaxto.energyops.cases.domain.AnomalyCase;
import io.github.cgsaxto.energyops.cases.domain.CaseType;
import io.github.cgsaxto.energyops.cases.domain.Severity;
import io.github.cgsaxto.energyops.cases.internal.CaseRepository.Occurrence;
import io.github.cgsaxto.energyops.cases.internal.CaseRepository.Source;
import io.github.cgsaxto.energyops.shared.id.Uuids;
import io.github.cgsaxto.energyops.shared.time.DublinTime;
import io.github.cgsaxto.energyops.staff.StaffDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Opens cases from detections, or adds them to the open case of the same subject and type (CASE-01), and assigns
 * new cases (CASE-02). Rules: docs/case-lifecycle.md, "Opening cases".
 *
 * <p>Idempotent per detection: an event delivered again finds its occurrence already recorded and changes
 * nothing. Concurrent detections for one subject are serialised by a transaction-scoped advisory lock, so they
 * can't open two cases; the partial unique index is the backstop.
 */
@Service
@EnableConfigurationProperties(CasesProperties.class)
class CaseOpeningService {

	private static final Logger log = LoggerFactory.getLogger(CaseOpeningService.class);

	static final String ENERGY_MANAGER = "ENERGY_MANAGER";

	/** A detection, normalised from AnomalyDetected or DataQualityIssueFound. */
	record Detection(CaseType type, UUID buildingId, UUID meterId, Occurrence occurrence, Severity severity,
			UUID batchId, Map<String, Object> details) {
	}

	private final CaseRepository cases;

	private final BuildingDirectory buildings;

	private final StaffDirectory staff;

	private final CasesProperties properties;

	private final ApplicationEventPublisher events;

	private final Clock clock;

	private final WorkingCalendar calendar;

	CaseOpeningService(CaseRepository cases, BuildingDirectory buildings, StaffDirectory staff,
			CasesProperties properties, ApplicationEventPublisher events, WorkingCalendar calendar,
			Optional<Clock> clock) {
		this.calendar = calendar;
		this.cases = cases;
		this.buildings = buildings;
		this.staff = staff;
		this.properties = properties;
		this.events = events;
		this.clock = clock.orElse(Clock.systemUTC());
	}

	/**
	 * CASE-04: the excess priced at the tariff's day rate, as the cost of one week. A candidate covers one run of
	 * non-working days, at most a long weekend, so it is one week's occurrence of the fault.
	 */
	BigDecimal weeklyCost(UUID buildingId, LocalDate firstDay, BigDecimal excessKwh) {
		BigDecimal rate = buildings.tariffOn(buildingId, firstDay).map(Tariff::dayRateEurPerKwh)
			.orElse(properties.fallbackRateEurPerKwh());
		return excessKwh.multiply(rate).setScale(2, RoundingMode.HALF_UP);
	}

	Severity severityFor(BigDecimal weeklyCost) {
		return Severity.fromWeeklyCost(weeklyCost, properties.thresholds());
	}

	Severity dataQualitySeverity() {
		return properties.dataQualitySeverity();
	}

	@Transactional
	void record(Detection d) {
		cases.lockSubject(d.buildingId(), d.type(), d.meterId());
		if (cases.occurrenceRecorded(d.occurrence().source(), d.occurrence().sourceId())) {
			return; // redelivered
		}
		Instant now = clock.instant();
		Optional<AnomalyCase> open = cases.findOpen(d.buildingId(), d.type(), d.meterId());
		if (open.isPresent()) {
			AnomalyCase c = open.get();
			cases.appendEvent(c.snapshot().id(), c.addOccurrence(d.severity(), d.details()), now);
			cases.update(c);
			cases.insertOccurrence(c.snapshot().id(), d.occurrence(), now);
			events.publishEvent(new CaseOccurrenceAdded(c.snapshot().id(), c.snapshot().reference(), d.buildingId(),
					c.snapshot().severity().name(), d.occurrence().firstDay(), d.occurrence().lastDay(), d.batchId()));
			return;
		}
		String reference = cases.nextReference(DublinTime.localDate(now).getYear());
		AnomalyCase.Opened opened = AnomalyCase.open(Uuids.v7(), reference, d.buildingId(), d.meterId(), d.type(),
				d.severity(), now, calendar.current(), d.details());
		AnomalyCase c = opened.anomalyCase();
		Optional<String> assignee = autoAssignee(d);
		var assigned = assignee.map(a -> c.assign(a, Actor.SYSTEM));
		cases.insert(c);
		cases.appendEvent(c.snapshot().id(), opened.change(), now);
		assigned.ifPresent(change -> cases.appendEvent(c.snapshot().id(), change, now));
		cases.insertOccurrence(c.snapshot().id(), d.occurrence(), now);
		var s = c.snapshot();
		log.info("Opened {} ({} {}) for building {}{}", reference, s.severity(), s.type(), d.buildingId(),
				assignee.isPresent() ? "" : ", unassigned");
		events.publishEvent(new CaseOpened(s.id(), reference, s.buildingId(), s.meterId(), s.type().name(),
				s.severity().name(), s.assignee(), s.acknowledgeBy(), s.resolveBy(), d.batchId()));
	}

	/**
	 * CASE-02: consumption anomalies go to the building's facility manager, data-quality cases to the energy
	 * manager, but only when there is exactly one; otherwise the case stays OPEN for the energy manager to assign.
	 */
	private Optional<String> autoAssignee(Detection d) {
		List<String> candidates = d.type().perMeter()
				? staff.withRole(ENERGY_MANAGER).stream().map(StaffDirectory.StaffMember::subject).toList()
				: buildings.facilityManagers(d.buildingId());
		return candidates.size() == 1 ? Optional.of(candidates.getFirst()) : Optional.empty();
	}
}
