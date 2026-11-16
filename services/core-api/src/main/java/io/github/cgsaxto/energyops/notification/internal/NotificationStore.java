package io.github.cgsaxto.energyops.notification.internal;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.cgsaxto.energyops.shared.id.Uuids;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The notification table (V016). */
@Repository
class NotificationStore {

	/**
	 * One line of a future email for one recipient.
	 *
	 * @param email     null: the recipient has no address; the item is kept as SKIPPED
	 * @param groupKey  items sharing it (and the recipient) go out as one email
	 * @param sourceKey unique per event and recipient, so a redelivered event adds nothing
	 */
	record Item(String kind, String recipient, String email, String groupKey, String sourceKey,
			Map<String, Object> payload) {
	}

	record Row(UUID id, String kind, String recipient, String email, String groupKey, JsonNode payload,
			int attempts) {
	}

	record Group(String recipient, String groupKey) {
	}

	private final JdbcClient jdbc;

	private final JsonMapper json;

	NotificationStore(JdbcClient jdbc, JsonMapper json) {
		this.jdbc = jdbc;
		this.json = json;
	}

	/** @return whether it was new */
	boolean enqueue(Item item, Instant now) {
		return jdbc.sql("""
				INSERT INTO notification (id, kind, recipient_subject, recipient_email, group_key, source_key, payload,
				                          status, created_at)
				VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?)
				ON CONFLICT (source_key) DO NOTHING
				""").params(Uuids.v7(), item.kind(), item.recipient(), item.email(), item.groupKey(), item.sourceKey(),
					json.writeValueAsString(item.payload()), item.email() == null ? "SKIPPED" : "PENDING",
					now.atOffset(ZoneOffset.UTC))
			.update() == 1;
	}

	/** Groups whose newest pending item is no newer than {@code cutoff}. */
	List<Group> ready(Instant cutoff, int limit) {
		return jdbc.sql("""
				SELECT recipient_subject, group_key FROM notification WHERE status = 'PENDING'
				GROUP BY recipient_subject, group_key HAVING max(created_at) <= ?
				ORDER BY min(created_at) LIMIT ?
				""").params(cutoff.atOffset(ZoneOffset.UTC), limit)
			.query((rs, n) -> new Group(rs.getString(1), rs.getString(2))).list();
	}

	/** The group's pending rows, locked; empty if another instance holds them. */
	List<Row> lock(Group group) {
		return jdbc.sql("""
				SELECT * FROM notification WHERE status = 'PENDING' AND recipient_subject = ? AND group_key = ?
				ORDER BY created_at, id FOR UPDATE SKIP LOCKED
				""").params(group.recipient(), group.groupKey())
			.query((rs, n) -> new Row(rs.getObject("id", UUID.class), rs.getString("kind"),
					rs.getString("recipient_subject"), rs.getString("recipient_email"), rs.getString("group_key"),
					json.readTree(rs.getString("payload")), rs.getInt("attempts")))
			.list();
	}

	void sent(List<Row> rows, Instant now) {
		jdbc.sql("UPDATE notification SET status = 'SENT', attempts = attempts + 1, sent_at = ? WHERE id = ANY (?)")
			.params(now.atOffset(ZoneOffset.UTC), rows.stream().map(Row::id).toArray(UUID[]::new)).update();
	}

	/** Counts the attempt; FAILED once {@code maxAttempts} is reached, otherwise retried on the next run. */
	void failed(List<Row> rows, String error, int maxAttempts) {
		jdbc.sql("""
				UPDATE notification SET attempts = attempts + 1, last_error = ?,
				       status = CASE WHEN attempts + 1 >= ? THEN 'FAILED' ELSE 'PENDING' END
				WHERE id = ANY (?)
				""").params(error, maxAttempts, rows.stream().map(Row::id).toArray(UUID[]::new)).update();
	}
}
