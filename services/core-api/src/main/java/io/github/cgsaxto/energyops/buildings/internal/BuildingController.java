package io.github.cgsaxto.energyops.buildings.internal;

import java.math.BigDecimal;
import java.net.URI;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

import io.github.cgsaxto.energyops.buildings.BuildingDirectory.PlannedActivity;
import io.github.cgsaxto.energyops.buildings.Mprn;
import io.github.cgsaxto.energyops.buildings.internal.TariffService.TariffPeriod;
import io.github.cgsaxto.energyops.buildings.internal.BuildingService.BuildingView;

import org.springframework.format.annotation.DateTimeFormat;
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
import org.springframework.web.bind.annotation.RequestParam;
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

	private final TariffService tariffs;

	BuildingController(BuildingService service, TariffService tariffs) {
		this.service = service;
		this.tariffs = tariffs;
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
				request.latitude(), request.longitude(), request.stationId(), request.openingTime(),
				request.closingTime(), caller.getName());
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

	record Tariff(LocalDate validFrom, BigDecimal dayRateEurPerKwh, BigDecimal nightRateEurPerKwh,
			BigDecimal emissionFactorKgPerKwh) {
	}

	@GetMapping("/{code}/tariffs")
	@PreAuthorize(READERS)
	@Operation(summary = "The building's tariff periods, oldest first (BLD-03)")
	List<TariffPeriod> tariffs(@PathVariable String code, Authentication caller) {
		return tariffs.list(code, service.scopeOf(caller));
	}

	@PostMapping("/{code}/tariffs")
	@PreAuthorize("hasRole('ENERGY_MANAGER')")
	@Operation(summary = "A new tariff from validFrom: ends the period covering that day; emission factor defaults")
	ResponseEntity<TariffPeriod> addTariff(@PathVariable String code, @RequestBody Tariff body,
			Authentication caller) {
		TariffPeriod added = tariffs.add(code, body.validFrom(), body.dayRateEurPerKwh(), body.nightRateEurPerKwh(),
				body.emissionFactorKgPerKwh(), caller.getName());
		return ResponseEntity.created(URI.create("/api/v1/buildings/" + code + "/tariffs/" + added.validFrom()))
			.body(added);
	}

	@PutMapping("/{code}/tariffs/{validFrom}")
	@PreAuthorize("hasRole('ENERGY_MANAGER')")
	@Operation(summary = "Correct the rates of the tariff period starting on validFrom")
	TariffPeriod correctTariff(@PathVariable String code,
			@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate validFrom, @RequestBody Tariff body,
			Authentication caller) {
		return tariffs.correct(code, validFrom, body.dayRateEurPerKwh(), body.nightRateEurPerKwh(),
				body.emissionFactorKgPerKwh(), caller.getName());
	}

	record NewPlannedActivity(OffsetDateTime startsAt, OffsetDateTime endsAt, String note) {
	}

	@GetMapping("/{code}/planned-activities")
	@PreAuthorize(READERS)
	@Operation(summary = "Planned activities overlapping [from, to) (BLD-06)")
	List<PlannedActivity> plannedActivities(
			@PathVariable String code, @RequestParam OffsetDateTime from,
			@RequestParam OffsetDateTime to, Authentication caller) {
		return service.plannedActivities(code, service.scopeOf(caller), from.toInstant(), to.toInstant());
	}

	@PostMapping("/{code}/planned-activities")
	@PreAuthorize("hasAnyRole('ENERGY_MANAGER', 'FACILITY_MANAGER')")
	@Operation(summary = "Register a planned activity: its hours are expected to look occupied and are kept out of "
			+ "baseline training")
	ResponseEntity<PlannedActivity> addPlannedActivity(
			@PathVariable String code, @RequestBody NewPlannedActivity body, Authentication caller) {
		var activity = service.addPlannedActivity(code, service.scopeOf(caller),
				body.startsAt() == null ? null : body.startsAt().toInstant(),
				body.endsAt() == null ? null : body.endsAt().toInstant(), body.note(), caller.getName());
		return ResponseEntity.created(URI.create("/api/v1/buildings/" + code + "/planned-activities/" + activity.id()))
			.body(activity);
	}

	@DeleteMapping("/{code}/planned-activities/{id}")
	@PreAuthorize("hasAnyRole('ENERGY_MANAGER', 'FACILITY_MANAGER')")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	@Operation(summary = "Remove a planned activity")
	void removePlannedActivity(@PathVariable String code, @PathVariable UUID id, Authentication caller) {
		service.removePlannedActivity(code, service.scopeOf(caller), id, caller.getName());
	}

	/** @param openingTime operating hours on working days, local time; default 08:00-18:00 */
	record CreateBuilding(
			@NotBlank @Pattern(regexp = "[A-Z]{3}-[0-9]{2}", message = "must look like CRK-01") String code,
			@NotBlank String name,
			String eircode,
			@Positive BigDecimal floorAreaM2,
			@NotNull @DecimalMin("-90") @DecimalMax("90") BigDecimal latitude,
			@NotNull @DecimalMin("-180") @DecimalMax("180") BigDecimal longitude,
			@NotBlank String stationId,
			LocalTime openingTime,
			LocalTime closingTime) {
	}

	/** Every field but the code, which never changes. */
	record UpdateBuilding(
			@NotBlank String name,
			String eircode,
			@Positive BigDecimal floorAreaM2,
			@NotNull @DecimalMin("-90") @DecimalMax("90") BigDecimal latitude,
			@NotNull @DecimalMin("-180") @DecimalMax("180") BigDecimal longitude,
			@NotBlank String stationId,
			@NotNull LocalTime openingTime,
			@NotNull LocalTime closingTime) {
	}

	@PutMapping("/{code}")
	@PreAuthorize("hasRole('ENERGY_MANAGER')")
	@Operation(summary = "Update a building, including its operating hours (BLD-01); the code can't change")
	BuildingView update(@PathVariable String code, @Valid @RequestBody UpdateBuilding body, Authentication caller) {
		return service.update(code, body.name(), body.eircode(), body.floorAreaM2(), body.latitude(), body.longitude(),
				body.stationId(), body.openingTime(), body.closingTime(), caller.getName());
	}

	@DeleteMapping("/{code}")
	@PreAuthorize("hasRole('ENERGY_MANAGER')")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	@Operation(summary = "Delete a building registered by mistake: no meters, analyses or cases")
	void delete(@PathVariable String code, Authentication caller) {
		service.delete(code, caller.getName());
	}

	record UpdateMeter(String serialNumber) {
	}

	@PutMapping("/{code}/meters/{mprn}")
	@PreAuthorize("hasRole('ENERGY_MANAGER')")
	@Operation(summary = "Update a meter's serial number (BLD-02); MPRN and interval length are fixed")
	BuildingView updateMeter(@PathVariable String code, @PathVariable String mprn, @RequestBody UpdateMeter body,
			Authentication caller) {
		return service.updateMeter(code, new Mprn(mprn), body.serialNumber(), caller.getName());
	}

	@DeleteMapping("/{code}/meters/{mprn}")
	@PreAuthorize("hasRole('ENERGY_MANAGER')")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	@Operation(summary = "Remove a meter registered by mistake: no readings, findings or cases")
	void removeMeter(@PathVariable String code, @PathVariable String mprn, Authentication caller) {
		service.removeMeter(code, new Mprn(mprn), caller.getName());
	}

	record AddMeter(@NotBlank @Pattern(regexp = "[0-9]{11}", message = "must be 11 digits") String mprn,
			String serialNumber) {
	}
}
