package io.github.cgsaxto.energyops.ingestion.internal.weather;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Daily Open-Meteo import before the 06:00 meter scan, and a daily Met Éireann check (a HEAD request;
 * the file is only downloaded after Met Éireann's monthly release). Failures are logged and retried the
 * next day; analysis copes with missing weather (threat model T9).
 */
@Component
@ConditionalOnProperty(name = "energyops.scheduling.enabled", havingValue = "true", matchIfMissing = true)
class WeatherScheduler {

	private static final Logger log = LoggerFactory.getLogger(WeatherScheduler.class);

	private final WeatherImportService service;

	WeatherScheduler(WeatherImportService service) {
		this.service = service;
	}

	@Scheduled(cron = "${energyops.weather.cron:0 30 5 * * *}", zone = "Europe/Dublin")
	@SchedulerLock(name = "weather-import", lockAtMostFor = "PT30M")
	void daily() {
		try {
			service.importAllMetEireann().forEach(o -> log.info("Weather import {}", o));
		}
		catch (RuntimeException e) {
			log.warn("Met Éireann import failed; Open-Meteo still runs", e);
		}
		try {
			service.importRecentOpenMeteo().forEach(o -> log.info("Weather import {}", o));
		}
		catch (RuntimeException e) {
			log.warn("Open-Meteo import failed; retried tomorrow", e);
		}
	}
}
