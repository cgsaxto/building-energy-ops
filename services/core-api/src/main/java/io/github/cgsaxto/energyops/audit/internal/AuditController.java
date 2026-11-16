package io.github.cgsaxto.energyops.audit.internal;

import io.swagger.v3.oas.annotations.Operation;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class AuditController {

	private final AuditLog log;

	AuditController(AuditLog log) {
		this.log = log;
	}

	@GetMapping("/api/v1/audit")
	@PreAuthorize("hasRole('ENERGY_MANAGER')")
	@Operation(summary = "Configuration changes, newest first; optionally for one building code")
	AuditLog.Page page(@RequestParam(required = false) String building, @RequestParam(required = false) Long before,
			@RequestParam(defaultValue = "50") int limit) {
		if (limit < 1 || limit > 200) {
			throw new IllegalArgumentException("limit must be 1 to 200");
		}
		return log.page(building, before, limit);
	}
}
