package io.github.cgsaxto.energyops.buildings.internal;

import java.time.LocalDate;
import java.util.List;

import io.swagger.v3.oas.annotations.Operation;

import io.github.cgsaxto.energyops.buildings.internal.OrganisationCalendarService.NonWorkingDay;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** BLD-05: organisation non-working days, managed by the energy manager and readable by every staff role. */
@RestController
@RequestMapping("/api/v1/organisation/non-working-days")
class OrganisationCalendarController {

	private final OrganisationCalendarService service;

	OrganisationCalendarController(OrganisationCalendarService service) {
		this.service = service;
	}

	@GetMapping
	@PreAuthorize("hasAnyRole('ENERGY_MANAGER', 'FACILITY_MANAGER', 'VIEWER')")
	@Operation(summary = "Organisation non-working days between from and to (inclusive)")
	List<NonWorkingDay> list(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
			@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
		return service.list(from, to);
	}

	record Note(String note) {
	}

	@PutMapping("/{day}")
	@PreAuthorize("hasRole('ENERGY_MANAGER')")
	@Operation(summary = "Make a day an organisation non-working day (or change its note)")
	NonWorkingDay put(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate day,
			@RequestBody Note body, Authentication caller) {
		return service.put(day, body.note(), caller.getName());
	}

	@DeleteMapping("/{day}")
	@PreAuthorize("hasRole('ENERGY_MANAGER')")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	@Operation(summary = "Make a day a normal working day again")
	void remove(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate day, Authentication caller) {
		service.remove(day, caller.getName());
	}
}
