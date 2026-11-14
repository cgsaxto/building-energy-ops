package io.github.cgsaxto.energyops.staff.internal;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import io.github.cgsaxto.energyops.staff.StaffDirectory;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
class StaffService implements StaffDirectory {

	private final JdbcClient jdbc;

	private final TransactionTemplate tx;

	/** Per subject, the last token its row was refreshed from: a token's claims can't change. */
	private final Map<String, String> refreshedFrom = new ConcurrentHashMap<>();

	StaffService(JdbcClient jdbc, TransactionTemplate tx) {
		this.jdbc = jdbc;
		this.tx = tx;
	}

	@Override
	public Optional<StaffMember> bySubject(String subject) {
		return jdbc.sql("SELECT * FROM staff_member WHERE subject = ?").param(subject).query(StaffService::member)
			.optional();
	}

	@Override
	public Optional<StaffMember> byUsername(String username) {
		return jdbc.sql("SELECT * FROM staff_member WHERE username = ?").param(username).query(StaffService::member)
			.optional();
	}

	@Override
	public List<StaffMember> withRole(String role) {
		return jdbc.sql("SELECT * FROM staff_member WHERE ? = ANY (roles) ORDER BY username").param(role)
			.query(StaffService::member).list();
	}

	/**
	 * Upserts the member from a token's claims, once per token (ADR-0022). A username taken over by a new subject
	 * (a user re-created in the identity provider) moves to the new subject; the old row keeps its history.
	 *
	 * @param tokenId the token's {@code jti}, or another value unique per token
	 * @return whether the row was written
	 */
	boolean provision(StaffMember member, String tokenId, Instant now) {
		if (tokenId.equals(refreshedFrom.get(member.subject()))) {
			return false;
		}
		tx.executeWithoutResult(status -> upsert(member, now));
		refreshedFrom.put(member.subject(), tokenId);
		return true;
	}

	private void upsert(StaffMember member, Instant now) {
		jdbc.sql("UPDATE staff_member SET username = '~' || subject WHERE username = ? AND subject <> ?")
			.params(member.username(), member.subject()).update();
		jdbc.sql("""
				INSERT INTO staff_member (subject, username, display_name, email, roles, last_seen_at)
				VALUES (?, ?, ?, ?, ?, ?)
				ON CONFLICT (subject) DO UPDATE
				SET username = EXCLUDED.username, display_name = EXCLUDED.display_name, email = EXCLUDED.email,
				    roles = EXCLUDED.roles, last_seen_at = EXCLUDED.last_seen_at
				""").params(member.subject(), member.username(), member.displayName(), member.email(),
					member.roles().stream().sorted().toArray(String[]::new),
					now.atOffset(ZoneOffset.UTC))
			.update();
	}

	private static StaffMember member(ResultSet rs, int row) throws SQLException {
		Array roles = rs.getArray("roles");
		return new StaffMember(rs.getString("subject"), rs.getString("username"), rs.getString("display_name"),
				rs.getString("email"), Set.of((String[]) roles.getArray()));
	}
}
