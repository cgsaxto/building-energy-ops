package io.github.cgsaxto.energyops.cases.internal;

import java.time.LocalDate;

import io.swagger.v3.oas.annotations.Operation;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** {@code GET /api/v1/overview}: the console's portfolio overview (UI-01). */
@RestController
class OverviewController {

	private final OverviewService overview;

	OverviewController(OverviewService overview) {
		this.overview = overview;
	}

	@GetMapping("/api/v1/overview")
	@PreAuthorize(CaseController.READERS)
	@Operation(summary = "Per visible building: consumption over a period (default the 30 days up to the latest "
			+ "reading), open cases by SLA status, cases verified as recovered, and annual savings, estimated and "
			+ "indicative apart")
	OverviewService.Overview get(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
			@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
			Authentication caller) {
		return overview.overview(caller, from, to);
	}
}
