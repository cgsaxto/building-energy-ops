package io.github.cgsaxto.energyops.cases.internal;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.UUID;

import tools.jackson.databind.json.JsonMapper;

import io.github.cgsaxto.energyops.cases.domain.AnomalyCase;
import io.github.cgsaxto.energyops.cases.domain.AnomalyCase.Snapshot;
import io.github.cgsaxto.energyops.cases.domain.CaseChange;
import io.github.cgsaxto.energyops.cases.domain.CaseState;
import io.github.cgsaxto.energyops.cases.domain.CaseType;
import io.github.cgsaxto.energyops.cases.domain.DismissReason;
import io.github.cgsaxto.energyops.cases.domain.RootCause;
import io.github.cgsaxto.energyops.cases.domain.Severity;
import io.github.cgsaxto.energyops.shared.id.Uuids;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Cases, their history and occurrences (V013). Callers run inside a transaction. */
@Repository
class CaseRepository {

	enum Source {
		ANOMALY_CANDIDATE, DATA_QUALITY_FINDING
	}

	/**
	 * @param unassessedDays inside firstDay..lastDay, not judged (anomaly candidates only; 6b-3)
	 * @param excessKwh      anomaly candidates only
	 * @param estCostEur     anomaly candidates only
	 * @param findingType    data-quality findings only
	 */
	record Occurrence(Source source, UUID sourceId, LocalDate firstDay, LocalDate lastDay,
			List<LocalDate> unassessedDays, BigDecimal excessKwh, BigDecimal estCostEur, String findingType) {

		Occurrence {
			unassessedDays = List.copyOf(unassessedDays);
		}
	}

	private final JdbcClient jdbc;

	private final JsonMapper json;

	CaseRepository(JdbcClient jdbc, JsonMapper json) {
		this.jdbc = jdbc;
		this.json = json;
	}

	/** Serialises case opening per subject and type: the transaction holds it until it ends. */
	void lockSubject(UUID buildingId, CaseType type, UUID meterId) {
		jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")
			.param("case:" + buildingId + ":" + type + ":" + meterId).query().singleRow();
	}

	boolean occurrenceRecorded(Source source, UUID sourceId) {
		return jdbc.sql("SELECT EXISTS (SELECT 1 FROM case_occurrence WHERE source = ? AND source_id = ?)")
			.params(source.name(), sourceId).query(Boolean.class).single();
	}

	Optional<AnomalyCase> findOpen(UUID buildingId, CaseType type, UUID meterId) {
		return jdbc.sql("""
				SELECT * FROM anomaly_case
				WHERE building_id = ? AND type = ? AND meter_id IS NOT DISTINCT FROM ?
				  AND state NOT IN ('CLOSED', 'DISMISSED')
				FOR UPDATE
				""").params(buildingId, type.name(), meterId).query(CaseRepository::row).optional();
	}

	Optional<AnomalyCase> findForUpdate(UUID id) {
		return jdbc.sql("SELECT * FROM anomaly_case WHERE id = ? FOR UPDATE").param(id).query(CaseRepository::row)
			.optional();
	}

	Optional<AnomalyCase> find(UUID id) {
		return jdbc.sql("SELECT * FROM anomaly_case WHERE id = ?").param(id).query(CaseRepository::row).optional();
	}

	/** Cases whose SLA clock runs: not yet acknowledged, or acknowledged and not yet resolved. */
	List<AnomalyCase> runningSla() {
		return jdbc.sql("SELECT * FROM anomaly_case WHERE state IN ('OPEN', 'ASSIGNED', 'INVESTIGATING')")
			.query(CaseRepository::row).list();
	}

	Optional<AnomalyCase> findByReference(String reference) {
		return jdbc.sql("SELECT * FROM anomaly_case WHERE reference = ?").param(reference)
			.query(CaseRepository::row).optional();
	}

	/** Filters are optional; {@code after} is the last row of the previous page, newest first. */
	List<AnomalyCase> page(Collection<UUID> buildingIds, Collection<String> states, String assignee, Instant afterOpenedAt,
			UUID afterId, int limit) {
		StringBuilder sql = new StringBuilder("SELECT * FROM anomaly_case WHERE true");
		List<Object> params = new ArrayList<>();
		if (buildingIds != null) {
			sql.append(" AND building_id = ANY (?)");
			params.add(buildingIds.toArray(UUID[]::new));
		}
		if (!states.isEmpty()) {
			sql.append(" AND state = ANY (?)");
			params.add(states.toArray(String[]::new));
		}
		if (assignee != null) {
			sql.append(" AND assignee_subject = ?");
			params.add(assignee);
		}
		if (afterOpenedAt != null) {
			sql.append(" AND (opened_at, id) < (?, ?)");
			params.add(utc(afterOpenedAt));
			params.add(afterId);
		}
		sql.append(" ORDER BY opened_at DESC, id DESC LIMIT ?");
		params.add(limit);
		return jdbc.sql(sql.toString()).params(params).query(CaseRepository::row).list();
	}

	record OccurrenceRow(String source, UUID sourceId, LocalDate firstDay, LocalDate lastDay,
			List<LocalDate> unassessedDays, BigDecimal excessKwh, BigDecimal estCostEur, String findingType,
			Instant detectedAt) {
	}

	List<OccurrenceRow> occurrences(UUID caseId) {
		return jdbc.sql("SELECT * FROM case_occurrence WHERE case_id = ? ORDER BY detected_at, first_day")
			.param(caseId)
			.query((rs, n) -> new OccurrenceRow(rs.getString("source"), rs.getObject("source_id", UUID.class),
					rs.getObject("first_day", LocalDate.class), rs.getObject("last_day", LocalDate.class),
					dates(rs, "unassessed_days"), rs.getBigDecimal("excess_kwh"), rs.getBigDecimal("est_cost_eur"),
					rs.getString("finding_type"), instant(rs, "detected_at")))
			.list();
	}

	record EventRow(String kind, String from, String to, String actor, String details, Instant at) {
	}

	List<EventRow> history(UUID caseId) {
		return jdbc.sql("SELECT * FROM case_event WHERE case_id = ? ORDER BY seq").param(caseId)
			.query((rs, n) -> new EventRow(rs.getString("kind"), rs.getString("from_state"), rs.getString("to_state"),
					rs.getString("actor_subject"), rs.getString("details"), instant(rs, "at")))
			.list();
	}

	record CommentRow(UUID id, String author, String body, Instant at) {
	}

	List<CommentRow> comments(UUID caseId) {
		return jdbc.sql("SELECT * FROM case_comment WHERE case_id = ? ORDER BY seq").param(caseId)
			.query((rs, n) -> new CommentRow(rs.getObject("id", UUID.class), rs.getString("author_subject"),
					rs.getString("body"), instant(rs, "at")))
			.list();
	}

	CommentRow addComment(UUID caseId, String author, String body, Instant at) {
		UUID id = Uuids.v7();
		jdbc.sql("INSERT INTO case_comment (id, case_id, author_subject, body, at) VALUES (?, ?, ?, ?, ?)")
			.params(id, caseId, author, body, utc(at)).update();
		return new CommentRow(id, author, body, at);
	}

	/** The next EN-<year>-<nnnn> for a case opened in that Europe/Dublin year. */
	String nextReference(int year) {
		int number = jdbc.sql("""
				INSERT INTO case_reference_counter (year, last_number) VALUES (?, 1)
				ON CONFLICT (year) DO UPDATE SET last_number = case_reference_counter.last_number + 1
				RETURNING last_number
				""").param(year).query(Integer.class).single();
		return "EN-%d-%04d".formatted(year, number);
	}

	void insert(AnomalyCase anomalyCase) {
		Snapshot s = anomalyCase.snapshot();
		jdbc.sql("""
				INSERT INTO anomaly_case (id, reference, building_id, meter_id, type, state, severity, assignee_subject,
				                          opened_at, ack_due_on, resolve_due_on, acknowledged_at, root_cause,
				                          root_cause_note, action_taken, resolved_at, dismiss_reason, closing_note,
				                          reopen_count, extensions, unverified, version)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)
				""").params(s.id(), s.reference(), s.buildingId(), s.meterId(), s.type().name(), s.state().name(),
					s.severity().name(), s.assignee(), utc(s.openedAt()), s.acknowledgeBy(), s.resolveBy(),
					utc(s.acknowledgedAt()), name(s.rootCause()), s.rootCauseNote(), s.actionTaken(),
					utc(s.resolvedAt()), name(s.dismissReason()), s.closingNote(), s.reopenCount(), s.extensions(),
					s.unverified())
			.update();
	}

	/**
	 * Writes the case if nobody else changed it since it was read (optimistic locking).
	 *
	 * @throws StaleCaseException if the stored version moved on
	 */
	void update(AnomalyCase anomalyCase) {
		Snapshot s = anomalyCase.snapshot();
		int rows = jdbc.sql("""
				UPDATE anomaly_case SET state = ?, severity = ?, assignee_subject = ?, resolve_due_on = ?,
				       acknowledged_at = ?, root_cause = ?, root_cause_note = ?, action_taken = ?, resolved_at = ?,
				       dismiss_reason = ?, closing_note = ?, reopen_count = ?, extensions = ?, unverified = ?,
				       version = version + 1, updated_at = now()
				WHERE id = ? AND version = ?
				""").params(s.state().name(), s.severity().name(), s.assignee(), s.resolveBy(), utc(s.acknowledgedAt()),
					name(s.rootCause()), s.rootCauseNote(), s.actionTaken(), utc(s.resolvedAt()),
					name(s.dismissReason()), s.closingNote(), s.reopenCount(), s.extensions(), s.unverified(), s.id(),
					s.version())
			.update();
		if (rows == 0) {
			throw new StaleCaseException("Case " + s.reference() + " was changed by someone else; reload it");
		}
	}

	void appendEvent(UUID caseId, CaseChange change, Instant at) {
		jdbc.sql("""
				INSERT INTO case_event (id, case_id, kind, from_state, to_state, actor_subject, details, at)
				VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?)
				""").params(Uuids.v7(), caseId, change.kind(), name(change.from()), change.to().name(), change.subject(),
					json.writeValueAsString(change.details()), utc(at))
			.update();
	}

	void insertOccurrence(UUID caseId, Occurrence o, Instant at) {
		jdbc.sql("""
				INSERT INTO case_occurrence (id, case_id, source, source_id, first_day, last_day, unassessed_days,
				                             excess_kwh, est_cost_eur, finding_type, detected_at)
				VALUES (?, ?, ?, ?, ?, ?, CAST(? AS date[]), ?, ?, ?, ?)
				""").params(Uuids.v7(), caseId, o.source().name(), o.sourceId(), o.firstDay(), o.lastDay(),
					o.unassessedDays().stream().map(LocalDate::toString).collect(Collectors.joining(",", "{", "}")),
					o.excessKwh(), o.estCostEur(), o.findingType(), utc(at))
			.update();
	}

	private static List<LocalDate> dates(ResultSet rs, String column) throws SQLException {
		java.sql.Array array = rs.getArray(column);
		if (array == null) {
			return List.of();
		}
		List<LocalDate> days = new ArrayList<>();
		for (Object d : (Object[]) array.getArray()) {
			days.add(((java.sql.Date) d).toLocalDate());
		}
		return List.copyOf(days);
	}

	private static AnomalyCase row(ResultSet rs, int n) throws SQLException {
		return AnomalyCase.restore(new Snapshot(rs.getObject("id", UUID.class), rs.getString("reference"),
				rs.getObject("building_id", UUID.class), rs.getObject("meter_id", UUID.class),
				CaseType.valueOf(rs.getString("type")), CaseState.valueOf(rs.getString("state")),
				Severity.valueOf(rs.getString("severity")), rs.getString("assignee_subject"), instant(rs, "opened_at"),
				rs.getObject("ack_due_on", LocalDate.class), rs.getObject("resolve_due_on", LocalDate.class),
				instant(rs, "acknowledged_at"), value(RootCause.class, rs.getString("root_cause")),
				rs.getString("root_cause_note"), rs.getString("action_taken"), instant(rs, "resolved_at"),
				value(DismissReason.class, rs.getString("dismiss_reason")), rs.getString("closing_note"),
				rs.getInt("reopen_count"), rs.getInt("extensions"), rs.getBoolean("unverified"), rs.getLong("version")));
	}

	private static Instant instant(ResultSet rs, String column) throws SQLException {
		OffsetDateTime t = rs.getObject(column, OffsetDateTime.class);
		return t == null ? null : t.toInstant();
	}

	private static OffsetDateTime utc(Instant t) {
		return t == null ? null : t.atOffset(ZoneOffset.UTC);
	}

	private static String name(Enum<?> e) {
		return e == null ? null : e.name();
	}

	private static <E extends Enum<E>> E value(Class<E> type, String name) {
		return name == null ? null : Enum.valueOf(type, name);
	}
}
