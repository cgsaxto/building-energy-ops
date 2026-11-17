package io.github.cgsaxto.energyops.audit.internal;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.cgsaxto.energyops.buildings.BuildingConfigChanged;
import io.github.cgsaxto.energyops.buildings.OrganisationCalendarChanged;
import io.github.cgsaxto.energyops.shared.id.Uuids;
import io.github.cgsaxto.energyops.staff.StaffDirectory;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Service;

/**
 * The configuration audit (AUD-01): who changed which building's configuration, and when. Entries are written from
 * the modules' change events, once per event, and never changed (V017).
 */
@Service
class AuditLog {

	private final JdbcClient jdbc;

	private final JsonMapper json;

	private final StaffDirectory staff;

	AuditLog(JdbcClient jdbc, JsonMapper json, StaffDirectory staff) {
		this.jdbc = jdbc;
		this.json = json;
		this.staff = staff;
	}

	@ApplicationModuleListener
	void on(BuildingConfigChanged e) {
		jdbc.sql("""
				INSERT INTO audit_entry (id, at, actor_subject, action, entity_type, entity_id, details, source_key)
				VALUES (?, ?, ?, ?, 'BUILDING', ?, CAST(? AS jsonb), ?)
				ON CONFLICT (source_key) DO NOTHING
				""").params(Uuids.v7(), e.at().atOffset(ZoneOffset.UTC), e.actor(), e.action(), e.buildingCode(),
					json.writeValueAsString(e.details()), "BuildingConfigChanged:" + e.id())
			.update();
	}

	@ApplicationModuleListener
	void on(OrganisationCalendarChanged e) {
		Map<String, String> details = e.note() == null ? Map.of() : Map.of("note", e.note());
		jdbc.sql("""
				INSERT INTO audit_entry (id, at, actor_subject, action, entity_type, entity_id, details, source_key)
				VALUES (?, ?, ?, ?, 'ORGANISATION_CALENDAR', ?, CAST(? AS jsonb), ?)
				ON CONFLICT (source_key) DO NOTHING
				""").params(Uuids.v7(), e.at().atOffset(ZoneOffset.UTC), e.actor(), e.action(), e.day().toString(),
					json.writeValueAsString(details), "OrganisationCalendarChanged:" + e.id())
			.update();
	}

	/** @param actor username, or null for the system */
	record Entry(long seq, Instant at, String actor, String action, String entityType, String entityId,
			JsonNode details) {
	}

	record Page(List<Entry> items, Long nextBefore) {
	}

	/** Newest first; {@code before} is the previous page's {@code nextBefore}. */
	Page page(String entityId, Long before, int limit) {
		List<Entry> rows = jdbc.sql("""
				SELECT * FROM audit_entry
				WHERE (CAST(? AS text) IS NULL OR entity_id = ?) AND (CAST(? AS bigint) IS NULL OR seq < ?)
				ORDER BY seq DESC LIMIT ?
				""").params(entityId, entityId, before, before, limit + 1)
			.query((rs, n) -> new Entry(rs.getLong("seq"), rs.getObject("at", OffsetDateTime.class).toInstant(),
					username(rs.getString("actor_subject")), rs.getString("action"), rs.getString("entity_type"),
					rs.getString("entity_id"), json.readTree(rs.getString("details"))))
			.list();
		boolean more = rows.size() > limit;
		List<Entry> page = more ? rows.subList(0, limit) : rows;
		return new Page(page, more ? page.getLast().seq() : null);
	}

	private String username(String subject) {
		return subject == null ? null : staff.bySubject(subject).map(StaffDirectory.StaffMember::username).orElse(subject);
	}
}
