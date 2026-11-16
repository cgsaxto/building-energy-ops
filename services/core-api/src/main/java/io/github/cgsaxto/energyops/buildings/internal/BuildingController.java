package io.github.cgsaxto.energyops.buildings.internal;

import java.math.BigDecimal;
import java.net.URI;
import java.util.List;

import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

import io.github.cgsaxto.energyops.buildings.Mprn;
import io.github.cgsaxto.energyops.buildings.internal.BuildingService.BuildingView;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Building and meter configuration (BLD-01, BLD-02) and facility-manager assignments (BLD-04). Reads are scoped
 * (ADR-0007): facility managers see the buildings they are assigned to.
 */
@RestController
@RequestMapping("/api/v1/buildings")
class BuildingController {

	static final String READERS = "hasAnyRole('ENERGY_MANAGER', 'VIEWER', 'FACILITY_MANAGER')";

	private final BuildingService service;

	BuildingController(BuildingService service) {
		this.service = service;
	}

	@GetMapping
	@PreAuthorize(READERS)
	@Operation(summary = "The buildings the caller may see, with meters and facility managers")
	List<BuildingView> list(Authentication caller) {
		return service.list(service.scopeOf(caller));
	}

	@GetMapping("/{code}")
	@PreAuthorize(READERS)
	@Operation(summary = "One building with its meters and facility managers")
	BuildingView get(@PathVariable String code, Authentication caller) {
		return service.get(code, service.scopeOf(caller));
	}

	@PutMapping("/{code}/assignments/{username}")
	@PreAuthorize("hasRole('ENERGY_MANAGER')")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	@Operation(summary = "Assign a facility manager to the building (idempotent)")
	void assign(@PathVariable String code, @PathVariable String username, Authentication caller) {
		service.assign(code, username, caller.getName());
	}

	@DeleteMapping("/{code}/assignments/{username}")
	@PreAuthorize("hasRole('ENERGY_MANAGER')")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	@Operation(summary = "Remove a facility manager from the building (idempotent)")
	void unassign(@PathVariable String code, @PathVariable String username, Authentication caller) {
		service.unassign(code, username, caller.getName());
	}

	@PostMapping
	@PreAuthorize("hasRole('ENERGY_MANAGER')")
	@Operation(summary = "Register a building")
	ResponseEntity<BuildingView> create(@Valid @RequestBody CreateBuilding request, Authentication caller) {
		BuildingView created = service.create(request.code(), request.name(), request.eircode(), request.floorAreaM2(),
				request.latitude(), request.longitude(), request.stationId(), caller.getName());
		return ResponseEntity.created(URI.create("/api/v1/buildings/" + created.code())).body(created);
	}

	@PostMapping("/{code}/meters")
	@PreAuthorize("hasRole('ENERGY_MANAGER')")
	@Operation(summary = "Register a meter (MPRN) for a building")
	ResponseEntity<BuildingView> addMeter(@PathVariable String code, @Valid @RequestBody AddMeter request,
			Authentication caller) {
		BuildingView updated = service.addMeter(code, new Mprn(request.mprn()), request.serialNumber(),
				caller.getName());
		return ResponseEntity.created(URI.create("/api/v1/buildings/" + code)).body(updated);
	}

	record CreateBuilding(
			@NotBlank @Pattern(regexp = "[A-Z]{3}-[0-9]{2}", message = "must look like CRK-01") String code,
			@NotBlank String name,
			String eircode,
			@Positive BigDecimal floorAreaM2,
			@NotNull @DecimalMin("-90") @DecimalMax("90") BigDecimal latitude,
			@NotNull @DecimalMin("-180") @DecimalMax("180") BigDecimal longitude,
			@NotBlank String stationId) {
	}

	record AddMeter(@NotBlank @Pattern(regexp = "[0-9]{11}", message = "must be 11 digits") String mprn,
			String serialNumber) {
	}
}
