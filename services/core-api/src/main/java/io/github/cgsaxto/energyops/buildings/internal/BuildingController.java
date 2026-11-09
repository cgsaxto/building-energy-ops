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

import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Building and meter configuration (BLD-01, BLD-02). Facility managers get building-scoped read access in
 * Phase 4, together with assignments (ADR-0007); until then reads are limited to energy managers and viewers.
 */
@RestController
@RequestMapping("/api/v1/buildings")
class BuildingController {

	private final BuildingService service;

	BuildingController(BuildingService service) {
		this.service = service;
	}

	@GetMapping
	@PreAuthorize("hasAnyRole('ENERGY_MANAGER', 'VIEWER')")
	@Operation(summary = "All buildings with their meters")
	List<BuildingView> list() {
		return service.list();
	}

	@GetMapping("/{code}")
	@PreAuthorize("hasAnyRole('ENERGY_MANAGER', 'VIEWER')")
	@Operation(summary = "One building with its meters")
	BuildingView get(@PathVariable String code) {
		return service.get(code);
	}

	@PostMapping
	@PreAuthorize("hasRole('ENERGY_MANAGER')")
	@Operation(summary = "Register a building")
	ResponseEntity<BuildingView> create(@Valid @RequestBody CreateBuilding request) {
		BuildingView created = service.create(request.code(), request.name(), request.eircode(), request.floorAreaM2(),
				request.latitude(), request.longitude(), request.stationId());
		return ResponseEntity.created(URI.create("/api/v1/buildings/" + created.code())).body(created);
	}

	@PostMapping("/{code}/meters")
	@PreAuthorize("hasRole('ENERGY_MANAGER')")
	@Operation(summary = "Register a meter (MPRN) for a building")
	ResponseEntity<BuildingView> addMeter(@PathVariable String code, @Valid @RequestBody AddMeter request) {
		BuildingView updated = service.addMeter(code, new Mprn(request.mprn()), request.serialNumber());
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
