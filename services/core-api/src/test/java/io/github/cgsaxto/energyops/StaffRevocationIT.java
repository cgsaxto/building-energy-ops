package io.github.cgsaxto.energyops;

import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import jakarta.ws.rs.core.Response;

import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.CreatedResponseUtil;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.admin.client.resource.RoleScopeResource;
import org.keycloak.representations.idm.CredentialRepresentation;
import org.keycloak.representations.idm.UserRepresentation;
import tools.jackson.databind.JsonNode;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Losing the last platform role, end to end (ADR-0022): the role is removed in a real Keycloak, and everything
 * follows from the person's next request. The account has the same realm roles as an imported demo account, so
 * this also fails if those lose {@code STAFF}: without a role left, Keycloak omits the claim, which says nothing.
 */
class StaffRevocationIT extends IntegrationTestSupport {

	static final String USERNAME = "it.last-role";

	@Autowired
	JdbcClient jdbc;

	@Test
	void losingTheLastPlatformRoleIsNoticedAndAnOlderTokenCantUndoIt() throws Exception {
		String manager = userToken("energy.manager");
		assertThat(postJson("/api/v1/buildings", manager, """
				{"code":"SRV-01","name":"SRV-01","latitude":51.9,"longitude":-8.47,"stationId":"cork-airport"}
				""").statusCode()).isEqualTo(201);
		try (Keycloak keycloak = KEYCLOAK.getKeycloakAdminClient()) {
			RealmResource realm = keycloak.realm("energyops");
			String subject = createLike(realm, "fm.galway");
			RoleScopeResource roles = realm.users().get(subject).roles().realmLevel();

			String before = userToken(USERNAME);
			assertThat(get("/api/v1/me", before).statusCode()).isEqualTo(200); // in the directory from here on
			assertThat(assign(manager)).isEqualTo(204);
			assertThat(get("/api/v1/buildings/SRV-01", before).statusCode()).isEqualTo(200);
			assertThat(facilityManagers(manager)).contains(USERNAME);

			roles.remove(List.of(realm.roles().get("FACILITY_MANAGER").toRepresentation()));
			awaitSecondAfter(issuedAt(before)); // iat is in whole seconds
			String after = userToken(USERNAME);
			assertThat(claims(after).get("realm_access").get("roles").valueStream().map(JsonNode::asString))
				.containsExactly("STAFF");

			assertThat(get("/api/v1/buildings/SRV-01", after).statusCode()).isEqualTo(403);

			await(() -> assignments(subject) == 0, "the assignments to be removed");
			assertRevoked(subject, after, manager);
			assertThat(JSON.readTree(get("/api/v1/audit?building=SRV-01", manager).body()).get("items").valueStream()
				.map(entry -> entry.get("action").asString())).contains("ASSIGNMENTS_REMOVED_ROLE_REVOKED");

			// The older token is valid until it expires: it gets in, but must not bring the role back.
			assertThat(get("/api/v1/me", before).statusCode()).isEqualTo(200);
			assertRevoked(subject, after, manager);
			assertThat(get("/api/v1/buildings/SRV-01", before).statusCode()).isNotEqualTo(200); // no assignment
		}
	}

	/** The directory keeps the person, without roles, as of the newer token; nobody can assign them. */
	private void assertRevoked(String subject, String newer, String manager) {
		Map<String, Object> row = jdbc.sql("""
				SELECT username, email, cardinality(roles) AS roles FROM staff_member WHERE subject = ?
				""").param(subject).query().singleRow();
		assertThat(row).containsEntry("roles", 0).containsEntry("username", USERNAME)
			.containsEntry("email", USERNAME + "@brightwater.example");
		assertThat(jdbc.sql("SELECT token_issued_at FROM staff_member WHERE subject = ?").param(subject)
			.query(OffsetDateTime.class).single().toInstant()).isEqualTo(issuedAt(newer));
		assertThat(facilityManagers(manager)).doesNotContain(USERNAME);
		assertThat(assign(manager)).isEqualTo(400);
		assertThat(assignments(subject)).isZero();
	}

	/** A new account with exactly the realm roles of {@code model}; Keycloak's default roles are taken off. */
	private static String createLike(RealmResource realm, String model) {
		UserRepresentation user = new UserRepresentation();
		user.setUsername(USERNAME);
		user.setEmail(USERNAME + "@brightwater.example");
		user.setEmailVerified(true);
		user.setFirstName("Last");
		user.setLastName("Role");
		user.setEnabled(true);
		CredentialRepresentation password = new CredentialRepresentation();
		password.setType(CredentialRepresentation.PASSWORD);
		password.setValue("demo");
		password.setTemporary(false);
		user.setCredentials(List.of(password));
		String subject;
		try (Response created = realm.users().create(user)) {
			subject = CreatedResponseUtil.getCreatedId(created);
		}
		RoleScopeResource roles = realm.users().get(subject).roles().realmLevel();
		roles.remove(roles.listAll());
		String modelId = realm.users().searchByUsername(model, true).getFirst().getId();
		roles.add(realm.users().get(modelId).roles().realmLevel().listAll());
		return subject;
	}

	private int assign(String manager) {
		return send(HttpRequest.newBuilder(
				URI.create("http://localhost:" + port + "/api/v1/buildings/SRV-01/assignments/" + USERNAME))
			.header("Authorization", "Bearer " + manager).PUT(HttpRequest.BodyPublishers.noBody()).build()).statusCode();
	}

	private List<String> facilityManagers(String manager) {
		return JSON.readTree(get("/api/v1/staff?role=FACILITY_MANAGER", manager).body()).valueStream()
			.map(member -> member.get("username").asString()).toList();
	}

	private long assignments(String subject) {
		return jdbc.sql("SELECT count(*) FROM building_assignment WHERE subject = ?").param(subject)
			.query(Long.class).single();
	}

	private static JsonNode claims(String token) {
		return JSON.readTree(Base64.getUrlDecoder().decode(token.split("\\.")[1]));
	}

	private static Instant issuedAt(String token) {
		return Instant.ofEpochSecond(claims(token).get("iat").asLong());
	}

	private static void awaitSecondAfter(Instant second) throws InterruptedException {
		await(() -> Instant.now().getEpochSecond() > second.getEpochSecond() + 1, "a later second");
	}

	private static void await(BooleanSupplier condition, String what) throws InterruptedException {
		long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
		while (!condition.getAsBoolean()) {
			if (System.nanoTime() > deadline) {
				throw new AssertionError("Timed out waiting for " + what);
			}
			Thread.sleep(100);
		}
	}
}
