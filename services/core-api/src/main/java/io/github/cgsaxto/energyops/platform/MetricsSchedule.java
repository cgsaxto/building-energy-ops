package io.github.cgsaxto.energyops.platform;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Refreshes every module's gauges every 30 s. Each instance reports what it sees, so there is no lock: in
 * Prometheus, take the maximum across instances.
 */
@Component
@ConditionalOnProperty(name = "energyops.scheduling.enabled", havingValue = "true", matchIfMissing = true)
class MetricsSchedule {

	private static final Logger log = LoggerFactory.getLogger(MetricsSchedule.class);

	private final List<MetricsRefresher> refreshers;

	MetricsSchedule(List<MetricsRefresher> refreshers) {
		this.refreshers = refreshers;
	}

	@Scheduled(fixedDelayString = "${energyops.metrics.refresh-interval:PT30S}", initialDelayString = "PT5S")
	void refresh() {
		for (MetricsRefresher refresher : refreshers) {
			try {
				refresher.refresh();
			}
			catch (RuntimeException e) {
				log.warn("Refreshing metrics in {} failed; keeping the last values", refresher.getClass().getSimpleName(), e);
			}
		}
	}
}
