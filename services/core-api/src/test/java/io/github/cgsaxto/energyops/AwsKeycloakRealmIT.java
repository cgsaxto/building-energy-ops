package io.github.cgsaxto.energyops;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import dasniko.testcontainers.keycloak.KeycloakContainer;
import org.junit.jupiter.api.Test;
import org.keycloak.admin.client.Keycloak;
import org.keycloak.admin.client.resource.RealmResource;
import org.keycloak.representations.idm.ClientRepresentation;
import org.keycloak.representations.idm.CredentialRepresentation;
import org.keycloak.representations.idm.RealmRepresentation;
import org.keycloak.representations.idm.RoleRepresentation;
import org.keycloak.representations.idm.UserRepresentation;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the hardened AWS Keycloak realm ({@code infra/aws/keycloak/realm-energyops.json}) against a real
 * Keycloak container: placeholder replacement works, no credentials or localhost origins are committed,
 * brute-force protection is on, console password grants are off, and the five fixed demo users keep their
 * subjects and {@code STAFF} role (ADR-0022).
 */
@Testcontainers
class AwsKeycloakRealmIT {

	static final String CONSOLE_ORIGIN = "https://energyops.example.ie";

	static final String INGESTION_SECRET = "aws-test-ingestion-secret-0192a";

	static final String DEMO_RUNNER_SECRET = "aws-test-demo-runner-secret-0192a";

	static final Map<String, List<String>> EXPECTED_USERS = Map.of(
			"0192a000-0000-7000-8000-000000020001", List.of("ENERGY_MANAGER", "STAFF"),
			"0192a000-0000-7000-8000-000000020002", List.of("FACILITY_MANAGER", "STAFF"),
			"0192a000-0000-7000-8000-000000020003", List.of("FACILITY_MANAGER", "STAFF"),
			"0192a000-0000-7000-8000-000000020004", List.of("FACILITY_MANAGER", "STAFF"),
			"0192a000-0000-7000-8000-000000020005", List.of("VIEWER", "STAFF"));

	static final HttpClient HTTP = HttpClient.newHttpClient();

	static final JsonMapper JSON = JsonMapper.builder().build();

	@Container
	static final KeycloakContainer KEYCLOAK = new KeycloakContainer("quay.io/keycloak/keycloak:26.8.2")
		.withRealmImportFile("aws/keycloak/realm-energyops.json")
		.withEnv("JAVA_OPTS_APPEND", "-Dkeycloak.migration.replace-placeholders=true")
		.withEnv("CONSOLE_ORIGIN", CONSOLE_ORIGIN)
		.withEnv("METER_INGESTION_CLIENT_SECRET", INGESTION_SECRET)
		.withEnv("DEMO_RUNNER_CLIENT_SECRET", DEMO_RUNNER_SECRET);

	@Test
	void rawRealmFileContainsNoPasswordsSecretsOrLocalhostOrigins() throws Exception {
		try (var in = getClass().getClassLoader().getResourceAsStream("aws/keycloak/realm-energyops.json")) {
			assertThat(in).isNotNull();
			String raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
			assertThat(raw)
				.doesNotContain("\"credentials\"")
				.doesNotContain("localhost")
				.doesNotContain("meter-ingestion-dev-secret")
				.doesNotContain("@brightwater.example");
		}
	}

	@Test
	void awsRealmHardensConsoleProtectsAgainstBruteForceAndPreservesDemoStaff() throws Exception {
		try (Keycloak admin = KEYCLOAK.getKeycloakAdminClient()) {
			RealmResource realmResource = admin.realm("energyops");
			RealmRepresentation realm = realmResource.toRepresentation();

			assertThat(realm.isEnabled()).isTrue();
			assertThat(realm.isRegistrationAllowed()).isFalse();
			assertThat(realm.isBruteForceProtected()).isTrue();
			assertThat(realm.getFailureFactor()).isEqualTo(5);
			assertThat(realm.getSslRequired()).isEqualTo("external");

			// Built-in client scopes keep their Keycloak i18n placeholders intact after env replacement.
			var profileScope = realmResource.clientScopes().findAll().stream()
				.filter(s -> s.getName().equals("profile")).findFirst().orElseThrow();
			assertThat(profileScope.getAttributes()).containsEntry("consent.screen.text", "${profileScopeConsentText}");

			// Console client: AWS origin only, PKCE, no direct access grants.
			ClientRepresentation console = realmResource.clients().findByClientId("energyops-console").getFirst();
			assertThat(console.isPublicClient()).isTrue();
			assertThat(console.isStandardFlowEnabled()).isTrue();
			assertThat(console.isDirectAccessGrantsEnabled()).isFalse();
			assertThat(console.getRedirectUris()).containsExactly(CONSOLE_ORIGIN + "/*");
			assertThat(console.getWebOrigins()).containsExactly(CONSOLE_ORIGIN);
			assertThat(console.getAttributes()).containsEntry("pkce.code.challenge.method", "S256");

			// All five demo users keep their fixed UUIDs, STAFF role, SES simulator emails, and no credentials.
			for (var entry : EXPECTED_USERS.entrySet()) {
				String id = entry.getKey();
				UserRepresentation user = realmResource.users().get(id).toRepresentation();
				assertThat(user.isEnabled()).isTrue();
				assertThat(user.getEmail()).isEqualTo("success+" + user.getUsername() + "@simulator.amazonses.com");
				assertThat(realmResource.users().get(id).credentials()).isEmpty();
				List<String> roles = realmResource.users().get(id).roles().realmLevel().listAll().stream()
					.map(RoleRepresentation::getName).toList();
				assertThat(roles).containsExactlyInAnyOrderElementsOf(entry.getValue());
			}

			// Even once a user has a password, the console client refuses password grants.
			CredentialRepresentation tempPassword = new CredentialRepresentation();
			tempPassword.setType(CredentialRepresentation.PASSWORD);
			tempPassword.setValue("Str0ng-Test-Pass!");
			tempPassword.setTemporary(false);
			realmResource.users().get("0192a000-0000-7000-8000-000000020003").resetPassword(tempPassword);

			HttpResponse<String> consoleGrant = tokenRequest(Map.of(
					"grant_type", "password",
					"client_id", "energyops-console",
					"username", "fm.cork",
					"password", "Str0ng-Test-Pass!"));
			assertThat(consoleGrant.statusCode()).isEqualTo(400);
			assertThat(consoleGrant.body()).contains("unauthorized_client");

			// demo-runner is confidential, disabled by default, and issues energyops-api tokens when enabled.
			ClientRepresentation demoRunner = realmResource.clients().findByClientId("demo-runner").getFirst();
			assertThat(demoRunner.isEnabled()).isFalse();
			assertThat(demoRunner.isPublicClient()).isFalse();
			assertThat(demoRunner.isDirectAccessGrantsEnabled()).isTrue();
			assertThat(demoRunner.isStandardFlowEnabled()).isFalse();
			assertThat(demoRunner.isServiceAccountsEnabled()).isFalse();

			HttpResponse<String> disabledGrant = tokenRequest(Map.of(
					"grant_type", "password",
					"client_id", "demo-runner",
					"client_secret", DEMO_RUNNER_SECRET,
					"username", "fm.cork",
					"password", "Str0ng-Test-Pass!"));
			assertThat(disabledGrant.statusCode()).isEqualTo(401);
			assertThat(disabledGrant.body()).contains("invalid_client");

			demoRunner.setEnabled(true);
			realmResource.clients().get(demoRunner.getId()).update(demoRunner);
			try {
				HttpResponse<String> missingSecret = tokenRequest(Map.of(
						"grant_type", "password",
						"client_id", "demo-runner",
						"username", "fm.cork",
						"password", "Str0ng-Test-Pass!"));
				assertThat(missingSecret.statusCode()).isEqualTo(401);

				HttpResponse<String> enabledGrant = tokenRequest(Map.of(
						"grant_type", "password",
						"client_id", "demo-runner",
						"client_secret", DEMO_RUNNER_SECRET,
						"username", "fm.cork",
						"password", "Str0ng-Test-Pass!"));
				assertThat(enabledGrant.statusCode()).isEqualTo(200);
				JsonNode demoClaims = claims(JSON.readTree(enabledGrant.body()).get("access_token").asString());
				assertThat(demoClaims.get("sub").asString()).isEqualTo("0192a000-0000-7000-8000-000000020003");
				assertThat(demoClaims.get("preferred_username").asString()).isEqualTo("fm.cork");
				assertThat(audiences(demoClaims)).contains("energyops-api");
				assertThat(demoClaims.get("realm_access").get("roles").valueStream().map(JsonNode::asString))
					.containsExactlyInAnyOrder("FACILITY_MANAGER", "STAFF");
			}
			finally {
				demoRunner.setEnabled(false);
				realmResource.clients().get(demoRunner.getId()).update(demoRunner);
			}
		}

		// Ingestion machine client uses the env-injected secret and includes the API audience.
		HttpResponse<String> wrongSecret = tokenRequest(Map.of(
				"grant_type", "client_credentials",
				"client_id", "meter-ingestion",
				"client_secret", "meter-ingestion-dev-secret",
				"scope", "readings:write"));
		assertThat(wrongSecret.statusCode()).isEqualTo(401);

		HttpResponse<String> ingestion = tokenRequest(Map.of(
				"grant_type", "client_credentials",
				"client_id", "meter-ingestion",
				"client_secret", INGESTION_SECRET,
				"scope", "readings:write"));
		assertThat(ingestion.statusCode()).isEqualTo(200);
		JsonNode claims = claims(JSON.readTree(ingestion.body()).get("access_token").asString());
		assertThat(claims.get("scope").asString()).contains("readings:write");
		assertThat(audiences(claims)).contains("energyops-api");
	}

	private static HttpResponse<String> tokenRequest(Map<String, String> form) throws Exception {
		String body = form.entrySet().stream()
			.map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
			.collect(Collectors.joining("&"));
		HttpRequest request = HttpRequest.newBuilder(
				URI.create(KEYCLOAK.getAuthServerUrl() + "/realms/energyops/protocol/openid-connect/token"))
			.header("Content-Type", "application/x-www-form-urlencoded")
			.POST(HttpRequest.BodyPublishers.ofString(body))
			.build();
		return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
	}

	private static JsonNode claims(String jwt) {
		return JSON.readTree(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]));
	}

	private static List<String> audiences(JsonNode claims) {
		JsonNode aud = claims.get("aud");
		if (aud == null) {
			return List.of();
		}
		return aud.isArray() ? aud.valueStream().map(JsonNode::asString).toList() : List.of(aud.asString());
	}
}
