package io.github.cgsaxto.energyops;

import java.net.http.HttpResponse;
import java.util.Map;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end token validation against a real Keycloak with the development realm (ADR-0007).
 */
class SecurityIT extends IntegrationTestSupport {

	@Test
	void apiRejectsRequestsWithoutToken() {
		assertThat(get("/api/v1/me", null).statusCode()).isEqualTo(401);
	}

	@Test
	void apiRejectsGarbageToken() {
		assertThat(get("/api/v1/me", "not-a-jwt").statusCode()).isEqualTo(401);
	}

	@Test
	void facilityManagerTokenCarriesSubjectUsernameAndRealmRole() {
		HttpResponse<String> response = get("/api/v1/me", userToken("fm.cork"));

		assertThat(response.statusCode()).isEqualTo(200);
		JsonNode me = JSON.readTree(response.body());
		assertThat(me.get("username").asString()).isEqualTo("fm.cork");
		assertThat(me.get("subject").asString()).isNotBlank();
		assertThat(me.get("roles").valueStream().map(JsonNode::asString)).containsExactly("FACILITY_MANAGER", "STAFF");
	}

	@Test
	void ingestionClientGetsUploadScopeOnlyWhenRequested() {
		JsonNode withScope = JSON.readTree(get("/api/v1/me", ingestionToken("readings:write")).body());
		JsonNode withoutScope = JSON.readTree(get("/api/v1/me", ingestionToken(null)).body());

		assertThat(withScope.get("scopes").valueStream().map(JsonNode::asString)).contains("readings:write");
		assertThat(withoutScope.get("scopes").valueStream().map(JsonNode::asString)).doesNotContain("readings:write");
		assertThat(withScope.get("roles").isEmpty()).isTrue();
	}

	@Test
	void tokenIssuedForAnotherAudienceIsRejected() {
		// admin-cli exists in every realm and has no audience mapper for energyops-api.
		String foreignToken = token(Map.of("grant_type", "password", "client_id", "admin-cli",
				"username", "fm.cork", "password", "demo"));

		assertThat(get("/api/v1/me", foreignToken).statusCode()).isEqualTo(401);
	}

	@Test
	void unknownPathsAreDeniedEvenWithValidToken() {
		assertThat(get("/internal/anything", userToken("energy.manager")).statusCode()).isIn(401, 403);
	}
}
