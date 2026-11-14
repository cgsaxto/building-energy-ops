package io.github.cgsaxto.energyops.staff.internal;

import java.util.List;

import io.swagger.v3.oas.annotations.Operation;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Lets the energy manager pick people to assign (BLD-04). Only people who have logged in once, or are seeded. */
@RestController
class StaffController {

	private final StaffService staff;

	StaffController(StaffService staff) {
		this.staff = staff;
	}

	record StaffView(String username, String displayName, String email) {
	}

	@GetMapping("/api/v1/staff")
	@PreAuthorize("hasRole('ENERGY_MANAGER')")
	@Operation(summary = "Staff members holding a realm role, e.g. FACILITY_MANAGER")
	List<StaffView> withRole(@RequestParam String role) {
		if (!StaffProvisioning.PLATFORM_ROLES.contains(role)) {
			throw new IllegalArgumentException("role must be one of " + StaffProvisioning.PLATFORM_ROLES.stream().sorted().toList());
		}
		return staff.withRole(role).stream().map(m -> new StaffView(m.username(), m.displayName(), m.email())).toList();
	}
}
