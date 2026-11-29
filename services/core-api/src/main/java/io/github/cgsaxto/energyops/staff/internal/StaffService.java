package io.github.cgsaxto.energyops.staff.internal;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import io.github.cgsaxto.energyops.staff.StaffDirectory;
import io.github.cgsaxto.energyops.staff.StaffRolesRevoked;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
class StaffService implements StaffDirectory {

	private final JdbcClient jdbc;

	private final TransactionTemplate tx;

	private final ApplicationEventPublisher events;

	/** Per subject, the last token its row was refreshed from: a token's claims can't change. */
	private final Map<String, String> refreshedFrom = new ConcurrentHashMap<>();

	StaffService(JdbcClient jdbc, TransactionTemplate tx, ApplicationEventPublisher events) {
		this.jdbc = jdbc;
		this.tx = tx;
		this.events = events;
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
	 * Refreshes the member from a token's claims (ADR-0022). Data from a token issued before the one the row holds
	 * is rejected, inside the upsert itself, so concurrent requests can't overwrite newer data with older. Roles
	 * the newer token no longer carries are announced with {@link StaffRolesRevoked}. A username taken over by a
	 * new subject (a user re-created in the identity provider) moves to the new subject; the old row keeps its
	 * history.
	 *
	 * <p>Skipping a token already applied is only an optimisation (a token's claims can't change); the
	 * {@code token_issued_at} comparison is the guarantee.
	 *
	 * @param tokenId  the token's {@code jti}, or another value unique per token
	 * @param issuedAt the token's {@code iat}
	 * @return whether the row was written
	 */
	boolean provision(StaffMember member, String tokenId, Instant issuedAt, Instant now) {
		if (tokenId.equals(refreshedFrom.get(member.subject()))) {
			return false;
		}
		Boolean written;
		try {
			written = tx.execute(status -> upsert(member, issuedAt, now));
		}
		catch (DuplicateKeyException e) {
			// A concurrent first refresh of the same member inserted the row, and Postgres reported it through the
			// username index, which ON CONFLICT (subject) doesn't arbitrate. The row exists now: retry once, taking
			// the locked update path where the issue times decide.
			written = tx.execute(status -> upsert(member, issuedAt, now));
		}
		refreshedFrom.put(member.subject(), tokenId);
		return Boolean.TRUE.equals(written);
	}

	private boolean upsert(StaffMember member, Instant issuedAt, Instant now) {
		Optional<Stored> stored = jdbc.sql("""
				SELECT roles, token_issued_at FROM staff_member WHERE subject = ? FOR UPDATE
				""").param(member.subject()).query((rs, n) -> new Stored(roles(rs),
						rs.getObject("token_issued_at", OffsetDateTime.class))).optional();
		if (stored.isPresent() && stored.get().issuedAt() != null
				&& stored.get().issuedAt().toInstant().isAfter(issuedAt)) {
			return false; // an older token than the row's; nothing to do
		}
		jdbc.sql("UPDATE staff_member SET username = '~' || subject WHERE username = ? AND subject <> ?")
			.params(member.username(), member.subject()).update();
		int rows = jdbc.sql("""
				INSERT INTO staff_member (subject, username, display_name, email, roles, last_seen_at, token_issued_at)
				VALUES (?, ?, ?, ?, ?, ?, ?)
				ON CONFLICT (subject) DO UPDATE
				SET username = EXCLUDED.username, display_name = EXCLUDED.display_name, email = EXCLUDED.email,
				    roles = EXCLUDED.roles, last_seen_at = EXCLUDED.last_seen_at,
				    token_issued_at = EXCLUDED.token_issued_at
				WHERE staff_member.token_issued_at IS NULL OR staff_member.token_issued_at <= EXCLUDED.token_issued_at
				""").params(member.subject(), member.username(), member.displayName(), member.email(),
					member.roles().stream().sorted().toArray(String[]::new), now.atOffset(ZoneOffset.UTC),
					issuedAt.atOffset(ZoneOffset.UTC))
			.update();
		if (rows == 0) {
			return false;
		}
		Set<String> revoked = stored.map(s -> s.roles().stream().filter(r -> !member.roles().contains(r))
			.collect(Collectors.toSet())).orElse(Set.of());
		if (!revoked.isEmpty()) {
			events.publishEvent(new StaffRolesRevoked(member.subject(), member.username(), revoked));
		}
		return true;
	}

	/**
	 * A token states that the person has no platform role any more (ADR-0022). Only someone already in the
	 * directory is affected, and only their roles: the rest of their row stays as it was. Older tokens are
	 * rejected as in {@link #provision}; the row takes this token's issue time, so an older one can't bring the
	 * roles back either. What they had is announced with {@link StaffRolesRevoked}.
	 *
	 * @return whether the row was written
	 */
	boolean revokeAllRoles(String subject, String tokenId, Instant issuedAt, Instant now) {
		if (tokenId.equals(refreshedFrom.get(subject))) {
			return false;
		}
		Optional<Boolean> written = tx.execute(status -> clearRoles(subject, issuedAt, now));
		// Not remembered for a subject that isn't in the directory: once it is, this token has to count.
		written.ifPresent(w -> refreshedFrom.put(subject, tokenId));
		return written.orElse(false);
	}

	/** @return empty if the subject isn't in the directory; otherwise whether the token was new enough to apply */
	private Optional<Boolean> clearRoles(String subject, Instant issuedAt, Instant now) {
		record Row(String username, Stored stored) {
		}
		Optional<Row> row = jdbc.sql("""
				SELECT username, roles, token_issued_at FROM staff_member WHERE subject = ? FOR UPDATE
				""").param(subject).query((rs, n) -> new Row(rs.getString("username"),
						new Stored(roles(rs), rs.getObject("token_issued_at", OffsetDateTime.class)))).optional();
		if (row.isEmpty()) {
			return Optional.empty();
		}
		Stored stored = row.get().stored();
		if (stored.issuedAt() != null && stored.issuedAt().toInstant().isAfter(issuedAt)) {
			return Optional.of(false);
		}
		jdbc.sql("UPDATE staff_member SET roles = '{}', last_seen_at = ?, token_issued_at = ? WHERE subject = ?")
			.params(now.atOffset(ZoneOffset.UTC), issuedAt.atOffset(ZoneOffset.UTC), subject).update();
		if (!stored.roles().isEmpty()) {
			events.publishEvent(new StaffRolesRevoked(subject, row.get().username(), stored.roles()));
		}
		return Optional.of(true);
	}

	private record Stored(Set<String> roles, OffsetDateTime issuedAt) {
	}

	private static Set<String> roles(ResultSet rs) throws SQLException {
		return Set.of((String[]) rs.getArray("roles").getArray());
	}

	private static StaffMember member(ResultSet rs, int row) throws SQLException {
		return new StaffMember(rs.getString("subject"), rs.getString("username"), rs.getString("display_name"),
				rs.getString("email"), roles(rs));
	}
}
