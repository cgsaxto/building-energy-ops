package io.github.cgsaxto.energyops.ingestion.internal;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.github.cgsaxto.energyops.ingestion.domain.ReadingQuality;
import io.github.cgsaxto.energyops.ingestion.domain.RevisionPlanner.BatchStamp;
import io.github.cgsaxto.energyops.ingestion.domain.RevisionPlanner.PlannedRevision;
import io.github.cgsaxto.energyops.ingestion.domain.RevisionPlanner.StoredRevision;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import static io.github.cgsaxto.energyops.ingestion.internal.ImportBatchRepository.instant;
import static io.github.cgsaxto.energyops.ingestion.internal.ImportBatchRepository.utc;

/** Append-only access to {@code meter_reading} (ADR-0006). Must run inside the processing transaction. */
@Repository
class ReadingStore {

	private final JdbcClient jdbc;

	private final JdbcTemplate template;

	ReadingStore(JdbcClient jdbc, JdbcTemplate template) {
		this.jdbc = jdbc;
		this.template = template;
	}

	/**
	 * Transaction-scoped advisory locks, one per meter, always taken in ascending ID order so two imports
	 * touching the same meters can't deadlock. Released automatically at commit or rollback.
	 */
	void lockMeters(Collection<UUID> meterIds) {
		meterIds.stream().map(UUID::toString).sorted().forEach(id ->
				jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))").param(id).query().listOfRows());
	}

	/** Every stored revision of the meter between the two interval starts (inclusive), grouped by interval. */
	Map<Instant, List<StoredRevision>> revisions(UUID meterId, Instant fromStart, Instant toStart) {
		Map<Instant, List<StoredRevision>> result = new HashMap<>();
		jdbc.sql("""
				SELECT interval_start, revision, kwh, quality, source_as_of, batch_seq FROM meter_reading
				WHERE meter_id = ? AND interval_start BETWEEN ? AND ?
				""").params(meterId, utc(fromStart), utc(toStart))
			.query((rs, n) -> new StoredRevision(instant(rs, "interval_start"), rs.getInt("revision"),
					rs.getBigDecimal("kwh"), ReadingQuality.valueOf(rs.getString("quality")),
					instant(rs, "source_as_of"), rs.getLong("batch_seq")))
			.list()
			.forEach(r -> result.computeIfAbsent(r.intervalStart(), k -> new ArrayList<>()).add(r));
		return result;
	}

	void insert(UUID meterId, UUID batchId, BatchStamp stamp, List<PlannedRevision> revisions) {
		if (revisions.isEmpty()) {
			return;
		}
		template.batchUpdate("""
				INSERT INTO meter_reading (meter_id, interval_start, revision, kwh, quality, quality_rank,
				                           source_as_of, batch_seq, batch_id)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
				""", revisions.stream().map(r -> new Object[] { meterId, utc(r.intervalStart()), r.revision(), r.kwh(),
						r.quality().name(), r.quality().rank(), utc(stamp.sourceAsOf()), stamp.batchSeq(), batchId })
					.toList());
	}
}
