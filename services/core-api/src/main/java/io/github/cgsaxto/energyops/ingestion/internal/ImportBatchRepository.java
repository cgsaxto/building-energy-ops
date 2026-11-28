package io.github.cgsaxto.energyops.ingestion.internal;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import io.github.cgsaxto.energyops.ingestion.domain.Rejection;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** {@code import_batch} via SQL: JSONB report columns and row locking are clearer than with JPA (ADR-0020). */
@Repository
class ImportBatchRepository {

	static final String RECEIVED = "RECEIVED";

	private static final List<String> ROW_COLUMNS = List.of("data", "accepted", "rejected", "rejected_counted",
			"exempt_ambiguous", "ignored_export", "duplicate_identical", "new", "unchanged", "confirmed", "revised",
			"superseded_on_arrival");

	private final JdbcClient jdbc;

	private final JsonMapper json;

	private final IngestionMetrics metrics;

	ImportBatchRepository(JdbcClient jdbc, JsonMapper json, IngestionMetrics metrics) {
		this.metrics = metrics;
		this.jdbc = jdbc;
		this.json = json;
	}

	record NewBatch(UUID id, String source, String originalFilename, String fileSha256, long sizeBytes, String s3Key,
			Instant sourceAsOf, boolean sourceAsOfExplicit, Instant receivedAt, String submittedBy) {
	}

	record Successful(UUID id, Instant sourceAsOf) {
	}

	record Claimed(UUID id, int attempts) {
	}

	record Pending(UUID id, long batchSeq, String status, String originalFilename, String fileSha256, String s3Key,
			Instant sourceAsOf, boolean sourceAsOfExplicit) {
	}

	void insertReceived(NewBatch b) {
		jdbc.sql("""
				INSERT INTO import_batch (id, source, original_filename, file_sha256, size_bytes, s3_key, source_as_of,
				                          source_as_of_explicit, received_at, submitted_by, status)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'RECEIVED')
				""")
			.params(b.id(), b.source(), b.originalFilename(), b.fileSha256(), b.sizeBytes(), b.s3Key(),
					utc(b.sourceAsOf()), b.sourceAsOfExplicit(), utc(b.receivedAt()), b.submittedBy())
			.update();
	}

	/** The most recent successful import of these bytes: latest source version, then latest arrival. */
	Optional<Successful> latestSuccessfulBySha(String sha256) {
		return jdbc.sql("""
				SELECT id, source_as_of FROM import_batch
				WHERE file_sha256 = ? AND status IN ('COMPLETED', 'COMPLETED_WITH_REJECTIONS')
				ORDER BY source_as_of DESC, batch_seq DESC LIMIT 1
				""").param(sha256)
			.query((rs, n) -> new Successful(rs.getObject("id", UUID.class), instant(rs, "source_as_of"))).optional();
	}

	/**
	 * Leases the oldest RECEIVED batch that no other worker holds, and increments its attempts. Runs in its
	 * own short transaction; the lease (not a row lock) keeps other workers away while it's processed. If the
	 * process dies, the lease expires and the batch is picked up again (ADR-0020).
	 */
	Optional<Claimed> claimNext(java.time.Duration lease) {
		return jdbc.sql("""
				UPDATE import_batch SET attempts = attempts + 1, claimed_until = now() + make_interval(secs => ?)
				WHERE id = (SELECT id FROM import_batch
				            WHERE status = 'RECEIVED' AND (claimed_until IS NULL OR claimed_until < now())
				            ORDER BY batch_seq FOR UPDATE SKIP LOCKED LIMIT 1)
				RETURNING id, attempts
				""").param(lease.toSeconds())
			.query((rs, n) -> new Claimed(rs.getObject("id", UUID.class), rs.getInt("attempts"))).optional();
	}

	/** Gives the batch back after a failed attempt, so the next run retries it without waiting for the lease. */
	void releaseLease(UUID id) {
		jdbc.sql("UPDATE import_batch SET claimed_until = NULL WHERE id = ? AND status = 'RECEIVED'").param(id).update();
	}

	/** Locks the batch row for the processing transaction. */
	Pending lockForProcessing(UUID id) {
		return jdbc.sql("""
				SELECT id, batch_seq, status, original_filename, file_sha256, s3_key, source_as_of, source_as_of_explicit
				FROM import_batch WHERE id = ? FOR UPDATE
				""").param(id).query((rs, n) -> new Pending(rs.getObject("id", UUID.class), rs.getLong("batch_seq"),
						rs.getString("status"), rs.getString("original_filename"), rs.getString("file_sha256"),
						rs.getString("s3_key"), instant(rs, "source_as_of"), rs.getBoolean("source_as_of_explicit"))).single();
	}

	void markDuplicate(UUID id, UUID original) {
		jdbc.sql("""
				UPDATE import_batch SET status = 'DUPLICATE', duplicate_of = ?, finished_at = now() WHERE id = ?
				RETURNING received_at
				""").params(original, id)
			.query(OffsetDateTime.class)
			.optional()
			.ifPresent(received -> metrics.batchFinished("DUPLICATE", received.toInstant()));
	}

	void markFailed(UUID id, String reason, String format, Map<String, Integer> rows,
			Map<String, Long> rejectionsByReason, List<Rejection> rejections) {
		finish(id, "FAILED", reason, format, rows, rejectionsByReason, rejections);
	}

	void markCompleted(UUID id, String status, String format, Map<String, Integer> rows,
			Map<String, Long> rejectionsByReason, List<Rejection> rejections) {
		finish(id, status, null, format, rows, rejectionsByReason, rejections);
	}

	private void finish(UUID id, String status, String reason, String format, Map<String, Integer> rows,
			Map<String, Long> rejectionsByReason, List<Rejection> rejections) {
		StringBuilder sql = new StringBuilder("UPDATE import_batch SET status = :status, failure_reason = :reason, "
				+ "format = :format, finished_at = now(), rejections = CAST(:rejections AS jsonb), "
				+ "rejections_by_reason = CAST(:byReason AS jsonb)");
		ROW_COLUMNS.forEach(c -> sql.append(", rows_").append(c).append(" = :").append(c));
		JdbcClient.StatementSpec statement = jdbc.sql(sql.append(" WHERE id = :id RETURNING received_at").toString())
			.param("status", status).param("reason", reason).param("format", format)
			.param("rejections", json.writeValueAsString(rejections))
			.param("byReason", json.writeValueAsString(rejectionsByReason))
			.param("id", id);
		for (String column : ROW_COLUMNS) {
			statement = statement.param(column, rows.get(column));
		}
		statement.query(OffsetDateTime.class).optional()
			.ifPresent(received -> metrics.batchFinished(status, received.toInstant()));
	}

	Optional<ImportBatchView> find(UUID id) {
		return jdbc.sql("SELECT * FROM import_batch WHERE id = ?").param(id).query(this::view).optional();
	}

	List<ImportBatchView> latest(int limit) {
		return jdbc.sql("SELECT * FROM import_batch ORDER BY batch_seq DESC LIMIT ?").param(limit)
			.query(this::view).list().stream().map(ImportBatchView::withoutRejectionDetails).toList();
	}

	private ImportBatchView view(ResultSet rs, int rowNum) throws SQLException {
		Map<String, Integer> rows = new LinkedHashMap<>();
		for (String column : ROW_COLUMNS) {
			int value = rs.getInt("rows_" + column);
			if (!rs.wasNull()) {
				rows.put(column, value);
			}
		}
		String rejections = rs.getString("rejections");
		String byReason = rs.getString("rejections_by_reason");
		return new ImportBatchView(rs.getObject("id", UUID.class), rs.getLong("batch_seq"), rs.getString("source"),
				rs.getString("original_filename"), rs.getString("file_sha256"), rs.getLong("size_bytes"),
				rs.getString("status"), rs.getString("format"), instant(rs, "source_as_of"),
				rs.getBoolean("source_as_of_explicit"), instant(rs, "received_at"),
				instant(rs, "finished_at"), rs.getInt("attempts"), rs.getObject("duplicate_of", UUID.class),
				rs.getString("failure_reason"), rows,
				byReason == null ? Map.of() : json.readValue(byReason, new TypeReference<Map<String, Long>>() { }),
				rejections == null ? List.of() : json.readValue(rejections, new TypeReference<List<Rejection>>() { }));
	}

	static OffsetDateTime utc(Instant instant) {
		return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
	}

	static Instant instant(ResultSet rs, String column) throws SQLException {
		OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
		return value == null ? null : value.toInstant();
	}
}
