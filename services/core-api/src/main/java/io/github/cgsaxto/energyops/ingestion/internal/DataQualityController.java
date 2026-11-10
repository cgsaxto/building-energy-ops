package io.github.cgsaxto.energyops.ingestion.internal;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;

import io.swagger.v3.oas.annotations.Operation;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Data-quality findings per meter and day (DQ-01). Cases are opened from them in Phase 4. */
@RestController
@RequestMapping("/api/v1/data-quality")
class DataQualityController {

	private final DataQualityStore store;

	DataQualityController(DataQualityStore store) {
		this.store = store;
	}

	@GetMapping
	@PreAuthorize("hasRole('ENERGY_MANAGER')")
	@Operation(summary = "Findings between two local dates (inclusive, at most 366 days)")
	List<DataQualityStore.Finding> findings(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
			@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
		if (to.isBefore(from) || ChronoUnit.DAYS.between(from, to) > 366) {
			throw new IllegalArgumentException("Range must be 0..366 days");
		}
		return store.between(from, to);
	}
}
