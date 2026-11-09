package io.github.cgsaxto.energyops.ingestion.internal;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs the import worker and the daily drop scan (ING-01). ShedLock makes each job run on one instance at a
 * time. Disabled with {@code energyops.scheduling.enabled=false} (integration tests drive the service directly).
 */
@Component
@ConditionalOnProperty(name = "energyops.scheduling.enabled", havingValue = "true", matchIfMissing = true)
class ImportScheduler {

	private final ImportService service;

	ImportScheduler(ImportService service) {
		this.service = service;
	}

	@Scheduled(fixedDelayString = "${energyops.ingestion.worker-delay:PT5S}")
	@SchedulerLock(name = "import-worker", lockAtMostFor = "PT10M")
	void work() {
		service.processPending();
	}

	@Scheduled(cron = "${energyops.ingestion.scan-cron:0 0 6 * * *}", zone = "Europe/Dublin")
	@SchedulerLock(name = "drop-scan", lockAtMostFor = "PT30M")
	void dailyScan() {
		service.scanDropFolder();
		service.processPending();
	}
}
