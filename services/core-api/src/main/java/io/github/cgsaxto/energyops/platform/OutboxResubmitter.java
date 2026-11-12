package io.github.cgsaxto.energyops.platform;

import java.time.Duration;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.modulith.events.IncompleteEventPublications;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * ADR-0005: incomplete event publications (a listener failed, e.g. SQS was down) are retried on a schedule, not
 * only at startup. The age threshold leaves in-flight publications alone.
 */
@Component
@ConditionalOnProperty(name = "energyops.scheduling.enabled", havingValue = "true", matchIfMissing = true)
class OutboxResubmitter {

	private final IncompleteEventPublications incomplete;

	OutboxResubmitter(IncompleteEventPublications incomplete) {
		this.incomplete = incomplete;
	}

	@Scheduled(fixedDelayString = "${energyops.outbox.resubmit-interval:PT1M}")
	@SchedulerLock(name = "outbox-resubmit", lockAtMostFor = "PT5M")
	void resubmit() {
		incomplete.resubmitIncompletePublicationsOlderThan(Duration.ofMinutes(1));
	}
}
