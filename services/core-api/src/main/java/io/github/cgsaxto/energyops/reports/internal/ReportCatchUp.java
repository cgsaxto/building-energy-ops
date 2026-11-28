package io.github.cgsaxto.energyops.reports.internal;

import java.time.Clock;
import java.time.Duration;
import java.util.Optional;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Hourly: reports for verifications completed in the last 30 days that have none (ReportService.catchUp). */
@Component
@ConditionalOnProperty(name = "energyops.scheduling.enabled", havingValue = "true", matchIfMissing = true)
class ReportCatchUp {

	static final Duration LOOK_BACK = Duration.ofDays(30);

	private final ReportService reports;

	private final Clock clock;

	ReportCatchUp(ReportService reports, Optional<Clock> clock) {
		this.reports = reports;
		this.clock = clock.orElse(Clock.systemUTC());
	}

	@Scheduled(cron = "${energyops.reports.catch-up-cron:0 20 * * * *}", zone = "Europe/Dublin")
	@SchedulerLock(name = "report-catch-up", lockAtMostFor = "PT30M")
	void run() {
		reports.catchUp(clock.instant().minus(LOOK_BACK));
	}
}
