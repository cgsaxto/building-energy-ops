package io.github.cgsaxto.energyops.buildings.internal;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import io.github.cgsaxto.energyops.buildings.BuildingAccess;
import io.github.cgsaxto.energyops.buildings.BuildingConfigChanged;
import io.github.cgsaxto.energyops.buildings.BuildingDirectory;
import io.github.cgsaxto.energyops.buildings.BuildingScope;
import io.github.cgsaxto.energyops.buildings.MeterDirectory;
import io.github.cgsaxto.energyops.buildings.Mprn;
import io.github.cgsaxto.energyops.shared.error.ConflictException;
import io.github.cgsaxto.energyops.shared.error.NotFoundException;
import io.github.cgsaxto.energyops.shared.id.Uuids;
import io.github.cgsaxto.energyops.staff.StaffDirectory;
import io.github.cgsaxto.energyops.staff.StaffDirectory.StaffMember;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
class BuildingService implements MeterDirectory, BuildingDirectory, BuildingAccess {

	static final String FACILITY_MANAGER = "FACILITY_MANAGER";

	private static final Set<String> SEE_ALL = Set.of("ROLE_ENERGY_MANAGER", "ROLE_VIEWER", "ROLE_ADMIN");

	private final BuildingRepository buildings;

	private final MeterRepository meters;

	private final JdbcClient jdbc;

	private final StaffDirectory staff;

	private final ApplicationEventPublisher events;

	private final Clock clock;

	BuildingService(BuildingRepository buildings, MeterRepository meters, JdbcClient jdbc, StaffDirectory staff,
			ApplicationEventPublisher events, Optional<Clock> clock) {
		this.buildings = buildings;
		this.meters = meters;
		this.jdbc = jdbc;
		this.staff = staff;
		this.events = events;
		this.clock = clock.orElse(Clock.systemUTC());
	}

	@Override
	public BuildingScope scopeOf(Authentication caller) {
		Set<String> authorities = caller.getAuthorities().stream().map(GrantedAuthority::getAuthority)
			.collect(Collectors.toSet());
		if (authorities.stream().anyMatch(SEE_ALL::contains)) {
			return BuildingScope.ALL;
		}
		if (authorities.contains("ROLE_" + FACILITY_MANAGER)) {
			return BuildingScope.only(jdbc.sql("SELECT building_id FROM building_assignment WHERE subject = ?")
				.param(caller.getName()).query(UUID.class).list());
		}
		return BuildingScope.NONE;
	}

	@Override
	public Map<Mprn, MeterRef> findByMprns(Collection<Mprn> mprns) {
		if (mprns.isEmpty()) {
			return Map.of();
		}
		List<Meter> found = meters.findByMprnIn(mprns.stream().map(Mprn::value).toList());
		Map<UUID, Building> byId = buildings.findAllById(found.stream().map(Meter::buildingId).toList()).stream()
			.collect(Collectors.toMap(Building::id, Function.identity()));
		return found.stream().collect(Collectors.toMap(Meter::mprn,
				m -> new MeterRef(m.id(), m.buildingId(), byId.get(m.buildingId()).code(), m.mprn())));
	}

	@Override
	public Optional<MeterRef> byId(UUID meterId) {
		return meters.findById(meterId).map(m -> new MeterRef(m.id(), m.buildingId(),
				buildings.findById(m.buildingId()).map(Building::code).orElseThrow(), m.mprn()));
	}

	@Override
	public Optional<BuildingInfo> building(UUID buildingId) {
		return buildings.findById(buildingId).map(this::info);
	}

	@Override
	public Optional<BuildingInfo> building(String code, BuildingScope scope) {
		return buildings.findByCode(code).map(b -> info(inScope(b, scope)));
	}

	@Override
	public Optional<Tariff> tariffOn(UUID buildingId, LocalDate day) {
		return jdbc.sql("""
				SELECT day_rate_eur_kwh, night_rate_eur_kwh, emission_factor_kg_kwh FROM tariff
				WHERE building_id = ? AND valid_from <= ? AND (valid_to IS NULL OR valid_to > ?)
				ORDER BY valid_from DESC LIMIT 1
				""").params(buildingId, day, day)
			.query((rs, n) -> new Tariff(rs.getBigDecimal(1), rs.getBigDecimal(2), rs.getBigDecimal(3))).optional();
	}

	@Override
	public List<String> facilityManagers(UUID buildingId) {
		return assignedSubjects(List.of(buildingId)).getOrDefault(buildingId, List.of()).stream()
			.filter(subject -> staff.bySubject(subject).map(m -> m.hasRole(FACILITY_MANAGER)).orElse(false))
			.toList();
	}

	/** building_assignment is this module's table; names come from the staff module's API, not its table. */
	private Map<UUID, List<String>> assignedSubjects(List<UUID> buildingIds) {
		if (buildingIds.isEmpty()) {
			return Map.of();
		}
		Map<UUID, List<String>> byBuilding = new HashMap<>();
		jdbc.sql("SELECT building_id, subject FROM building_assignment WHERE building_id = ANY (?) ORDER BY subject")
			.param(buildingIds.toArray(UUID[]::new))
			.query(rs -> {
				byBuilding.computeIfAbsent(rs.getObject("building_id", UUID.class), id -> new ArrayList<>())
					.add(rs.getString("subject"));
			});
		return byBuilding;
	}

	@Override
	public List<PlannedActivity> plannedActivities(UUID buildingId, Instant from, Instant to) {
		return jdbc.sql("""
				SELECT id, starts_at, ends_at, note FROM planned_activity
				WHERE building_id = ? AND starts_at < ? AND ends_at > ? ORDER BY starts_at
				""").params(buildingId, to.atOffset(ZoneOffset.UTC), from.atOffset(ZoneOffset.UTC))
			.query((rs, n) -> new PlannedActivity(rs.getObject("id", UUID.class),
					rs.getObject("starts_at", OffsetDateTime.class).toInstant(),
					rs.getObject("ends_at", OffsetDateTime.class).toInstant(), rs.getString("note")))
			.list();
	}

	/** Planned activities of a building the caller may see, overlapping {@code [from, to)}. */
	List<PlannedActivity> plannedActivities(String code, BuildingScope scope, Instant from,
			Instant to) {
		return plannedActivities(inScope(find(code), scope).id(), from, to);
	}

	/** BLD-06. At most 14 days long; facility managers for their own buildings. */
	@Transactional
	PlannedActivity addPlannedActivity(String code, BuildingScope scope, Instant startsAt,
			Instant endsAt, String note, String actor) {
		Building building = inScope(find(code), scope);
		if (startsAt == null || endsAt == null || !endsAt.isAfter(startsAt)) {
			throw new IllegalArgumentException("endsAt must be after startsAt");
		}
		if (Duration.between(startsAt, endsAt).compareTo(Duration.ofDays(14)) > 0) {
			throw new IllegalArgumentException("A planned activity lasts at most 14 days");
		}
		if (note == null || note.isBlank() || note.length() > 500) {
			throw new IllegalArgumentException("A note of 1 to 500 characters is required");
		}
		PlannedActivity activity = new PlannedActivity(Uuids.v7(), startsAt, endsAt, note.strip());
		jdbc.sql("""
				INSERT INTO planned_activity (id, building_id, starts_at, ends_at, note, created_by, created_at)
				VALUES (?, ?, ?, ?, ?, ?, ?)
				""").params(activity.id(), building.id(), startsAt.atOffset(ZoneOffset.UTC),
					endsAt.atOffset(ZoneOffset.UTC), activity.note(), actor,
					clock.instant().atOffset(ZoneOffset.UTC))
			.update();
		changed("PLANNED_ACTIVITY_ADDED", building, actor, Map.of("id", activity.id().toString(), "startsAt",
				startsAt.toString(), "endsAt", endsAt.toString(), "note", activity.note()));
		return activity;
	}

	@Transactional
	void removePlannedActivity(String code, BuildingScope scope, UUID id, String actor) {
		Building building = inScope(find(code), scope);
		int removed = jdbc.sql("DELETE FROM planned_activity WHERE id = ? AND building_id = ?")
			.params(id, building.id()).update();
		if (removed == 0) {
			throw new NotFoundException("No planned activity " + id + " for " + code);
		}
		changed("PLANNED_ACTIVITY_REMOVED", building, actor, Map.of("id", id.toString()));
	}

	private static Building inScope(Building building, BuildingScope scope) {
		if (!scope.includes(building.id())) {
			throw new AccessDeniedException("Not assigned to building " + building.code());
		}
		return building;
	}

	@Override
	public List<BuildingSummary> visible(BuildingScope scope) {
		List<Building> visible = buildings.findAllByOrderByCode().stream().filter(b -> scope.includes(b.id())).toList();
		Map<UUID, List<Meter>> byBuilding = meters.findByBuildingIdIn(visible.stream().map(Building::id).toList())
			.stream().collect(Collectors.groupingBy(Meter::buildingId));
		return visible.stream().map(b -> new BuildingSummary(b.id(), b.code(), b.name(),
				byBuilding.getOrDefault(b.id(), List.of()).stream().map(Meter::id).toList())).toList();
	}

	private BuildingInfo info(Building b) {
		return new BuildingInfo(b.id(), b.code(), b.stationId(), b.openingTime(), b.closingTime(),
				meters.findByBuildingIdOrderByMprn(b.id()).stream().map(Meter::id).toList());
	}

	List<BuildingView> list(BuildingScope scope) {
		List<Building> visible = buildings.findAllByOrderByCode().stream().filter(b -> scope.includes(b.id())).toList();
		List<UUID> ids = visible.stream().map(Building::id).toList();
		Map<UUID, List<Meter>> metersByBuilding = meters.findByBuildingIdIn(ids).stream()
			.collect(Collectors.groupingBy(Meter::buildingId));
		Map<UUID, List<String>> managers = facilityManagers(ids);
		return visible.stream().map(b -> view(b, metersByBuilding.getOrDefault(b.id(), List.of()),
				managers.getOrDefault(b.id(), List.of()))).toList();
	}

	BuildingView get(String code, BuildingScope scope) {
		Building building = inScope(find(code), scope);
		return view(building, meters.findByBuildingIdOrderByMprn(building.id()),
				facilityManagers(List.of(building.id())).getOrDefault(building.id(), List.of()));
	}

	/** BLD-04. Idempotent. The assignee must be a known facility manager (ADR-0022: logged in once, or seeded). */
	@Transactional
	void assign(String code, String username, String actor) {
		Building building = find(code);
		StaffMember member = staff.byUsername(username).orElseThrow(() -> new NotFoundException(
				"No staff member " + username + "; people appear once they have logged in"));
		if (!member.hasRole(FACILITY_MANAGER)) {
			throw new IllegalArgumentException(username + " is not a facility manager");
		}
		int added = jdbc.sql("INSERT INTO building_assignment (building_id, subject) VALUES (?, ?) ON CONFLICT DO NOTHING")
			.params(building.id(), member.subject()).update();
		if (added == 1) {
			changed("FACILITY_MANAGER_ASSIGNED", building, actor, Map.of("username", username));
		}
	}

	/** Idempotent. */
	@Transactional
	void unassign(String code, String username, String actor) {
		Building building = find(code);
		staff.byUsername(username).ifPresent(member -> {
			int removed = jdbc.sql("DELETE FROM building_assignment WHERE building_id = ? AND subject = ?")
				.params(building.id(), member.subject()).update();
			if (removed == 1) {
				changed("FACILITY_MANAGER_UNASSIGNED", building, actor, Map.of("username", username));
			}
		});
	}

	/** AUD-01: announced for the audit module, in the transaction that made the change. */
	private void changed(String action, Building building, String actor, Map<String, String> details) {
		events.publishEvent(new BuildingConfigChanged(Uuids.v7(), action, building.id(), building.code(), actor,
				details, clock.instant()));
	}

	private Building find(String code) {
		return buildings.findByCode(code).orElseThrow(() -> new NotFoundException("No building with code " + code));
	}

	/** Usernames of the facility managers assigned to each building. */
	private Map<UUID, List<String>> facilityManagers(List<UUID> buildingIds) {
		Map<UUID, List<String>> usernames = new HashMap<>();
		assignedSubjects(buildingIds).forEach((building, subjects) -> usernames.put(building, subjects.stream()
			.map(subject -> staff.bySubject(subject).map(StaffMember::username).orElse(subject)).sorted().toList()));
		return usernames;
	}

	@Transactional
	BuildingView create(String code, String name, String eircode, BigDecimal floorAreaM2, BigDecimal latitude,
			BigDecimal longitude, String stationId, LocalTime openingTime, LocalTime closingTime, String actor) {
		LocalTime opens = openingTime != null ? openingTime : LocalTime.of(8, 0);
		LocalTime closes = closingTime != null ? closingTime : LocalTime.of(18, 0);
		requireHours(opens, closes);
		if (buildings.existsByCode(code)) {
			throw new ConflictException("Building " + code + " already exists");
		}
		boolean stationExists = jdbc.sql("SELECT EXISTS (SELECT 1 FROM weather_station WHERE id = ?)")
			.param(stationId).query(Boolean.class).single();
		if (!stationExists) {
			throw new NotFoundException("No weather station " + stationId);
		}
		Building created = new Building(code, name, eircode, floorAreaM2, latitude, longitude, stationId);
		created.operatingHours(opens, closes);
		Building building = buildings.save(created);
		changed("BUILDING_CREATED", building, actor, Map.of("name", name, "stationId", stationId, "operatingHours",
				opens + "-" + closes));
		return view(building, List.of(), List.of());
	}

	/** BLD-01: replaces every field but the code; the audit records what changed. */
	@Transactional
	BuildingView update(String code, String name, String eircode, BigDecimal floorAreaM2, BigDecimal latitude,
			BigDecimal longitude, String stationId, LocalTime openingTime, LocalTime closingTime, String actor) {
		Building building = find(code);
		requireHours(openingTime, closingTime);
		requireStation(stationId);
		Map<String, String> changes = new java.util.TreeMap<>();
		diff(changes, "name", building.name(), name);
		diff(changes, "eircode", building.eircode(), eircode);
		diff(changes, "floorAreaM2", building.floorAreaM2(), floorAreaM2);
		diff(changes, "latitude", building.latitude(), latitude);
		diff(changes, "longitude", building.longitude(), longitude);
		diff(changes, "stationId", building.stationId(), stationId);
		diff(changes, "openingTime", building.openingTime(), openingTime);
		diff(changes, "closingTime", building.closingTime(), closingTime);
		building.update(name, eircode, floorAreaM2, latitude, longitude, stationId, openingTime, closingTime);
		buildings.saveAndFlush(building);
		if (!changes.isEmpty()) {
			changed("BUILDING_UPDATED", building, actor, changes);
		}
		return view(building, meters.findByBuildingIdOrderByMprn(building.id()),
				facilityManagers(List.of(building.id())).getOrDefault(building.id(), List.of()));
	}

	/**
	 * Only a building registered by mistake can go: no meters, and nothing in other modules (analyses, cases)
	 * refers to it. Its own tariffs, assignments and planned activities go with it.
	 */
	@Transactional
	void delete(String code, String actor) {
		Building building = find(code);
		if (!meters.findByBuildingIdOrderByMprn(building.id()).isEmpty()) {
			throw new ConflictException("Building " + code + " still has meters; remove them first");
		}
		try {
			for (String table : new String[] { "tariff", "building_assignment", "planned_activity" }) {
				jdbc.sql("DELETE FROM " + table + " WHERE building_id = ?").param(building.id()).update();
			}
			jdbc.sql("DELETE FROM building WHERE id = ?").param(building.id()).update();
		}
		catch (org.springframework.dao.DataIntegrityViolationException e) {
			throw new ConflictException("Building " + code + " has analyses or cases and can't be deleted");
		}
		changed("BUILDING_DELETED", building, actor, Map.of());
	}

	@Transactional
	BuildingView updateMeter(String code, Mprn mprn, String serialNumber, String actor) {
		Building building = find(code);
		Meter meter = meterOf(building, mprn);
		String previous = meter.serialNumber();
		meter.serialNumber(serialNumber);
		meters.saveAndFlush(meter);
		if (!java.util.Objects.equals(previous, serialNumber)) {
			Map<String, String> details = new java.util.TreeMap<>(Map.of("mprn", mprn.value()));
			details.put("serialNumber", String.valueOf(previous) + " -> " + serialNumber);
			changed("METER_UPDATED", building, actor, details);
		}
		return view(building, meters.findByBuildingIdOrderByMprn(building.id()),
				facilityManagers(List.of(building.id())).getOrDefault(building.id(), List.of()));
	}

	/** Only a meter without readings, findings or cases: history must keep its meter. */
	@Transactional
	void removeMeter(String code, Mprn mprn, String actor) {
		Building building = find(code);
		Meter meter = meterOf(building, mprn);
		try {
			jdbc.sql("DELETE FROM meter WHERE id = ?").param(meter.id()).update();
		}
		catch (org.springframework.dao.DataIntegrityViolationException e) {
			throw new ConflictException("Meter " + mprn + " has readings or cases and can't be removed");
		}
		changed("METER_REMOVED", building, actor, Map.of("mprn", mprn.value()));
	}

	private Meter meterOf(Building building, Mprn mprn) {
		return meters.findByBuildingIdOrderByMprn(building.id()).stream().filter(m -> m.mprn().equals(mprn))
			.findFirst().orElseThrow(() -> new NotFoundException("No meter " + mprn + " in " + building.code()));
	}

	private static void requireHours(LocalTime opening, LocalTime closing) {
		if (opening == null || closing == null || !closing.isAfter(opening)) {
			throw new IllegalArgumentException("Operating hours need a closing time after the opening time");
		}
	}

	private void requireStation(String stationId) {
		boolean exists = jdbc.sql("SELECT EXISTS (SELECT 1 FROM weather_station WHERE id = ?)").param(stationId)
			.query(Boolean.class).single();
		if (!exists) {
			throw new NotFoundException("No weather station " + stationId);
		}
	}

	private static void diff(Map<String, String> changes, String field, Object before, Object after) {
		boolean same = before instanceof BigDecimal b && after instanceof BigDecimal a ? b.compareTo(a) == 0
				: java.util.Objects.equals(before, after);
		if (!same) {
			changes.put(field, before + " -> " + after);
		}
	}

	@Transactional
	BuildingView addMeter(String buildingCode, Mprn mprn, String serialNumber, String actor) {
		Building building = find(buildingCode);
		if (meters.existsByMprn(mprn.value())) {
			throw new ConflictException("MPRN " + mprn + " is already registered");
		}
		meters.save(new Meter(building.id(), mprn, serialNumber));
		changed("METER_ADDED", building, actor, Map.of("mprn", mprn.value()));
		return view(building, meters.findByBuildingIdOrderByMprn(building.id()),
				facilityManagers(List.of(building.id())).getOrDefault(building.id(), List.of()));
	}

	private static BuildingView view(Building b, List<Meter> meters, List<String> facilityManagers) {
		return new BuildingView(b.code(), b.name(), b.eircode(), b.floorAreaM2(), b.latitude(), b.longitude(),
				b.stationId(), b.openingTime(), b.closingTime(),
				meters.stream().map(m -> new BuildingView.MeterView(m.mprn().value(), m.serialNumber())).toList(),
				facilityManagers);
	}

	/** @param facilityManagers usernames of the assigned facility managers (BLD-04) */
	record BuildingView(String code, String name, String eircode, BigDecimal floorAreaM2, BigDecimal latitude,
			BigDecimal longitude, String stationId, LocalTime openingTime, LocalTime closingTime,
			List<MeterView> meters, List<String> facilityManagers) {

		record MeterView(String mprn, String serialNumber) {
		}
	}
}
