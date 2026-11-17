package io.github.cgsaxto.energyops.cases.internal;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Optional;

import io.github.cgsaxto.energyops.buildings.WorkingCalendar;
import io.github.cgsaxto.energyops.cases.CaseSlaApproaching;
import io.github.cgsaxto.energyops.cases.CaseSlaBreached;
import io.github.cgsaxto.energyops.cases.domain.AnomalyCase;
import io.github.cgsaxto.energyops.cases.domain.AnomalyCase.Snapshot;
import io.github.cgsaxto.energyops.cases.domain.CaseState;
import io.github.cgsaxto.energyops.cases.domain.SlaStatus;
import io.github.cgsaxto.energyops.shared.calendar.OrganisationCalendar;
import io.github.cgsaxto.energyops.shared.time.DublinTime;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The daily SLA check (docs/case-lifecycle.md): announces SLAs falling due on the next working day or today
 * ({@link CaseSlaApproaching}) and SLAs past their due date ({@link CaseSlaBreached}), each once per case, SLA and
 * due date. Today counts as approaching too, so a case opened after the morning run still gets its warning.
 */
@Service
class CaseSlaJob {

	private static final Logger log = LoggerFactory.getLogger(CaseSlaJob.class);

	private final CaseRepository cases;

	private final JdbcClient jdbc;

	private final ApplicationEventPublisher events;

	private final WorkingCalendar workingCalendar;

	CaseSlaJob(CaseRepository cases, JdbcClient jdbc, ApplicationEventPublisher events,
			WorkingCalendar workingCalendar) {
		this.cases = cases;
		this.jdbc = jdbc;
		this.events = events;
		this.workingCalendar = workingCalendar;
	}

	record Result(int approaching, int breached) {
	}

	@Transactional
	Result check(LocalDate today, Instant now) {
		OrganisationCalendar calendar = workingCalendar.current();
		int approaching = 0;
		int breached = 0;
		for (AnomalyCase c : cases.runningSla()) {
			Snapshot s = c.snapshot();
			SlaStatus status = SlaStatus.of(s.state(), s.acknowledgeBy(), s.resolveBy(), today, calendar);
			String sla = s.state() == CaseState.INVESTIGATING ? "RESOLVE" : "ACKNOWLEDGE";
			LocalDate due = sla.equals("RESOLVE") ? s.resolveBy() : s.acknowledgeBy();
			switch (status) {
				case DUE_SOON, DUE_TODAY -> {
					if (record(s, sla, due, "APPROACHING", now)) {
						events.publishEvent(new CaseSlaApproaching(s.id(), s.reference(), s.buildingId(),
								s.severity().name(), sla, due, s.assignee()));
						approaching++;
					}
				}
				case BREACHED -> {
					if (record(s, sla, due, "BREACHED", now)) {
						events.publishEvent(new CaseSlaBreached(s.id(), s.reference(), s.buildingId(),
								s.severity().name(), sla, due, s.assignee()));
						breached++;
					}
				}
				default -> {
				}
			}
		}
		if (approaching + breached > 0) {
			log.info("SLA check {}: {} approaching, {} breached", today, approaching, breached);
		}
		return new Result(approaching, breached);
	}

	private boolean record(Snapshot s, String sla, LocalDate due, String notice, Instant now) {
		return jdbc.sql("""
				INSERT INTO case_sla_notice (case_id, sla, due_on, notice, noticed_at) VALUES (?, ?, ?, ?, ?)
				ON CONFLICT DO NOTHING
				""").params(s.id(), sla, due, notice, now.atOffset(ZoneOffset.UTC)).update() == 1;
	}

	/** Daily at 08:00 Europe/Dublin. Its own clock: the job bean is a transactional proxy (see AnalysisWatchdog). */
	@Component
	@ConditionalOnProperty(name = "energyops.scheduling.enabled", havingValue = "true", matchIfMissing = true)
	static class Schedule {

		private final CaseSlaJob job;

		private final Clock clock;

		Schedule(CaseSlaJob job, Optional<Clock> clock) {
			this.job = job;
			this.clock = clock.orElse(Clock.systemUTC());
		}

		@Scheduled(cron = "${energyops.cases.sla-cron:0 0 8 * * *}", zone = "Europe/Dublin")
		@SchedulerLock(name = "case-sla", lockAtMostFor = "PT10M")
		void run() {
			Instant now = clock.instant();
			job.check(DublinTime.localDate(now), now);
		}
	}
}
