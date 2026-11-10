package io.github.cgsaxto.energyops.ingestion.internal.weather;

import java.time.LocalDate;
import java.util.List;

import io.swagger.v3.oas.annotations.Operation;

import io.github.cgsaxto.energyops.ingestion.internal.weather.WeatherImportService.Outcome;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Manual weather imports (normally scheduled), e.g. to backfill before a demo. */
@RestController
@RequestMapping("/api/v1/weather/imports")
@PreAuthorize("hasRole('ENERGY_MANAGER')")
class WeatherController {

	private final WeatherImportService service;

	WeatherController(WeatherImportService service) {
		this.service = service;
	}

	@PostMapping("/met-eireann")
	@Operation(summary = "Import Met Éireann station data for all stations (skipped where unchanged)")
	List<Outcome> metEireann() {
		return service.importAllMetEireann();
	}

	@PostMapping("/open-meteo")
	@Operation(summary = "Import Open-Meteo (pinned model) for one station and UTC date range")
	Outcome openMeteo(@RequestParam String station,
			@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
			@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
		if (to.isBefore(from) || from.plusDays(366).isBefore(to)) {
			throw new IllegalArgumentException("Range must be 0..366 days");
		}
		return service.importOpenMeteo(station, from, to);
	}
}
