package io.github.cgsaxto.energyops.verification.internal;

import java.time.Clock;
import java.util.Optional;

import io.github.cgsaxto.energyops.shared.time.DublinTime;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Daily at 07:00 Europe/Dublin: verifications whose data never fully arrived run anyway (VerificationService). */
@Component
@ConditionalOnProperty(name = "energyops.scheduling.enabled", havingValue = "true", matchIfMissing = true)
class OverdueVerifications {

	static final int GRACE_DAYS = 3;

	private final VerificationService verifications;

	private final Clock clock;

	OverdueVerifications(VerificationService verifications, Optional<Clock> clock) {
		this.verifications = verifications;
		this.clock = clock.orElse(Clock.systemUTC());
	}

	@Scheduled(cron = "${energyops.verification.overdue-cron:0 0 7 * * *}", zone = "Europe/Dublin")
	@SchedulerLock(name = "overdue-verifications", lockAtMostFor = "PT30M")
	void run() {
		verifications.runOverdue(DublinTime.localDate(clock.instant()), GRACE_DAYS);
	}
}
